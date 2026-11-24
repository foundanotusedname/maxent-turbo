package density.backend;

import density.PreparedInputs;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

/** Stable UTF-8 JSON command adapter with optional NDJSON projection events. */
public final class BackendCli {
    private BackendCli() {}
    private static final List<String> COMMANDS=Arrays.asList("help","model-import","model-inspect","model-verify","inputs-prepare","train","train-archive","project","matrix-plan","matrix-project","preflight","batch","submit","status","cancel","resume","artifacts","cleanup");
    public static void main(String[] args) {
        PrintStream response=System.out; System.setOut(System.err);
        long started=System.nanoTime();
        List<String> arguments=new ArrayList<String>(Arrays.asList(JvmArguments.decode(args)));
        boolean streaming=arguments.remove("--progress-events");
        String command=arguments.isEmpty() ? "help" : arguments.get(0); int exit=0; Map<String,Object> envelope;
        Consumer<Map<String,Object>> events=streaming ? event -> {
            MatrixProgress.write(response,event);
            if(response.checkError()) throw new UncheckedIOException(new IOException("Progress output closed"));
        } : null;
        try {
            if(!COMMANDS.contains(command)) throw new IllegalArgumentException("Unknown command: "+command);
            if(streaming && !"matrix-project".equals(command) && !"resume".equals(command))
                throw new IllegalArgumentException("--progress-events requires matrix-project or resume of a matrix-project job");
            if(arguments.contains("--progress-events") || ("help".equals(command) ? arguments.size()>1 : arguments.size()!=2))
                throw new IllegalArgumentException("Usage: BackendCli <command> <request.json or job-directory> [--progress-events]");
            Map<String,Object> result=dispatch(command,arguments.size()==2 ? arguments.get(1) : null,events);
            boolean success=!"preflight".equals(command) || Boolean.TRUE.equals(result.get("ok"));
            envelope=JobStore.map("ok",success,"command",command,"result",result);
            if(!success) {
                exit=2;
                envelope.put("error",JobStore.map("code","PREFLIGHT_FAILED","message","See the preflight diagnostics"));
            }
            if(streaming) MatrixProgress.write(response,MatrixProgress.complete(result,started));
        } catch(Exception error) {
            Map<String,Object> detail=JobStore.map("code","EXECUTION_FAILED","message",error.getMessage()==null ? error.toString() : error.getMessage()); exit=1;
            if(error instanceof IllegalArgumentException) { detail.put("code","INVALID_REQUEST"); exit=2; }
            if(error instanceof JobService.ExecutionFailure) {
                Map<String,Object> state=((JobService.ExecutionFailure)error).state; detail.put("job",state);
                if("cancelled".equals(state.get("status"))) { detail.put("code","CANCELLED"); exit=3; }
            }
            if(error instanceof InterruptedException) { detail.put("code","CANCELLED"); exit=3; Thread.currentThread().interrupt(); }
            envelope=JobStore.map("ok",false,"command",command,"error",detail);
            if(streaming) MatrixProgress.write(response,MatrixProgress.error((String)detail.get("code"),detail.get("message")));
        }
        MatrixProgress.write(response,envelope); System.exit(exit);
    }
    private static Map<String,Object> dispatch(String command,String argument,Consumer<Map<String,Object>> events) throws Exception {
        if("help".equals(command)) return JobStore.map("schemaVersion",1,"commands",COMMANDS,"usage","java -jar maxent-matrix.jar <command> <request.json or job-directory> [--progress-events]","exitCodes",JobStore.map("success",0,"executionFailure",1,"invalidRequest",2,"cancelled",3),
            "resourcePolicy",JobStore.map("defaultWorkerHeapCapMiB",512,"defaultBatchCoordinatorHeapCapMiB",128,"minimumWorkerHeapMiB",32,"maximumWorkerHeapMiB",65536,"perJvmOverheadEstimateMiB",64,
                "memoryPolicy","Defaults respect the caller's smaller heap. Explicit submit workerHeapMiB overrides defaults. Batch budgets include the coordinator and two JVMs per training worker; heap limits are not RSS limits."));
        Path path=Paths.get(argument).toAbsolutePath().normalize();
        if("model-inspect".equals(command)) return ModelArchive.open(path).manifest();
        if("model-verify".equals(command)) return ModelArchive.verify(path);
        if("status".equals(command)) return JobService.status(path);
        if("cancel".equals(command)) return JobService.cancel(path);
        if("resume".equals(command)) return JobService.resume(path,events);
        if("artifacts".equals(command)) return JobService.artifacts(path);
        if("cleanup".equals(command)) return JobService.cleanup(path);
        Map<String,Object> request=Json.read(path);
        if ("inputs-prepare".equals(command)) return PreparedInputs.prepare(request);
        if ("matrix-plan".equals(command)) return MatrixProjection.plan(request);
        if ("preflight".equals(command)) return MatrixPreflight.check(request);
        if ("matrix-project".equals(command) && events!=null) return JobService.runStreaming(request,events);
        if("model-import".equals(command)) {
            if(request.containsKey("sourceDirectory")) return ModelArchive.importArchive(request);
            Map<String,Object> defaults=request.containsKey("defaults") ? Json.object(request.get("defaults")) : Collections.<String,Object>emptyMap();
            Map<String,Object> metadata=request.containsKey("metadata") ? Json.object(request.get("metadata")) : Collections.<String,Object>emptyMap();
            ModelBundle bundle=ModelBundle.importModel(JobStore.path(request,"lambdas"),JobStore.path(request,"outputDirectory"),defaults,metadata);
            return bundle.manifest();
        }
        if("submit".equals(command)) {
            String kind=JobService.kind(request.get("kind")); Map<String,Object> work=Json.object(request.get("request"));
            return request.containsKey("workerHeapMiB") ? JobService.submit(kind,work,JobService.integer(request.get("workerHeapMiB"),"workerHeapMiB",32,65536)) : JobService.submit(kind,work);
        }
        return JobService.run(command,request);
    }
}
