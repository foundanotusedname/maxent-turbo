package density.backend;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Process-level contracts for the headless backend, using real tiny projections. */
public final class BackendCliTest {
    private static Path root;
    private static int calls;

    private static Map<String,Object> obj(Object... items) {
        Map<String,Object> result = new LinkedHashMap<String,Object>();
        for (int i=0; i<items.length; i+=2) result.put((String)items[i], items[i+1]);
        return result;
    }
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static Path json(String name, Object value) throws IOException {
        Path file=root.resolve(name+".json");
        Files.write(file, Json.stringify(value).getBytes(StandardCharsets.UTF_8));
        return file;
    }
    private static Map<String,Object> call(boolean success, String... args) throws Exception {
        List<String> command=new ArrayList<String>();
        command.add(Paths.get(System.getProperty("java.home"),"bin","java").toString());
        command.add("-Djava.awt.headless=true"); command.add("-Xmx128m");
        command.add("-cp"); command.add(System.getProperty("java.class.path"));
        command.add("density.backend.BackendCli"); Collections.addAll(command,args);
        return invoke(success,command);
    }
    private static Map<String,Object> invoke(boolean success,List<String> command) throws Exception {
        Path stdout=root.resolve("call-"+calls+".out"), stderr=root.resolve("call-"+calls+++".err");
        Process process=new ProcessBuilder(command).redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        if (!process.waitFor(90,TimeUnit.SECONDS)) { process.destroyForcibly(); throw new AssertionError("CLI timed out: "+command); }
        String output=new String(Files.readAllBytes(stdout),StandardCharsets.UTF_8);
        Map<String,Object> envelope;
        try { envelope=Json.object(Json.parse(output)); }
        catch (RuntimeException invalid) { throw new AssertionError("CLI must emit one JSON object; stdout="+output+", stderr="+new String(Files.readAllBytes(stderr),StandardCharsets.UTF_8),invalid); }
        check(Boolean.valueOf(success).equals(envelope.get("ok")),"Unexpected response: "+output);
        check(success ? process.exitValue()==0 : process.exitValue()!=0,"Wrong exit code: "+output);
        if(!success) {
            Object code=Json.object(envelope.get("error")).get("code");
            check(process.exitValue()==("INVALID_REQUEST".equals(code) ? 2 : "CANCELLED".equals(code) ? 3 : 1),"Structured error agrees with documented exit code: "+output);
        }
        return success ? Json.object(envelope.get("result")) : envelope;
    }
    private static Map<String,Object> jar(boolean success,String... args) throws Exception {
        Path runtime=Paths.get(System.getProperty("java.home"),"bin","java");
        Path jar=Paths.get(System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(File.pathSeparator))[0]).toAbsolutePath();
        List<String> command=new ArrayList<String>(Arrays.asList(runtime.toString(),"-Djava.awt.headless=true","-Xmx128m","-jar",Paths.get("").toAbsolutePath().relativize(jar).toString()));
        Collections.addAll(command,args); return invoke(success,command);
    }
    private static String state(Path job) throws Exception { return (String)call(true,"status",job.toString()).get("status"); }
    private static Map<String,Object> projection(Path model, Path layers, Path output, int rows) {
        Map<String,Object> scenario=obj("id","current","layers",obj("x",layers.resolve("x.asc").toString(),"unused",layers.resolve("unused.asc").toString()));
        return obj("schemaVersion",1,"model",model.toString(),"outputDirectory",output.toString(),"blockRows",rows,
            "options",obj("outputformat","cloglog"),"scenarios",Arrays.asList(scenario),
            "products",Arrays.asList(obj("id","binary","kind","binary","format","mxe","threshold",0.4,"thresholdScale","cloglog")));
    }
    private static void layers(Path directory,int size) throws IOException {
        Files.createDirectories(directory);
        for (String name:Arrays.asList("x","unused")) {
            StringBuilder data=new StringBuilder("ncols "+size+"\nnrows "+size+"\nxllcorner 0\nyllcorner 0\ncellsize 1\nNODATA_value -9999\n");
            for (int r=0;r<size;r++) {
                for(int c=0;c<size;c++) data.append(name.equals("unused") && r==0 && c==0 ? "-9999" : "0.5").append(' ');
                data.append('\n');
            }
            Files.write(directory.resolve(name+".asc"),data.toString().getBytes(StandardCharsets.UTF_8));
        }
    }
    public static void main(String[] ignored) throws Exception {
        root=Paths.get("build","backend-cli-tests-"+UUID.randomUUID()).toAbsolutePath(); Files.createDirectories(root);
        Map<String,Object> help=call(true,"help");
        check(help.containsKey("commands"),"Help exposes supported commands");
        call(false,"unknown-command");
        Path malformed=root.resolve("malformed.json"); Files.write(malformed,"{bad".getBytes(StandardCharsets.UTF_8));
        call(false,"project",malformed.toString());

        Path lambda=root.resolve("species.lambdas");
        Files.write(lambda,("x, 0.3, 0, 1\nunused, 0, 0, 1\nlinearPredictorNormalizer, 0.2\ndensityNormalizer, 3.2\nnumBackgroundPoints, 16\nentropy, 0.7\n").getBytes(StandardCharsets.UTF_8));
        Path model=root.resolve("model");
        call(true,"model-import",json("import",obj("lambdas",lambda.toString(),"outputDirectory",model.toString())).toString());
        check(call(true,"model-inspect",model.toString()).containsKey("modelId"),"Model inspection returns manifest identity");
        Path layers=root.resolve("layers"); layers(layers,4);
        Path job=root.resolve("project"); Map<String,Object> request=projection(model,layers,job,2);
        call(true,"project",json("project",request).toString());
        check("completed".equals(state(job)),"Synchronous projection completes");
        Map<String,Object> artifacts=call(true,"artifacts",job.toString());
        check(!((List<?>)artifacts.get("artifacts")).isEmpty(),"Validated artifacts returned");
        call(true,"resume",job.toString());
        check("completed".equals(state(job)),"Completed task resume is idempotent");
        Map<String,Object> changed=new LinkedHashMap<String,Object>(request); changed.put("blockRows",1);
        call(false,"project",json("changed",changed).toString());
        check("completed".equals(state(job)),"Request conflict preserves original task status");
        byte[] savedStatus=Files.readAllBytes(job.resolve("status.json"));
        try(FileChannel lockFile=FileChannel.open(job.resolve(".job.lock"),StandardOpenOption.WRITE); FileLock held=lockFile.lock()) {
            call(false,"resume",job.toString());
            check(Arrays.equals(savedStatus,Files.readAllBytes(job.resolve("status.json"))),"Busy worker rejection preserves status");
            check(Boolean.TRUE.equals(call(true,"status",job.toString()).get("workerActive")),"Status observes actual cross-process ownership lock");
        }
        Path product=Paths.get((String)Json.object(((List<?>)artifacts.get("artifacts")).get(0)).get("path"));
        byte[] goodProduct=Files.readAllBytes(product); Files.write(product,new byte[]{0});
        call(false,"artifacts",job.toString()); Files.write(product,goodProduct);
        call(true,"cleanup",job.toString());
        check("completed".equals(state(job)),"Cleanup preserves completed result");
        Path relativeJarJob=root.resolve("relative-jar-project");
        jar(true,"project",json("relative-jar-project",projection(model,layers,relativeJarJob,2)).toString());
        check("completed".equals(state(relativeJarJob)),"Relative -jar invocation locates independent worker classes");

        Path prepared=root.resolve("prepared-inputs");
        Map<String,Object> withCache=projection(model,layers,root.resolve("prepared-project"),2);
        Map<String,Object> scenario=Json.object(((List<?>)withCache.get("scenarios")).get(0));
        Map<String,Object> layerPaths=Json.object(scenario.remove("layers"));
        jar(true,"inputs-prepare",json("prepare-inputs",obj("schemaVersion",1,"layers",layerPaths,"outputDirectory",prepared.toString())).toString());
        scenario.put("preparedInputs",prepared.toString());
        Map<String,Object> cached=jar(true,"project",json("prepared-project",withCache).toString());
        check(Json.object(((List<?>)cached.get("artifacts")).get(0)).get("sha256").equals(FilesEx.sha256(product)),
                "The public prepared-input projection matches the verified plain product");

        Path trainJob=root.resolve("training-job");
        Map<String,Object> train=obj("samples",Paths.get("analysis/fixtures/samples-swd.csv").toAbsolutePath().toString(),
                "environment",Paths.get("analysis/fixtures/background.csv").toAbsolutePath().toString(),
                "outputDirectory",trainJob.toString(),"options",obj("threads",1,"maximumiterations",20));
        Map<String,Object> training=jar(true,"train",json("train-request",train).toString());
        check(!((List<?>)training.get("models")).isEmpty(),"Training through CLI exports models");
        check(Boolean.TRUE.equals(call(true,"resume",trainJob.toString()).get("reusedCompletedTraining")),"Completed training is reused");

        List<Object> jobs=new ArrayList<Object>();
        jobs.add(obj("id","a","kind","project","request",projection(model,layers,root.resolve("batch-a"),2)));
        Map<String,Object> bad=projection(root.resolve("missing-model"),layers,root.resolve("batch-b"),2);
        jobs.add(obj("id","b","kind","project","request",bad));
        Path batch=root.resolve("batch");
        Map<String,Object> batchRequest=obj("outputDirectory",batch.toString(),"workers",2,"workerHeapMiB",64,"memoryBudgetMiB",512,"jobs",jobs);
        for(Map<String,Object> invalid:Arrays.asList(obj("workers",1.5),obj("workerHeapMiB",64.5),obj("memoryBudgetMiB",100),obj("workers",0))) {
            Map<String,Object> badBudget=new LinkedHashMap<String,Object>(batchRequest); badBudget.putAll(invalid);
            Path badOutput=root.resolve("bad-budget-"+calls); badBudget.put("outputDirectory",badOutput.toString());
            call(false,"batch",json("invalid-budget-"+calls,badBudget).toString());
            check(!Files.exists(badOutput),"Invalid resource plan cannot claim output directory");
        }
        Map<String,Object> duplicate=new LinkedHashMap<String,Object>(batchRequest); duplicate.put("outputDirectory",root.resolve("duplicate-batch").toString());
        duplicate.put("jobs",Arrays.asList(jobs.get(0),obj("id","A","kind","project","request",projection(model,layers,root.resolve("other-child"),2))));
        call(false,"batch",json("duplicate-batch",duplicate).toString());
        duplicate.put("jobs",Arrays.asList(jobs.get(0),obj("id","other","kind","project","request",projection(model,layers,root.resolve("batch-a/inside"),2))));
        call(false,"batch",json("colliding-batch",duplicate).toString());
        call(false,"batch",json("batch",batchRequest).toString());
        check("completed".equals(state(root.resolve("batch-a"))),"Batch failure does not discard successful peer");
        check("failed".equals(state(batch)),"Batch records failed child");
        Map<String,Object> batchResult=Json.read(batch.resolve("result.json"));
        check(((Number)batchResult.get("maximumActiveWorkers")).intValue()<=2,"Observed concurrent process count honors worker limit");
        Map<String,Object> successful=Json.object(((List<?>)batchResult.get("jobs")).get(0));
        String childRequestId=(String)successful.get("requestId");
        call(false,"resume",batch.toString());
        check(childRequestId.equals(Json.read(root.resolve("batch-a/status.json")).get("requestId")),"Batch resume retains successful child identity");

        Path largeLayers=root.resolve("large-layers"); layers(largeLayers,192);
        Path background=root.resolve("background");
        call(true,"submit",json("submit",obj("kind","project","request",projection(model,largeLayers,background,1))).toString());
        call(true,"cancel",background.toString());
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(40);
        String last;
        do { Thread.sleep(100); last=state(background); } while((last.equals("queued")||last.equals("running"))&&System.nanoTime()<deadline);
        check(last.equals("cancelled"),"Background cancellation acknowledged: "+last);
        call(true,"resume",background.toString());
        check(state(background).equals("completed"),"Cancelled task resumes to completion");
        // Kill an actual worker after observing a committed block; resume must recover stale running state.
        Path stale=root.resolve("stale-worker");
        JobService.Launch launch=JobService.launch("project",projection(model,largeLayers,stale,1),64,false);
        deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30); boolean committed=false;
        while(launch.process.isAlive() && System.nanoTime()<deadline) {
            Path checkpoint=stale.resolve("projection-state.json");
            if(Files.isRegularFile(checkpoint)) {
                Map<String,Object> checkpointState=Json.read(checkpoint);
                if(!Json.object(checkpointState.get("blocks")).isEmpty()) { committed=true; break; }
            }
            Thread.sleep(20);
        }
        check(committed && launch.process.isAlive(),"Observed running worker with committed checkpoint");
        boolean duplicateRejected=false;
        try { JobService.launch("project",projection(model,largeLayers,stale,1),64,true); }
        catch(IllegalArgumentException busy) { duplicateRejected=true; }
        check(duplicateRejected,"Active worker prevents duplicate generation");
        launch.process.destroyForcibly(); check(launch.process.waitFor(10,TimeUnit.SECONDS),"Killed worker terminates");
        check("running".equals(state(stale)),"Strong kill leaves recoverable stale running record");
        Map<String,Object> recovered=call(true,"resume",stale.toString());
        check(((Number)recovered.get("reusedBlocks")).intValue()>0,"Stale worker recovery reuses committed blocks");
        check(Json.object(((List<?>)call(true,"artifacts",background.toString()).get("artifacts")).get(0)).get("sha256").equals(
            Json.object(((List<?>)recovered.get("artifacts")).get(0)).get("sha256")),"Killed/resumed output matches completed peer bytes");
        System.out.println("BackendCliTest: all process contracts passed ("+calls+" calls); "+root);
    }
}
