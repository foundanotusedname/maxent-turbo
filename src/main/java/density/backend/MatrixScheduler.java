package density.backend;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** At most one planned batch is active. Output tasks own separate files within a batch. */
final class MatrixScheduler implements AutoCloseable {
    interface WriteBlock { void write() throws IOException; }

    private final ForkJoinPool prediction;
    private final ExecutorService output;
    private final int predictionThreads;
    private final CancellationMonitor cancel;
    private final List<GeoTiffWriter.BlockEncoder> allocatedEncoders =
            Collections.synchronizedList(new ArrayList<GeoTiffWriter.BlockEncoder>());
    private final ThreadLocal<Map<GeoTiffWriter.Layout,GeoTiffWriter.BlockEncoder>> encoders =
            ThreadLocal.withInitial(IdentityHashMap::new);

    MatrixScheduler(int parallelism) {
        this(parallelism, CancellationMonitor.none());
    }

    MatrixScheduler(int parallelism, CancellationMonitor cancel) {
        this.cancel = cancel != null ? cancel : CancellationMonitor.none();
        if (parallelism <= 1) {
            predictionThreads = 1;
            prediction = null;
            output = null;
        } else {
            int writerThreads = Math.min(4, Math.max(2, parallelism / 2));
            predictionThreads = parallelism;
            prediction = new ForkJoinPool(predictionThreads);
            output = Executors.newFixedThreadPool(writerThreads);
        }
    }

    int rowTasks(int models) { return Math.max(1, predictionThreads / models); }

    <T> List<T> inputs(List<Callable<T>> tasks) throws IOException, InterruptedException {
        return inputs(tasks, null);
    }

    private static final class IndexedItem<T> {
        final int index;
        final T value;
        IndexedItem(int index, T value) { this.index = index; this.value = value; }
    }

    @SuppressWarnings("unchecked")
    <T> List<T> inputs(List<Callable<T>> tasks, Consumer<T> onComplete) throws IOException, InterruptedException {
        cancel.check("Matrix input");
        if (tasks.isEmpty()) return new ArrayList<T>(0);
        if (prediction == null || tasks.size() == 1) {
            List<T> results = new ArrayList<T>(tasks.size());
            for (Callable<T> task : tasks) {
                cancel.check("Matrix input");
                T item;
                try { item = task.call(); }
                catch (Exception failure) { throw propagate(failure); }
                results.add(item);
                if (onComplete != null) onComplete.accept(item);
            }
            return results;
        }
        CompletionService<IndexedItem<T>> complete = new ExecutorCompletionService<IndexedItem<T>>(prediction);
        List<Future<IndexedItem<T>>> submitted = new ArrayList<Future<IndexedItem<T>>>(tasks.size());
        for (int i = 0; i < tasks.size(); i++) {
            final int index = i;
            final Callable<T> task = tasks.get(i);
            submitted.add(complete.submit(() -> {
                cancel.check("Matrix input");
                return new IndexedItem<T>(index, task.call());
            }));
        }
        Object[] ordered = new Object[tasks.size()];
        boolean completedAll = false;
        try {
            int done = 0;
            while (done < tasks.size()) {
                cancel.check("Matrix input");
                Future<IndexedItem<T>> ready = complete.poll(CancellationMonitor.POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
                if (ready == null) continue;
                IndexedItem<T> item = result(ready);
                ordered[item.index] = item.value;
                done++;
                if (onComplete != null) onComplete.accept(item.value);
            }
            completedAll = true;
        } finally {
            if (!completedAll) {
                for (Future<IndexedItem<T>> f : submitted) f.cancel(true);
            }
        }
        List<T> results = new ArrayList<T>(tasks.size());
        for (Object item : ordered) results.add((T) item);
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
        awaitWrites(processAsync(batch, null));
    }

    List<Future<?>> processAsync(List<Callable<WriteBlock>> batch, List<Future<?>> previousWrites)
            throws IOException, InterruptedException {
        cancel.check("Matrix projection");
        List<WriteBlock> ready = new ArrayList<WriteBlock>(batch.size());
        if (prediction == null) {
            for (Callable<WriteBlock> task : batch) {
                cancel.check("Matrix projection");
                try { ready.add(task.call()); }
                catch (Exception failure) { throw propagate(failure); }
            }
        } else {
            CompletionService<WriteBlock> complete = new ExecutorCompletionService<WriteBlock>(prediction);
            List<Future<WriteBlock>> submitted = new ArrayList<Future<WriteBlock>>(batch.size());
            for (Callable<WriteBlock> task : batch) {
                submitted.add(complete.submit(() -> {
                    cancel.check("Matrix projection");
                    return task.call();
                }));
            }
            boolean completedAll = false;
            try {
                int done = 0;
                while (done < batch.size()) {
                    cancel.check("Matrix projection");
                    Future<WriteBlock> finished = complete.poll(CancellationMonitor.POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
                    if (finished == null) continue;
                    ready.add(result(finished));
                    done++;
                }
                completedAll = true;
            } finally {
                if (!completedAll) {
                    for (Future<WriteBlock> f : submitted) f.cancel(true);
                }
            }
        }
        awaitWrites(previousWrites);
        cancel.check("Matrix projection");
        List<Future<?>> writes = new ArrayList<Future<?>>(ready.size());
        for (WriteBlock block : ready) write(block, writes);
        return writes;
    }

    void awaitWrites(List<Future<?>> writes) throws IOException, InterruptedException {
        if (writes == null || writes.isEmpty()) return;
        for (Future<?> write : writes) result(write);
    }

    void drainWritesQuietly(List<Future<?>> writes) {
        if (writes == null || writes.isEmpty()) return;
        boolean interrupted = Thread.interrupted();
        try {
            for (Future<?> write : writes) {
                while (true) {
                    try {
                        write.get();
                        break;
                    } catch (InterruptedException ignored) {
                        interrupted = true;
                    } catch (ExecutionException | CancellationException ignored) {
                        break;
                    }
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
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
        boolean forceInterrupt = cancel.isCancelled();
        stop(prediction, forceInterrupt);
        stop(output, false);
        for (GeoTiffWriter.BlockEncoder encoder : allocatedEncoders) encoder.close();
        encoders.remove();
    }

    private static void stop(ExecutorService executor, boolean interruptNow) {
        if (executor == null) return;
        if (interruptNow) executor.shutdownNow();
        else executor.shutdown();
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
