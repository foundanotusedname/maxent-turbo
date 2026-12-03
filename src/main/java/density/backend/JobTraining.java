package density.backend;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Training attempts are isolated because legacy optimizer state is not resumable. */
final class JobTraining {
    private JobTraining() {}
    static Map<String,Object> run(final JobStore store,Map<String,Object> request,Map<String,Object> state) throws Exception {
        boolean archive="train-archive".equals(state.get("kind"));
        boolean skipAudit = Boolean.TRUE.equals(request.get("skipInputAudit"));
        int threads = auditThreads(request);
        boolean trackAudit = Boolean.getBoolean("density.backend.stageEvents");
        Path auditLog = trackAudit ? store.directory.resolve("audit.log") : null;
        Path auditProgress = trackAudit ? store.directory.resolve("training-progress.json") : null;
        try (CancellationMonitor cancel = CancellationMonitor.forDirectory(store.directory)) {
            cancel.check("Training");
            if (auditLog != null) {
                Files.deleteIfExists(auditLog);
                if (skipAudit) appendAudit(auditLog, "Skipping full SHA-256 input audit (metadata check only).");
                else appendAudit(auditLog, "Auditing training inputs (SHA-256, threads=" + threads + ")...");
            }
            Map<String,Object> inputs=inputs(request, !skipAudit, threads, auditProgress, auditLog, "Auditing training inputs", cancel);
            Map<String,Object> preMetadata = skipAudit ? inputs : inputs(request, false, 1, null, null, null, cancel);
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
            cancel.check("Training");
            Path attempts=store.directory.resolve("training-attempts"); Files.createDirectories(attempts);
            final Path attempt=attempts.resolve(UUID.randomUUID().toString());
            state.put("attemptDirectory",attempt.toString()); store.state(state);
            Map<String,Object> actual=JobStore.copy(request); actual.put("outputDirectory",attempt.toString());
            // TrainingService creates and owns this directory before launching its child.
            Map<String,Object> result = archive
                    ? TrainingService.trainArchive(actual, inputs, cancel)
                    : TrainingService.train(actual, inputs, cancel);
            cancel.check("Training");
            if(!Json.stringify(preMetadata).equals(Json.stringify(inputs(request, false, 1, null, null, null, cancel))))
                throw new IOException("Training input changed during execution");
            validateRecordedInputs(attempt.resolve("training.json"),inputs);
            Object modelsObj = result.get("models");
            if(!(modelsObj instanceof List) || ((List<?>)modelsObj).isEmpty()) throw new IOException("Training produced no model bundles");
            Object coreArtifacts = result.get("artifacts");
            if(!(coreArtifacts instanceof List) || ((List<?>)coreArtifacts).isEmpty()) {
                List<Object> fallback = new ArrayList<Object>();
                for (Object item : (List<?>) modelsObj) {
                    Map<String,Object> model = Json.object(item);
                    fallback.addAll(ModelArchive.open(JobStore.path(model, "directory")).coreArtifacts());
                }
                result.put("artifacts", fallback);
            }
            result.put("attemptDirectory",attempt.toString()); result.put("reusedCompletedTraining",false);
            result.put("resumePolicy","Completed models are verified and reused; incomplete optimizer attempts restart in a new directory");
            return result;
        }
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
    private static int auditThreads(Map<String,Object> request) {
        if (request.containsKey("options")) {
            Object t = Json.object(request.get("options")).get("threads");
            if (t instanceof Number) return Math.max(1, ((Number) t).intValue());
        }
        return Math.min(8, Math.max(1, Runtime.getRuntime().availableProcessors()));
    }
    private static Map<String,Object> inputs(Map<String,Object> request, boolean hashContents, int threads,
            Path progressFile, Path auditLog, String label, CancellationMonitor cancel) throws IOException {
        cancel.check("Training input audit");
        List<Map.Entry<String,Path>> targets = new ArrayList<Map.Entry<String,Path>>();
        targets.add(new AbstractMap.SimpleImmutableEntry<String,Path>("samples", JobStore.path(request, "samples")));
        targets.add(new AbstractMap.SimpleImmutableEntry<String,Path>("environment", JobStore.path(request, "environment")));
        if(request.containsKey("options")) {
            Map<String,Object> options=Json.object(request.get("options"));
            for(Map.Entry<String,Object> entry:options.entrySet()) {
                String key=entry.getKey().toLowerCase(Locale.ROOT);
                if(Arrays.asList("biasfile","testsamplesfile","factorbiasout","priordistribution","debiasaverages").contains(key) && !entry.getValue().toString().isEmpty()) {
                    Map<String,Object> path=JobStore.map(key,entry.getValue());
                    targets.add(new AbstractMap.SimpleImmutableEntry<String,Path>(key, JobStore.path(path, key)));
                }
            }
        }
        int totalFiles = 0;
        for (Map.Entry<String,Path> target : targets) totalFiles += TrainingService.collectInputFiles(target.getValue(), null, cancel).size();
        final int fileCount = totalFiles;
        final int overallTotal = Math.max(1, fileCount);
        final AtomicInteger completed = new AtomicInteger();
        final long startedNanos = System.nanoTime();
        final long[] lastReport = {0L};
        if (hashContents && progressFile != null) {
            TrainingProgress.progress(progressFile, label + " (0/" + fileCount + ")", 0.0, null);
        }
        Map<String,Object> result = new LinkedHashMap<String,Object>();
        for (Map.Entry<String,Path> target : targets) {
            cancel.check("Training input audit");
            result.put(target.getKey(), TrainingService.inputIdentity(target.getValue(), hashContents, threads,
                    (done, subTotal) -> {
                        if (!hashContents || progressFile == null) return;
                        int overall = completed.incrementAndGet();
                        long now = System.nanoTime();
                        boolean flush = overall >= overallTotal || lastReport[0] == 0L || now - lastReport[0] >= 250_000_000L;
                        if (flush) {
                            lastReport[0] = now;
                            double elapsed = Math.max(1e-6, (now - startedNanos) / 1e9);
                            Long eta = overall >= overallTotal ? Long.valueOf(0L)
                                    : (overall >= 1 && elapsed >= 0.5 ? Long.valueOf((long) Math.ceil((overallTotal - overall) * elapsed / overall)) : null);
                            TrainingProgress.progress(progressFile, label + " (" + overall + "/" + fileCount + ")",
                                    100.0 * overall / overallTotal, eta);
                        }
                    }, cancel));
        }
        if (hashContents && auditLog != null) {
            double secs = (System.nanoTime() - startedNanos) / 1e9;
            appendAudit(auditLog, String.format(Locale.ROOT, "Audited %d training input files in %.2f s.", fileCount, secs));
        }
        return result;
    }
    private static void appendAudit(Path log, String message) {
        try {
            Files.write(log, (message + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) { }
    }
}
