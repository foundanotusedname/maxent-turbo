package density.backend;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

/** At most one planned batch is active. Output tasks own separate files within a batch. */
final class MatrixScheduler implements AutoCloseable {
    interface WriteBlock { void write() throws IOException; }

    private final ForkJoinPool prediction;
    private final ExecutorService output;
    private final int predictionThreads;
    private final List<GeoTiffWriter.BlockEncoder> allocatedEncoders =
            Collections.synchronizedList(new ArrayList<GeoTiffWriter.BlockEncoder>());
    private final ThreadLocal<Map<GeoTiffWriter.Layout,GeoTiffWriter.BlockEncoder>> encoders =
            ThreadLocal.withInitial(IdentityHashMap::new);

    MatrixScheduler(int parallelism) {
        int writerThreads = parallelism == 1 ? 0 : Math.max(1, parallelism / 4);
        predictionThreads = parallelism - writerThreads;
        prediction = predictionThreads == 1 ? null : new ForkJoinPool(predictionThreads);
        output = writerThreads == 0 ? null : Executors.newFixedThreadPool(writerThreads);
    }

    int rowTasks(int models) { return Math.max(1, predictionThreads / models); }

    <T> List<T> inputs(List<Callable<T>> tasks) throws IOException, InterruptedException {
        List<T> results = new ArrayList<T>(tasks.size());
        if (prediction == null || tasks.size() == 1) {
            for (Callable<T> task : tasks) {
                try { results.add(task.call()); }
                catch (Exception failure) { throw propagate(failure); }
            }
        } else {
            for (Future<T> task : prediction.invokeAll(tasks)) results.add(result(task));
        }
        return results;
    }

    byte[] compress(GeoTiffWriter.Layout layout, byte[] raw) {
        GeoTiffWriter.BlockEncoder encoder = encoders.get().computeIfAbsent(layout, selected -> {
            GeoTiffWriter.BlockEncoder created = selected.newEncoder();
            allocatedEncoders.add(created);
            return created;
        });
        return encoder.compress(raw);
    }

    void process(List<Callable<WriteBlock>> batch) throws IOException, InterruptedException {
        List<Future<?>> writes = new ArrayList<Future<?>>(batch.size());
        if (prediction == null) {
            for (Callable<WriteBlock> task : batch) {
                WriteBlock block;
                try { block = task.call(); }
                catch (Exception failure) { throw propagate(failure); }
                write(block, writes);
            }
        } else {
            CompletionService<WriteBlock> complete = new ExecutorCompletionService<WriteBlock>(prediction);
            for (Callable<WriteBlock> task : batch) complete.submit(task);
            for (int i = 0; i < batch.size(); i++) write(result(complete.take()), writes);
        }
        for (Future<?> write : writes) result(write);
    }

    private void write(WriteBlock block, List<Future<?>> writes) throws IOException {
        if (output == null) block.write();
        else writes.add(output.submit(() -> { block.write(); return null; }));
    }

    private static <T> T result(Future<T> future) throws InterruptedException, IOException {
        try { return future.get(); }
        catch (ExecutionException failure) { throw propagate(failure.getCause()); }
    }

    private static IOException propagate(Throwable failure) throws InterruptedException {
        if (failure instanceof InterruptedException) throw (InterruptedException) failure;
        if (failure instanceof IOException) return (IOException) failure;
        if (failure instanceof RuntimeException) throw (RuntimeException) failure;
        if (failure instanceof Error) throw (Error) failure;
        return new IOException(failure);
    }

    @Override public void close() {
        stop(prediction);
        stop(output);
        for (GeoTiffWriter.BlockEncoder encoder : allocatedEncoders) encoder.close();
        encoders.remove();
    }

    private static void stop(ExecutorService executor) {
        if (executor == null) return;
        executor.shutdown();
        boolean interrupted = Thread.interrupted();
        try {
            while (!executor.isTerminated()) {
                try { executor.awaitTermination(1, TimeUnit.SECONDS); }
                catch (InterruptedException stop) { interrupted = true; }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
