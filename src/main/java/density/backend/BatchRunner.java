package density.backend;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Bounded independent JVM workers, preserving every child's terminal state. */
public final class BatchRunner {
    private BatchRunner() {}
    /** Validate all resource limits and child directory collisions before creating outputs. */
    public static Map<String,Object> validate(Map<String,Object> request,int coordinatorHeapMiB) throws IOException {
        Path directory=JobStore.path(request,"outputDirectory");
        int workers=JobService.integer(request.get("workers"),"workers",1,256);
        int heap=JobService.integer(request.get("workerHeapMiB"),"workerHeapMiB",32,65536);
        int budget=JobService.integer(request.get("memoryBudgetMiB"),"memoryBudgetMiB",1,Integer.MAX_VALUE);
        Object jobs=request.get("jobs");
        if(!(jobs instanceof List) || ((List<?>)jobs).isEmpty()) throw new IllegalArgumentException("Batch jobs must be a nonempty array");
        Set<String> ids=new HashSet<String>(); List<Path> outputs=new ArrayList<Path>(),inputs=new ArrayList<Path>(); List<Long> estimates=new ArrayList<Long>(); List<Object> plans=new ArrayList<Object>();
        for(Object item:(List<?>)jobs) {
            Map<String,Object> job=Json.object(item); Object id=job.get("id");
            if(!(id instanceof String) || !((String)id).matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}") || !ids.add(((String)id).toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException("Invalid or duplicate batch job id: "+id);
            String kind=JobService.kind(job.get("kind"));
            if("batch".equals(kind)) throw new IllegalArgumentException("Nested batches are not supported");
            Map<String,Object> child=Json.object(job.get("request")); Path output=new JobStore(JobStore.path(child,"outputDirectory")).directory;
            if(directory.startsWith(output)) throw new IllegalArgumentException("Child directory contains the batch directory: "+output);
            for(Path seen:outputs) if(output.startsWith(seen) || seen.startsWith(output)) throw new IllegalArgumentException("Batch child directories collide: "+output+" and "+seen);
            outputs.add(output);
            inputs.addAll(JobStore.inputs(kind,child));
            int threads=1;
            if(child.containsKey("options")) {
                Map<String,Object> options=Json.object(child.get("options"));
                if(options.containsKey("threads")) threads=JobService.integer(options.get("threads"),"threads",1,65536);
            }
            int processes="train".equals(kind) ? 2 : 1;
            long estimate=(long)processes*(heap+64L); estimates.add(estimate);
            plans.add(JobStore.map("id",id,"kind",kind,"outputDirectory",output.toString(),"workerHeapMiB",heap,"simultaneousJvmCount",processes,"estimatedMemoryMiB",estimate,"engineThreads",threads));
        }
        JobStore.separate(directory,inputs); for(Path output:outputs) JobStore.separate(output,inputs);
        int effective=Math.min(workers,outputs.size()); Collections.sort(estimates,Collections.reverseOrder());
        long reserved=coordinatorHeapMiB+64L; for(int i=0;i<effective;i++) reserved+=estimates.get(i);
        if(reserved>budget) throw new IllegalArgumentException("Batch memory budget "+budget+" MiB is below estimated "+reserved+" MiB for "+effective+" workers");
        return JobStore.map("requestedWorkers",workers,"effectiveWorkers",effective,"workerHeapMiB",heap,"memoryBudgetMiB",budget,
            "estimatedMaximumMemoryMiB",reserved,"coordinatorHeapMiB",coordinatorHeapMiB,"perJvmOverheadEstimateMiB",64,
            "defaultWorkerHeapCapMiB",512,"defaultBatchCoordinatorHeapCapMiB",128,
            "memoryPolicy","Estimate includes coordinator, each worker, and each training engine JVM. Heap limits are not RSS limits.","jobs",plans);
    }
    /** Execute/revalidate children; child failures are isolated and retained in the result. */
    public static Map<String,Object> run(Map<String,Object> request) throws IOException,InterruptedException {
        int configured=Integer.getInteger("density.backend.workerHeapMiB",JobService.currentHeapMiB());
        Map<String,Object> policy=validate(request,configured); policy.put("coordinatorUsableMaxHeapMiB",JobService.currentHeapMiB()); Path directory=JobStore.path(request,"outputDirectory");
        int workers=((Number)policy.get("effectiveWorkers")).intValue(),heap=((Number)policy.get("workerHeapMiB")).intValue();
        List<?> jobs=(List<?>)request.get("jobs"); List<Object> results=new ArrayList<Object>(Collections.nCopies(jobs.size(),null));
        Map<Integer,JobService.Launch> active=new LinkedHashMap<Integer,JobService.Launch>();
        int next=0,maximum=0; boolean cancelled=false,failed=false;
        try {
            while(next<jobs.size() || !active.isEmpty()) {
                if(Files.exists(directory.resolve("CANCEL"))) cancelled=true;
                while(!cancelled && next<jobs.size() && active.size()<workers) {
                    int index=next++; Map<String,Object> job=Json.object(jobs.get(index)); Map<String,Object> child=Json.object(job.get("request"));
                    try {
                        Path output=JobStore.path(child,"outputDirectory");
                        JobService.Launch launched=JobService.launch((String)job.get("kind"),child,heap,Files.isRegularFile(output.resolve("request.json")));
                        active.put(index,launched); maximum=Math.max(maximum,active.size());
                    } catch(Exception error) {
                        failed=true; results.set(index,JobStore.map("id",job.get("id"),"status","failed","jobDirectory",child.get("outputDirectory"),"requestId",JobStore.identity((String)job.get("kind"),child),"error",error.toString()));
                    }
                }
                Iterator<Map.Entry<Integer,JobService.Launch>> iterator=active.entrySet().iterator();
                while(iterator.hasNext()) {
                    Map.Entry<Integer,JobService.Launch> entry=iterator.next(); JobService.Launch launch=entry.getValue();
                    if(cancelled) JobService.cancel(launch.store.directory);
                    if(launch.process.isAlive()) continue;
                    Map<String,Object> child;
                    try { child=JobService.finished(launch); }
                    catch(JobService.ExecutionFailure error) { child=error.state; }
                    catch(Exception error) { child=JobStore.map("status","failed","jobDirectory",launch.store.directory.toString(),"requestId",launch.queued.get("requestId"),"error",error.toString()); }
                    child.put("id",Json.object(jobs.get(entry.getKey())).get("id")); child.put("workerExitCode",launch.process.exitValue()); results.set(entry.getKey(),child);
                    if(!"completed".equals(child.get("status"))) failed=true;
                    iterator.remove();
                }
                if(cancelled && active.isEmpty()) break;
                if(!active.isEmpty()) TimeUnit.MILLISECONDS.sleep(100);
            }
        } catch(InterruptedException interrupted) {
            for(JobService.Launch launch:active.values()) JobService.cancel(launch.store.directory);
            throw interrupted;
        }
        for(int i=0;i<results.size();i++) if(results.get(i)==null) {
            Map<String,Object> job=Json.object(jobs.get(i)); Map<String,Object> child=Json.object(job.get("request"));
            results.set(i,JobStore.map("id",job.get("id"),"status","cancelled","jobDirectory",child.get("outputDirectory"),"requestId",JobStore.identity((String)job.get("kind"),child),"error","Batch cancelled before child launch"));
        }
        Map<String,Object> result=JobStore.map("status",cancelled ? "cancelled" : failed ? "failed" : "completed","jobs",results,
            "maximumActiveWorkers",maximum,"effectiveWorkers",workers,"resourcePolicy",policy,"artifacts",new ArrayList<Object>());
        if(cancelled || failed) result.put("error",cancelled ? "Batch cancelled" : "One or more child jobs failed"); return result;
    }
}
