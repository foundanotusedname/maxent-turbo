package density.backend;

import java.io.File;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Persistent headless jobs. Workers are independent JVMs; callers may disconnect. */
public final class JobService {
    private JobService() {}
    public static String kind(Object value) {
        if(!(value instanceof String) || !Arrays.asList("train","train-archive","project","matrix-project","batch").contains(value))
            throw new IllegalArgumentException("Expected job kind train, train-archive, project, matrix-project or batch");
        return (String)value;
    }
    /** Run a job in an independent JVM and wait for its verified terminal result. */
    public static Map<String,Object> run(String kind,Map<String,Object> request) throws IOException,InterruptedException {
        return await(launch(kind,request,defaultHeap(kind,request),false));
    }
    static Map<String,Object> runStreaming(Map<String,Object> request, Consumer<Map<String,Object>> listener)
            throws IOException,InterruptedException {
        return awaitStreaming(launch("matrix-project",request,defaultHeap("matrix-project",request),false,true),listener);
    }
    /** Start a detached JVM, capped at 512 MiB (batch coordinator: 128 MiB) and the caller's smaller heap. */
    public static Map<String,Object> submit(String kind,Map<String,Object> request) throws IOException {
        return submit(kind,request,defaultHeap(kind,request));
    }
    /** Queue and start a detached JVM with an explicit 32..65536 MiB maximum heap. */
    public static Map<String,Object> submit(String kind,Map<String,Object> request,int heapMiB) throws IOException {
        return launch(kind,request,heapMiB,false).queued;
    }
    /** Read persisted state. workerActive reports whether execution currently owns the lock. */
    public static Map<String,Object> status(Path directory) throws IOException {
        JobStore store=new JobStore(directory); Map<String,Object> wrapper=store.request();
        Map<String,Object> state=store.decorate(store.state(),wrapper); state.put("workerActive",store.active());
        Path progress=store.directory.resolve("matrix-project".equals(wrapper.get("kind")) ? "matrix-progress.json" : "projection-state.json");
        if(Files.isRegularFile(progress)) { try { state.put("progress",Json.read(progress)); } catch(IOException ignored) { /* Atomic replacement can briefly race on Windows. */ } }
        return state;
    }
    /** Request a safe-boundary cancellation, without deleting checkpoints. */
    public static Map<String,Object> cancel(Path directory) throws IOException {
        JobStore store=new JobStore(directory); store.request(); Map<String,Object> current=store.state();
        if(!JobStore.terminal((String)current.get("status")))
            Files.write(store.directory.resolve("CANCEL"),new byte[0],StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING);
        Map<String,Object> result=status(directory); result.put("cancellationRequested",Files.exists(store.directory.resolve("CANCEL"))); return result;
    }
    /** Revalidate/recover the saved request; clearing cancellation requires the exclusive lock. */
    public static Map<String,Object> resume(Path directory) throws IOException,InterruptedException {
        return resume(directory,null);
    }
    static Map<String,Object> resume(Path directory, Consumer<Map<String,Object>> listener) throws IOException,InterruptedException {
        JobStore store=new JobStore(directory); Map<String,Object> wrapper=store.request();
        String kind=(String)wrapper.get("kind"); Map<String,Object> request=Json.object(wrapper.get("request"));
        Object previousHeap=store.state().get("workerHeapMiB");
        int heap=previousHeap instanceof Number ? ((Number)previousHeap).intValue()
                : ("matrix-project".equals(kind) ? defaultHeap(kind,request) : defaultHeap(kind));
        if(listener==null) return await(launch(kind,request,heap,true));
        if(!"matrix-project".equals(kind)) throw new IllegalArgumentException("Progress events require a matrix-project job");
        return awaitStreaming(launch(kind,request,heap,true,true),listener);
    }
    /** Verify every inventoried file's ownership, size and digest before returning it. */
    public static Map<String,Object> artifacts(Path directory) throws IOException {
        JobStore store=new JobStore(directory); Map<String,Object> wrapper=store.request(); Map<String,Object> state=store.state();
        if(!"completed".equals(state.get("status"))) throw new IllegalArgumentException("Artifacts require a completed job");
        Map<String,Object> result=Json.read(store.directory.resolve("result.json")); store.verifyArtifacts(result);
        Map<String,Object> out=store.decorate(JobStore.map("status","completed","artifacts",result.get("artifacts")),wrapper);
        if("batch".equals(wrapper.get("kind"))) {
            List<Object> children=new ArrayList<Object>();
            for(Object child:(List<?>)Json.object(wrapper.get("request")).get("jobs")) {
                Map<String,Object> job=Json.object(child); Map<String,Object> childArtifacts=artifacts(JobStore.path(Json.object(job.get("request")),"outputDirectory"));
                childArtifacts.put("id",job.get("id")); children.add(childArtifacts);
            }
            out.put("jobs",children);
        }
        return out;
    }
    /** Remove completed projection checkpoints only, preserving final products and manifests. */
    public static Map<String,Object> cleanup(Path directory) throws IOException {
        JobStore store=new JobStore(directory);
        try(JobStore.Lock lock=store.lock(false)) {
            Map<String,Object> wrapper=store.request(); artifacts(directory);
            Map<String,Object> result;
            if("project".equals(wrapper.get("kind"))) result=projection("cleanup",directory);
            else if("batch".equals(wrapper.get("kind"))) {
                List<Object> children=new ArrayList<Object>();
                for(Object item:(List<?>)Json.object(wrapper.get("request")).get("jobs")) children.add(cleanup(JobStore.path(Json.object(Json.object(item).get("request")),"outputDirectory")));
                result=JobStore.map("jobs",children,"removedFiles",0);
            } else result=JobStore.map("removedFiles",0,"note","Training provenance and diagnostics retained");
            result.put("status","completed"); return store.decorate(result,wrapper);
        }
    }
    static int currentHeapMiB() { return (int)Math.min(Integer.MAX_VALUE,(Runtime.getRuntime().maxMemory()+1048575L)/1048576L); }
    static int defaultHeap(String kind) { return Math.max(32,Math.min("batch".equals(kind) ? 128 : 512,currentHeapMiB())); }
    private static int defaultHeap(String kind, Map<String,Object> request) {
        if ("matrix-project".equals(kind)) return Math.min(currentHeapMiB(), MatrixRequest.maxHeap(MatrixRequest.budget(request)));
        return defaultHeap(kind);
    }
    static int integer(Object value,String name,int minimum,int maximum) {
        if(!(value instanceof Number)) throw new IllegalArgumentException("Expected integer: "+name);
        double n=((Number)value).doubleValue();
        if(!Double.isFinite(n) || n!=Math.rint(n) || n<minimum || n>maximum) throw new IllegalArgumentException("Invalid "+name+"; expected integer "+minimum+".."+maximum);
        return (int)n;
    }
    static final class Launch {
        final JobStore store; final Process process; final Map<String,Object> queued;
        Launch(JobStore store,Process process,Map<String,Object> queued) { this.store=store; this.process=process; this.queued=queued; }
    }
    static Launch launch(String rawKind,Map<String,Object> raw,int heapMiB,boolean resume) throws IOException {
        return launch(rawKind,raw,heapMiB,resume,false);
    }
    private static Launch launch(String rawKind,Map<String,Object> raw,int heapMiB,boolean resume,boolean streaming) throws IOException {
        String kind=kind(rawKind); integer(heapMiB,"workerHeapMiB",32,65536);
        if("matrix-project".equals(kind) && heapMiB>MatrixRequest.maxHeap(MatrixRequest.budget(raw)))
            throw new IllegalArgumentException("workerHeapMiB exceeds the matrix budget after JVM overhead");
        Map<String,Object> request=JobStore.copy(raw); JobStore store=new JobStore(JobStore.path(request,"outputDirectory"));
        JobStore.separate(store.directory,JobStore.inputs(kind,request));
        if("batch".equals(kind)) BatchRunner.validate(request,heapMiB);
        Map<String,Object> queued; String token=UUID.randomUUID().toString();
        try(JobStore.Lock lock=store.lock(true)) {
            Map<String,Object> wrapper=store.claim(kind,request); Map<String,Object> previous=store.state();
            if(!resume && Arrays.asList("queued","running").contains(previous.get("status")) && previous.containsKey("generation"))
                throw new IllegalArgumentException("Job is queued or running; use resume after worker termination");
            if(resume) Files.deleteIfExists(store.directory.resolve("CANCEL"));
            queued=store.decorate(previous,wrapper); queued.remove("error"); queued.remove("finishedAtMillis");
            queued.put("status","queued"); queued.put("generation",token); queued.put("queuedAtMillis",System.currentTimeMillis()); queued.put("workerHeapMiB",heapMiB);
            store.state(queued);
        }
        Path portableJar=portableClasspathJar();
        List<String> command=workerCommand(store.directory,token,heapMiB,portableJar);
        if(streaming) command.add(JvmArguments.encode("--progress-events"));
        Process process;
        try {
            ProcessBuilder builder=new ProcessBuilder(command);
            if(portableJar!=null) builder.directory(portableJar.getParent().toFile());
            if(!streaming) builder.redirectOutput(ProcessBuilder.Redirect.appendTo(store.directory.resolve("stdout.log").toFile()));
            builder.redirectError(ProcessBuilder.Redirect.appendTo(store.directory.resolve("stderr.log").toFile()));
            process=builder.start();
        } catch(IOException error) {
            try(JobStore.Lock lock=store.lock(false)) {
                Map<String,Object> state=store.state();
                if(token.equals(state.get("generation"))) { state.put("status","failed"); state.put("error",error.toString()); state.put("finishedAtMillis",System.currentTimeMillis()); store.state(state); }
            }
            throw error;
        }
        return new Launch(store,process,queued);
    }
    private static List<String> workerCommand(Path directory,String generation,int heapMiB,Path portableJar) {
        String executable=System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java";
        List<String> command=new ArrayList<String>();
        command.add(Paths.get(System.getProperty("java.home"),"bin",executable).toString());
        command.add("-Djava.awt.headless=true"); command.add("-Xms16m"); command.add("-Xmx"+heapMiB+"m");
        if (Boolean.getBoolean("density.backend.stageEvents")) command.add("-Ddensity.backend.stageEvents=true");
        command.add(JvmArguments.JVM_OPTION);
        command.add("-Ddensity.backend.workerHeapMiB="+heapMiB);
        command.add("-cp");
        command.add(portableJar==null ? absoluteClasspath() : portableJar.getFileName().toString());
        command.add(JobWorker.class.getName());
        command.add(JvmArguments.encode(directory.toString()));
        command.add(JvmArguments.encode(generation));
        return command;
    }
    /** A relocated Windows ZIP can retain its Unicode directory via the native working directory. */
    static Path portableClasspathJar() {
        if (!System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")) return null;
        String classpath = absoluteClasspath();
        if (classpath.indexOf(File.pathSeparatorChar) >= 0 || classpath.chars().allMatch(c -> c < 128)) return null;
        Path path = Paths.get(classpath);
        String filename = path.getFileName().toString();
        return filename.endsWith(".jar") && filename.chars().allMatch(c -> c < 128) && Files.isRegularFile(path) ? path : null;
    }
    static String absoluteClasspath() {
        StringBuilder result=new StringBuilder();
        for(String entry:System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if(result.length()>0) result.append(File.pathSeparator);
            result.append(Paths.get(entry.isEmpty()?".":entry).toAbsolutePath().normalize());
        }
        return result.toString();
    }
    static Map<String,Object> await(Launch launch) throws IOException,InterruptedException {
        try { launch.process.waitFor(); }
        catch(InterruptedException interrupted) { cancel(launch.store.directory); throw interrupted; }
        return finished(launch);
    }
    private static Map<String,Object> awaitStreaming(Launch launch, Consumer<Map<String,Object>> listener)
            throws IOException,InterruptedException {
        try (BufferedReader output = new BufferedReader(new InputStreamReader(launch.process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = output.readLine()) != null) listener.accept(Json.object(Json.parse(line)));
        } catch (IOException | RuntimeException failure) {
            try { cancel(launch.store.directory); }
            catch (IOException | RuntimeException cancellation) { failure.addSuppressed(cancellation); }
            throw failure;
        }
        return await(launch);
    }
    static Map<String,Object> finished(Launch launch) throws IOException {
        Map<String,Object> state=launch.store.state();
        if(!launch.queued.get("generation").equals(state.get("generation"))) throw new IOException("Worker generation was superseded");
        String status=(String)state.get("status");
        if(!JobStore.terminal(status)) {
            try(JobStore.Lock lock=launch.store.lock(false)) {
                state.put("status","failed"); state.put("error","Worker exited "+launch.process.exitValue()+" without a terminal result"); state.put("finishedAtMillis",System.currentTimeMillis()); launch.store.state(state);
            }
            throw new ExecutionFailure(state);
        }
        if(!"completed".equals(status) || launch.process.exitValue()!=0) throw new ExecutionFailure(state);
        Map<String,Object> result=Json.read(launch.store.directory.resolve("result.json"));
        String kind = String.valueOf(result.get("kind"));
        boolean checkDigest = !"matrix-project".equals(kind) && !"train".equals(kind) && !"train-archive".equals(kind);
        launch.store.verifyArtifacts(result, checkDigest); return result;
    }
    /** A recorded failed/cancelled job; state is safe to expose in an adapter error response. */
    public static final class ExecutionFailure extends IOException {
        public final Map<String,Object> state;
        ExecutionFailure(Map<String,Object> state) { super(String.valueOf(state.get("error"))); this.state=JobStore.copy(state); }
    }
    static Map<String,Object> projection(String method,Object argument) throws IOException {
        return "cleanup".equals(method) ? density.ResumableProjection.cleanup((Path)argument) : density.ResumableProjection.run(Json.object(argument));
    }
    static int execute(Path directory,String generation, Consumer<Map<String,Object>> events) throws IOException {
        JobStore store=new JobStore(directory);
        try(JobStore.Lock lock=store.lock(false)) {
            Map<String,Object> wrapper=store.request(); Map<String,Object> state=store.state();
            if(!generation.equals(state.get("generation"))) throw new IllegalArgumentException("Superseded queued worker");
            state.put("status","running"); state.put("startedAtMillis",System.currentTimeMillis()); state.put("worker",java.lang.management.ManagementFactory.getRuntimeMXBean().getName()); store.state(state);
            Map<String,Object> result;
            try {
                if(Files.exists(directory.resolve("CANCEL"))) throw new java.util.concurrent.CancellationException("Cancelled before execution");
                String kind=(String)wrapper.get("kind"); Map<String,Object> request=Json.object(wrapper.get("request"));
                if("train".equals(kind) || "train-archive".equals(kind)) result=JobTraining.run(store,request,state);
                else if("project".equals(kind)) result=projection("run",request);
                else if("matrix-project".equals(kind)) result=MatrixProjection.compute(request,events);
                else result=BatchRunner.run(request);
                result=store.decorate(result,wrapper);
                String status=(String)result.get("status");
                if(!JobStore.terminal(status)) throw new IOException("Engine returned nonterminal status: "+status);
                if(!result.containsKey("artifacts")) result.put("artifacts",new ArrayList<Object>());
                boolean checkDigest = !"matrix-project".equals(kind) && !"train".equals(kind) && !"train-archive".equals(kind);
                if("completed".equals(status)) store.verifyArtifacts(result, checkDigest);
            } catch(Exception error) {
                String status=error instanceof java.util.concurrent.CancellationException || error instanceof InterruptedException ? "cancelled" : "failed";
                result=store.decorate(JobStore.map("status",status,"error",error.toString(),"artifacts",new ArrayList<Object>()),wrapper);
                error.printStackTrace(System.err);
            }
            if(!result.containsKey("resourcePolicy")) {
                int heap=((Number)state.get("workerHeapMiB")).intValue(); int processes=("train".equals(wrapper.get("kind")) || "train-archive".equals(wrapper.get("kind"))) ? 2 : 1;
                result.put("resourcePolicy",JobStore.map("workerHeapMiB",heap,"workerUsableMaxHeapMiB",currentHeapMiB(),"simultaneousJvmCount",processes,
                    "estimatedMaximumMemoryMiB",processes*(heap+64L),"perJvmOverheadEstimateMiB",64,"defaultWorkerHeapCapMiB",512,"defaultBatchCoordinatorHeapCapMiB",128,
                    "memoryPolicy","Smaller caller heaps are respected; explicit submit heap overrides the default. Estimates are not RSS limits."));
            }
            FilesEx.writeJson(directory.resolve("result.json"),result);
            Map<String,Object> terminal=store.decorate(store.state(),wrapper); terminal.put("status",result.get("status")); terminal.put("finishedAtMillis",System.currentTimeMillis());
            if(result.containsKey("error")) terminal.put("error",result.get("error")); else terminal.remove("error");
            terminal.put("resultFile",directory.resolve("result.json").toString()); store.state(terminal);
            return "completed".equals(result.get("status")) ? 0 : "cancelled".equals(result.get("status")) ? 3 : 1;
        }
    }
}
