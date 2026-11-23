package density.backend;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/** Training attempts are isolated because legacy optimizer state is not resumable. */
final class JobTraining {
    private JobTraining() {}
    static Map<String,Object> run(final JobStore store,Map<String,Object> request,Map<String,Object> state) throws Exception {
        boolean archive="train-archive".equals(state.get("kind"));
        Map<String,Object> inputs=inputs(request);
        if(state.containsKey("trainingInputs") && !Json.stringify(inputs).equals(Json.stringify(state.get("trainingInputs"))))
            throw new IllegalArgumentException("Training inputs changed; create a new job directory");
        state.put("trainingInputs",inputs); store.state(state);
        Path previous=store.directory.resolve("result.json");
        if(Files.isRegularFile(previous)) {
            Map<String,Object> result=Json.read(previous);
            if("completed".equals(result.get("status"))) {
                store.verifyArtifacts(result); validateModels(result,archive);
                validateRecordedInputs(Paths.get((String)result.get("attemptDirectory")).resolve("training.json"),inputs);
                result.put("reusedCompletedTraining",true); return result;
            }
        }
        Path attempts=store.directory.resolve("training-attempts"); Files.createDirectories(attempts);
        final Path attempt=attempts.resolve(UUID.randomUUID().toString());
        state.put("attemptDirectory",attempt.toString()); store.state(state);
        Map<String,Object> actual=JobStore.copy(request); actual.put("outputDirectory",attempt.toString());
        // TrainingService creates and owns this directory before launching its child.
        final AtomicBoolean finished=new AtomicBoolean(false);
        Thread cancellation=new Thread(new Runnable() {
            public void run() {
                try {
                    while(!finished.get()) {
                        if(Files.exists(store.directory.resolve("CANCEL"))) {
                            Files.createDirectories(attempt); Files.write(attempt.resolve("CANCEL"),new byte[0],StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING); return;
                        }
                        Thread.sleep(100);
                    }
                } catch(InterruptedException done) { Thread.currentThread().interrupt(); }
                catch(IOException error) { error.printStackTrace(System.err); }
            }
        },"training-cancellation");
        cancellation.setDaemon(true); cancellation.start();
        Map<String,Object> result;
        try { result=archive ? TrainingService.trainArchive(actual) : TrainingService.train(actual); }
        finally { finished.set(true); cancellation.interrupt(); cancellation.join(2000); }
        if(!Json.stringify(inputs).equals(Json.stringify(inputs(request)))) throw new IOException("Training input changed during execution");
        validateRecordedInputs(attempt.resolve("training.json"),inputs); validateModels(result,archive);
        List<Object> artifacts=new ArrayList<Object>();
        try(Stream<Path> paths=Files.walk(attempt)) {
            Iterator<Path> iterator=paths.sorted().iterator();
            while(iterator.hasNext()) {
                Path file=iterator.next();
                if(Files.isSymbolicLink(file)) throw new IOException("Symlinked training artifact: "+file);
                if(Files.isRegularFile(file) && !file.getFileName().toString().equals("CANCEL")) artifacts.add(JobStore.artifact(file));
            }
        }
        result.put("artifacts",artifacts); result.put("attemptDirectory",attempt.toString()); result.put("reusedCompletedTraining",false);
        result.put("resumePolicy","Completed models are verified and reused; incomplete optimizer attempts restart in a new directory"); return result;
    }
    private static void validateModels(Map<String,Object> result, boolean archive) throws IOException {
        Object models=result.get("models");
        if(!(models instanceof List) || ((List<?>)models).isEmpty()) throw new IOException("Training produced no model bundles");
        for(Object item:(List<?>)models) {
            Map<String,Object> model=Json.object(item);
            ModelArchive sealed=ModelArchive.open(JobStore.path(model,"directory"));
            if(!sealed.packageId().equals(model.get(archive ? "packageId" : "modelId"))) throw new IOException("Training model identity mismatch");
        }
    }
    private static void validateRecordedInputs(Path provenance,Map<String,Object> expected) throws IOException {
        if(!Json.stringify(expected).equals(Json.stringify(Json.read(provenance).get("inputs")))) throw new IOException("Training provenance inputs differ from job inputs");
    }
    private static Map<String,Object> inputs(Map<String,Object> request) throws IOException {
        Map<String,Object> result=JobStore.map("samples",identity(JobStore.path(request,"samples")),"environment",identity(JobStore.path(request,"environment")));
        if(request.containsKey("options")) {
            Map<String,Object> options=Json.object(request.get("options"));
            for(Map.Entry<String,Object> entry:options.entrySet()) {
                String key=entry.getKey().toLowerCase(Locale.ROOT);
                if(Arrays.asList("biasfile","testsamplesfile","factorbiasout","priordistribution","debiasaverages").contains(key) && !entry.getValue().toString().isEmpty()) {
                    Map<String,Object> path=JobStore.map(key,entry.getValue()); result.put(key,identity(JobStore.path(path,key)));
                }
            }
        }
        return result;
    }
    private static Map<String,Object> identity(Path path) throws IOException {
        return TrainingService.inputIdentity(path);
    }
}
