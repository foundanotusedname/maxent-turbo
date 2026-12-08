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
    private final ExecutorService prefetch;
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
            prefetch = null;
            output = null;
        } else {
            int ioThreads = Math.min(4, Math.max(2, parallelism / 2));
            predictionThreads = parallelism;
            prediction = new ForkJoinPool(predictionThreads);
            prefetch = Executors.newFixedThreadPool(ioThreads);
            output = Executors.newFixedThreadPool(ioThreads);
        }
    }

    int predictionThreads() { return predictionThreads; }

    int rowTasks(int models) {
        if (predictionThreads <= 1 || models <= 0) return 1;
        // Over-decompose strips into fine-grained row chunks so ForkJoin work-stealing
        // absorbs per-species feature-count imbalance without idling cores near strip ends.
        int target = (predictionThreads * 4 + models - 1) / models;
        return Math.min(16, Math.max(2, target));
    }

    void intersectMask(final boolean[][] layers, final boolean[] mask, final int cells) {
        if (prediction == null || cells < 65536) {
            System.arraycopy(layers[0], 0, mask, 0, cells);
            for (int l = 1; l < layers.length; l++) {
                boolean[] valid = layers[l];
                for (int i = 0; i < cells; i++) mask[i] &= valid[i];
            }
            return;
        }
        final int chunks = Math.min(predictionThreads, Math.max(1, cells / 16384));
        List<Callable<Void>> tasks = new ArrayList<Callable<Void>>(chunks);
        for (int c = 0; c < chunks; c++) {
            final int from = (int) ((long) cells * c / chunks);
            final int to = (int) ((long) cells * (c + 1) / chunks);
            tasks.add(() -> {
                System.arraycopy(layers[0], from, mask, from, to - from);
                for (int l = 1; l < layers.length; l++) {
                    boolean[] valid = layers[l];
                    for (int i = from; i < to; i++) mask[i] &= valid[i];
                }
                return null;
            });
        }
        List<Future<Void>> futures = prediction.invokeAll(tasks);
        for (Future<Void> f : futures) {
            try { f.get(); }
            catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Mask intersection interrupted");
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof RuntimeException) throw (RuntimeException) cause;
                throw new RuntimeException(cause);
            }
        }
    }

    List<Future<Long>> prefetchAsync(List<Callable<Void>> tasks) {
        if (prefetch == null || tasks.isEmpty()) return null;
        List<Future<Long>> futures = new ArrayList<Future<Long>>(tasks.size());
        for (Callable<Void> task : tasks) {
            futures.add(prefetch.submit(() -> {
                cancel.check("Raster read");
                long t0 = System.nanoTime();
                task.call();
                return System.nanoTime() - t0;
            }));
        }
        return futures;
    }

    long awaitPrefetch(List<Future<Long>> futures) throws IOException, InterruptedException {
        if (futures == null || futures.isEmpty()) return 0L;
        long maxNanos = 0L;
        boolean completedAll = false;
        try {
            for (Future<Long> f : futures) {
                while (true) {
                    cancel.check("Raster read");
                    try {
                        Long elapsed = f.get(CancellationMonitor.POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
                        if (elapsed != null && elapsed > maxNanos) maxNanos = elapsed;
                        break;
                    } catch (TimeoutException stillReading) {
                        // Loop and re-check cancel.
                    } catch (ExecutionException failure) {
                        throw propagate(failure.getCause());
                    }
                }
            }
            completedAll = true;
            return maxNanos;
        } finally {
            if (!completedAll) {
                for (Future<Long> f : futures) f.cancel(true);
            }
        }
    }

    void drainPrefetchQuietly(List<Future<Long>> futures) {
        if (futures == null || futures.isEmpty()) return;
        for (Future<Long> f : futures) f.cancel(true);
        boolean interrupted = Thread.interrupted();
        try {
            for (Future<Long> f : futures) {
                while (true) {
                    try {
                        f.get();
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

    void forceAll(List<MatrixOutput> outputs) throws IOException, InterruptedException {
        if (outputs.isEmpty()) return;
        if (output == null || outputs.size() == 1) {
            for (MatrixOutput product : outputs) product.force();
            return;
        }
        List<Future<?>> futures = new ArrayList<Future<?>>(outputs.size());
        for (MatrixOutput product : outputs) {
            futures.add(output.submit(() -> {
                product.force();
                return null;
            }));
        }
        for (Future<?> f : futures) result(f);
    }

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
        stop(prefetch, forceInterrupt);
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
