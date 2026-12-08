package density.backend;

import density.MatrixKernel;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.Future;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Shared-input, restartable MaxEnt projection across scenarios and species. */
public final class MatrixProjection {
    private static final String ENGINE_VERSION = "matrix-4";
    private static final long COMMIT_EVERY = 8;
    private static final Set<String> JOB_FILES = new HashSet<String>(Arrays.asList(
            ".job.lock", ".matrix.lock", "request.json", "status.json", "result.json", "CANCEL", "stdout.log", "stderr.log"));

    private MatrixProjection() { }

    /** Validate and describe a matrix without creating any outputs. */
    public static Map<String,Object> plan(Map<String,Object> request) throws IOException {
        MatrixRequest config = new MatrixRequest(request, JobService.currentHeapMiB());
        if (config.speciesFirst) MatrixOutput.validateSpeciesFolders(config, fingerprint(config.request));
        return config.description();
    }

    /** Run in the caller's process. The CLI instead uses the existing isolated job worker. */
    public static Map<String,Object> run(Map<String,Object> request) throws IOException, InterruptedException {
        return compute(request, null);
    }

    /** Run in the caller's process and emit progress and terminal events on the calling thread. */
    public static Map<String,Object> run(Map<String,Object> request, Consumer<Map<String,Object>> events)
            throws IOException, InterruptedException {
        if (events == null) return run(request);
        long started = System.nanoTime();
        Map<String,Object> result;
        try {
            result = compute(request, events);
        } catch (IOException | InterruptedException | RuntimeException failure) {
            String code = "EXECUTION_FAILED";
            if (failure instanceof InterruptedException || failure instanceof CancellationException) code = "CANCELLED";
            if (failure instanceof IllegalArgumentException) code = "INVALID_REQUEST";
            try {
                events.accept(MatrixProgress.error(code, failure.getMessage() == null ? failure.toString() : failure.getMessage()));
            } catch (RuntimeException listenerFailure) {
                if (listenerFailure != failure) failure.addSuppressed(listenerFailure);
            }
            throw failure;
        }
        events.accept(MatrixProgress.complete(result, started));
        return result;
    }

    static Map<String,Object> compute(Map<String,Object> request, Consumer<Map<String,Object>> events)
            throws IOException, InterruptedException {
        long started = System.nanoTime();
        long cpuStarted = cpuTime();
        MatrixRequest config = new MatrixRequest(request, JobService.currentHeapMiB());
        Files.createDirectories(config.output);
        Path lockPath = config.output.resolve(".matrix.lock");
        if (Files.isSymbolicLink(lockPath)) throw new IOException("Symlinked matrix lock: " + lockPath);
        try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = acquire(channel);
             CancellationMonitor cancel = CancellationMonitor.forDirectory(config.output)) {
            cancel.check("Matrix projection");
            Path work = FilesEx.resolveInside(config.output, ".matrix/state.json").getParent();
            String owner = fingerprint(config.request);
            claim(config.output, work, owner);
            MatrixOutput.claimSpeciesFolders(config, owner);
            Path sealsPath = FilesEx.resolveInside(work, "sources");
            Files.createDirectories(sealsPath);
            MatrixProgress progress = events == null ? null : new MatrixProgress(config, events);

            long prepareNanos = System.nanoTime() - started;
            long auditBytes = 0, kernelCalls = 0, written = 0, reused = 0, computeNanos = 0, verifyNanos = 0, reusedSeals = 0;
            List<Object> scenarios = new ArrayList<Object>();
            List<Object> artifacts = new ArrayList<Object>();
            List<Object> binaryProducts = new ArrayList<Object>();
            Map<Path,SharedScenarioSource.Seal> seals = new LinkedHashMap<Path,SharedScenarioSource.Seal>();
            for (MatrixRequest.Scenario scenario : config.scenarios) {
                cancel.check("Matrix projection");
                if (progress != null) progress.startScenario();
                Path sceneWork = FilesEx.resolveInside(work, "scenarios/" + scenario.id);
                Files.createDirectories(sceneWork);
                long auditStart = System.nanoTime(), scenarioAuditBytes = 0;
                boolean recovering = Files.isRegularFile(sceneWork.resolve("journal.json"));
                SceneResult result;
                long scenarioPreparation;
                try (MatrixScheduler scheduler = new MatrixScheduler(config.parallelism, cancel)) {
                    List<Callable<SharedScenarioSource.Seal>> inspections = new ArrayList<Callable<SharedScenarioSource.Seal>>();
                    for (SharedScenarioSource.Layer layer : scenario.distinct.values()) {
                        if (!seals.containsKey(layer.path)) inspections.add(() -> SharedScenarioSource.Seal.open(
                                layer, sealsPath, config.inputSeals, config.verification, recovering, cancel));
                    }
                    final int totalLayers = inspections.size();
                    final AtomicInteger doneLayers = new AtomicInteger();
                    final boolean skipAudit = "none".equals(config.verification);
                    if (progress != null && totalLayers > 0) {
                        if (skipAudit) {
                            progress.log("Skipped source raster SHA-256 audit for scenario [" + scenario.id + "] (metadata check only).");
                        } else {
                            progress.startAudit(scenario.id, totalLayers);
                        }
                    }
                    for (SharedScenarioSource.Seal seal : scheduler.inputs(inspections, seal -> {
                        if (progress != null && !skipAudit) {
                            progress.auditLayer(scenario.id, doneLayers.incrementAndGet(), totalLayers, auditStart, seal);
                        }
                    })) {
                        seals.put(seal.layer.path, seal);
                        scenarioAuditBytes += seal.auditBytes;
                        if (seal.reused) reusedSeals++;
                    }
                    if (progress != null && totalLayers > 0 && !skipAudit) {
                        progress.log(String.format(Locale.ROOT,
                                "Source raster audit complete for scenario [%s]: %d layers, %.1f MiB in %.2f s.",
                                scenario.id, totalLayers, scenarioAuditBytes / 1048576.0,
                                (System.nanoTime() - auditStart) / 1e9));
                    }
                    cancel.check("Matrix projection");
                    Map<String,Object> sources = new LinkedHashMap<String,Object>();
                    for (SharedScenarioSource.Layer layer : scenario.distinct.values()) sources.put(layer.path.toString(), seals.get(layer.path).identity);
                    String sceneId = fingerprint(JobStore.map("job", owner, "scenario", scenario.description(), "sources", sources,
                            "packages", packageIds(config)));
                    TileJournal journal = new TileJournal(sceneWork.resolve("journal.json"), sceneId, scenario.layouts[0].blockCount);
                    scenarioPreparation = System.nanoTime() - auditStart;
                    result = project(config, scenario, sceneWork, journal, seals, scheduler, progress, cancel);
                }
                auditBytes += scenarioAuditBytes;
                prepareNanos += scenarioPreparation;
                artifacts.addAll(result.artifacts);
                binaryProducts.addAll(result.binaryProducts);
                kernelCalls += result.predictionCalls;
                written += result.computed;
                reused += result.reused;
                computeNanos += result.computeNanos;
                verifyNanos += result.verifyNanos;
                scenarios.add(JobStore.map("id", scenario.id, "grid", SharedScenarioSource.geometry(scenario.layouts[0].geometry),
                        "computedBlocks", result.computed, "reusedBlocks", result.reused, "uniqueNativeBlocks", scenario.nativeBlocks,
                        "decodedNativeBlocks", result.decoded, "compressedBytesRead", result.compressedBytes,
                        "inputAuditBytes", scenarioAuditBytes, "predictionCalls", result.predictionCalls, "legacySummaries", result.summaries,
                        "timings", JobStore.map("prepareMillis", ms(scenarioPreparation), "computeAndWriteMillis", ms(result.computeNanos),
                                "artifactVerificationMillis", ms(result.verifyNanos), "readMillis", ms(result.readNanos),
                                "commitMillis", ms(result.commitNanos))));
                if (progress != null) progress.completeScenario(scenario);
            }
            Path summary = FilesEx.resolveInside(config.output, "matrix.json");
            FilesEx.writeJson(summary, JobStore.map("schemaVersion", 1, "requestId", owner,
                    "binary_products", binaryProducts));
            Map<String,Object> result = JobStore.map("schemaVersion", 1, "status", "completed", "outputDirectory", config.output.toString(),
                    "requestId", owner, "computedBlocks", written, "reusedBlocks", reused, "scenarios", scenarios,
                    "summaryPath", summary.toString(), "binary_products", binaryProducts,
                    "artifacts", artifacts, "predictionCalls", kernelCalls, "continuousRereadBytes", 0,
                    "inputAuditBytes", auditBytes, "inputVerification", config.verification,
                    "sourceSealDirectory", sealsPath.toString(), "sourceSealsReused", reusedSeals,
                    "peakPlannedBytes", peakPlan(config), "processCpuMillis", ms(Math.max(0, cpuTime() - cpuStarted)),
                    "timings", JobStore.map("prepareMillis", ms(prepareNanos), "computeAndWriteMillis", ms(computeNanos),
                            "artifactVerificationMillis", ms(verifyNanos), "totalMillis", ms(System.nanoTime() - started)));
            if (config.speciesFirst) {
                result.put("outputLayout", "species-first");
                result.put("productDirectory", config.productDirectory.toString());
            }
            return result;
        }
    }

    private static SceneResult project(MatrixRequest request, MatrixRequest.Scenario scenario, Path work, TileJournal journal,
                                       Map<Path,SharedScenarioSource.Seal> seals, MatrixScheduler scheduler, MatrixProgress progress,
                                       CancellationMonitor cancel)
            throws IOException, InterruptedException {
        long started = System.nanoTime();
        SceneResult result = new SceneResult();
        result.reused = journal.committed();
        GeoTiffWriter.Layout first = scenario.layouts[0];
        MatrixOutput[][] products = new MatrixOutput[request.models.size()][scenario.layouts.length];
        for (int m = 0; m < products.length; m++) {
            cancel.check("Matrix projection");
            for (int p = 0; p < products[m].length; p++)
                products[m][p] = new MatrixOutput(request, scenario, request.models.get(m), p, result.reused, work);
        }
        LegacyProjectionSummary[] summaries = scenario.summaryProduct < 0 ? null : new LegacyProjectionSummary[products.length];
        if (summaries != null) {
            for (int i = 0; i < summaries.length; i++) summaries[i] = new LegacyProjectionSummary(request.models.get(i).members.size());
            LegacyProjectionSummary.load(work, result.reused, summaries);
        }
        BinaryProductCounts counts = scenario.products.stream().anyMatch(product -> product.kind == MatrixRequest.Kind.BINARY)
                ? new BinaryProductCounts(request, scenario, work, result.reused) : null;

        long firstCompute = System.nanoTime();
        result.verifyNanos = firstCompute - started;
        if (progress != null) progress.startCompute(scenario, result.reused);
        if (result.reused < first.blockCount) {
            boolean hasPrior = scenario.layers.containsKey(MatrixRequest.PRIOR);
            Map<String,MatrixKernel> parsed = new HashMap<String,MatrixKernel>();
            MatrixModel[] predictors = new MatrixModel[products.length];
            for (int i = 0; i < predictors.length; i++) {
                cancel.check("Matrix projection");
                predictors[i] = new MatrixModel(request.models.get(i), request, scenario, hasPrior, parsed);
            }
            List<MatrixOutput> allOutputs = new ArrayList<MatrixOutput>(products.length * scenario.layouts.length);
            for (MatrixOutput[] model : products) Collections.addAll(allOutputs, model);
            try (SharedScenarioSource source = new SharedScenarioSource(scenario.layers, seals, scenario.strips, request.profile, work, scheduler, cancel)) {
                List<Future<?>> pendingWrites = null;
                List<Future<Long>> pendingRead = null;
                try {
                    for (long block = result.reused; block < first.blockCount; block++) {
                        cancel.check("Matrix projection");
                        long row = first.blockRow(block), column = first.blockColumn(block);
                        int rows = first.blockRows(block), cols = first.blockColumns(block);
                        int slot = (int) (block % source.slots());
                        if (pendingRead != null) {
                            long waitStart = System.nanoTime();
                            scheduler.awaitPrefetch(pendingRead);
                            result.readNanos += System.nanoTime() - waitStart;
                            pendingRead = null;
                        } else {
                            long readStart = System.nanoTime();
                            source.readInto(slot, row, column, rows, cols, scheduler);
                            result.readNanos += System.nanoTime() - readStart;
                        }
                        if (source.slots() > 1 && block + 1 < first.blockCount) {
                            long nextBlock = block + 1;
                            int nextSlot = (int) (nextBlock % source.slots());
                            pendingRead = scheduler.prefetchAsync(source.readTasks(
                                    nextSlot, first.blockRow(nextBlock), first.blockColumn(nextBlock),
                                    first.blockRows(nextBlock), first.blockColumns(nextBlock)));
                        }
                        for (int from = 0; from < products.length; from += scenario.strips.batchSize) {
                            cancel.check("Matrix projection");
                            int count = Math.min(scenario.strips.batchSize, products.length - from);
                            int rowTasks = scheduler.rowTasks(count);
                            Map<List<String>,boolean[]> masks = new HashMap<List<String>,boolean[]>();
                            List<Callable<MatrixScheduler.WriteBlock>> batch = new ArrayList<Callable<MatrixScheduler.WriteBlock>>(count);
                            for (int m = from; m < from + count; m++) {
                                MatrixModel predictor = predictors[m];
                                MatrixOutput[] outputs = products[m];
                                LegacyProjectionSummary summary = summaries == null ? null : summaries[m];
                                long[] suitable = counts == null ? null : counts.model(m);
                                MatrixModel.Binding binding = predictor.bind(source, slot, masks, rows * cols, scheduler);
                                final long blockId = block;
                                batch.add(() -> {
                                    byte[][] raw = predictor.evaluate(binding, scenario.layouts, blockId, rowTasks, summary, suitable, cancel);
                                    final byte[][] compressed = new byte[outputs.length][];
                                    if (rowTasks > 1 && outputs.length > 1) {
                                        List<RecursiveAction> encodeTasks = new ArrayList<RecursiveAction>(outputs.length);
                                        for (int p = 0; p < outputs.length; p++) {
                                            final int productIndex = p;
                                            encodeTasks.add(new RecursiveAction() {
                                                @Override protected void compute() {
                                                    cancel.check("Matrix projection");
                                                    compressed[productIndex] = scheduler.compress(outputs[productIndex].layout, raw[productIndex]);
                                                    raw[productIndex] = null;
                                                }
                                            });
                                        }
                                        ForkJoinTask.invokeAll(encodeTasks);
                                    } else {
                                        for (int p = 0; p < outputs.length; p++) {
                                            cancel.check("Matrix projection");
                                            compressed[p] = scheduler.compress(outputs[p].layout, raw[p]);
                                            raw[p] = null;
                                        }
                                    }
                                    return () -> {
                                        for (int p = 0; p < outputs.length; p++)
                                            outputs[p].append(blockId, compressed[p]);
                                    };
                                });
                                result.predictionCalls += predictor.model.members.size();
                            }
                            pendingWrites = scheduler.processAsync(batch, pendingWrites);
                        }
                        result.computed++;
                        long through = block + 1;
                        if (through % COMMIT_EVERY == 0 || through == first.blockCount) {
                            scheduler.awaitWrites(pendingWrites);
                            pendingWrites = null;
                            long commitStart = System.nanoTime();
                            scheduler.forceAll(allOutputs);
                            long previous = journal.committed();
                            if (summaries != null) LegacyProjectionSummary.save(work, through, summaries);
                            if (counts != null) counts.save(work, through);
                            journal.commit(through);
                            if (summaries != null && previous > 0) Files.deleteIfExists(LegacyProjectionSummary.checkpoint(work, previous));
                            if (counts != null) counts.discard(work, previous);
                            FilesEx.writeJson(request.output.resolve("matrix-progress.json"), JobStore.map("scenarioId", scenario.id,
                                    "committedBlocks", through, "totalBlocks", first.blockCount));
                            result.commitNanos += System.nanoTime() - commitStart;
                        }
                        if (progress != null) progress.commit(scenario, through);
                    }
                    scheduler.awaitWrites(pendingWrites);
                    pendingWrites = null;
                } finally {
                    scheduler.drainPrefetchQuietly(pendingRead);
                    scheduler.drainWritesQuietly(pendingWrites);
                }
                result.decoded = source.decodedBlocks();
                result.compressedBytes = source.compressedBytesRead();
            }
        }
        result.computeNanos = System.nanoTime() - firstCompute;
        for (SharedScenarioSource.Layer layer : scenario.distinct.values()) seals.get(layer.path).unchanged();
        cancel.check("Matrix publication");
        long finalizeStart = System.nanoTime();
        for (int m = 0; m < products.length; m++) {
            MatrixRequest.Model model = request.models.get(m);
            for (int p = 0; p < products[m].length; p++) {
                cancel.check("Matrix publication");
                Map<String,Object> artifact = products[m][p].publish();
                result.artifacts.add(artifact);
                MatrixRequest.Product product = scenario.products.get(p);
                if (product.kind == MatrixRequest.Kind.BINARY) {
                    int globalIdx = scenario.productIndices[p];
                    result.binaryProducts.add(JobStore.map("scenario", scenario.id, "species", model.id,
                            "productId", product.id, "path", artifact.get("path"), "threshold_rule", product.thresholdRule,
                            "threshold_value", model.thresholds[globalIdx], "threshold_scale", request.outputScale,
                            "suitable_cells", counts.model(m)[p]));
                }
            }
        }
        if (summaries != null) {
            int globalSummary = scenario.productIndices[scenario.summaryProduct];
            for (int m = 0; m < summaries.length; m++) {
                MatrixRequest.Model model = request.models.get(m);
                result.summaries.add(summaries[m].report(model.id, scenario.id, model.thresholds[globalSummary], scenario.grid));
            }
        }
        if (summaries != null || counts != null) {
            Path report = FilesEx.resolveInside(request.output, scenario.folder + "/summaries/matrix.json");
            FilesEx.writeJson(report, JobStore.map("schemaVersion", 1, "species", result.summaries,
                    "binary_products", result.binaryProducts));
        }
        result.verifyNanos += System.nanoTime() - finalizeStart;
        return result;
    }

    private static final class SceneResult {
        final List<Object> artifacts = new ArrayList<Object>();
        final List<Object> summaries = new ArrayList<Object>();
        final List<Object> binaryProducts = new ArrayList<Object>();
        long computed, reused, decoded, compressedBytes, predictionCalls, computeNanos, verifyNanos, readNanos, commitNanos;
    }

    private static List<Object> packageIds(MatrixRequest config) {
        List<Object> packages = new ArrayList<Object>();
        for (MatrixRequest.Model model : config.models) packages.add(JobStore.map("id", model.id, "packageId", model.archive.packageId()));
        return packages;
    }

    private static long peakPlan(MatrixRequest request) {
        long bytes = 0;
        for (MatrixRequest.Scenario scenario : request.scenarios) bytes = Math.max(bytes, scenario.strips.estimatedPeakBytes);
        return bytes;
    }

    static FileLock acquire(FileChannel channel) throws IOException {
        FileLock lock;
        try { lock = channel.tryLock(); }
        catch (OverlappingFileLockException busy) { lock = null; }
        if (lock == null) throw new IOException("Matrix output is in use");
        return lock;
    }

    private static void claim(Path output, Path work, String owner) throws IOException {
        Path state = work.resolve("state.json");
        if (Files.isRegularFile(state)) {
            Map<String,Object> claimed = Json.read(state);
            if (!ENGINE_VERSION.equals(claimed.get("engineVersion")))
                throw new IOException("Incompatible matrix checkpoint. Use the original engine to resume it or choose a new output directory: " + output);
            if (!owner.equals(claimed.get("requestId"))) throw new IOException("Different request already owns matrix output: " + output);
            return;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(output)) {
            for (Path file : files) {
                if (file.equals(work) && unfinishedClaim(work)) continue;
                if (!JOB_FILES.contains(file.getFileName().toString()) || Files.isSymbolicLink(file))
                    throw new IOException("Matrix output must be empty or already owned by this matrix: " + file);
            }
        }
        FilesEx.writeJson(state, JobStore.map("requestId", owner, "engineVersion", ENGINE_VERSION));
    }

    private static boolean unfinishedClaim(Path work) throws IOException {
        if (!Files.isDirectory(work, LinkOption.NOFOLLOW_LINKS)) return false;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(work)) {
            for (Path file : files) if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ||
                    !file.getFileName().toString().matches("[.]json-[0-9]+[.]tmp")) return false;
        }
        return true;
    }

    private static long cpuTime() {
        java.lang.management.OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
        return bean instanceof com.sun.management.OperatingSystemMXBean ? ((com.sun.management.OperatingSystemMXBean) bean).getProcessCpuTime() : 0;
    }

    private static long ms(long nanos) { return nanos / 1000000; }

    static String fingerprint(Object value) {
        return FilesEx.sha256((ENGINE_VERSION + "\n" + Json.stringify(value)).getBytes(StandardCharsets.UTF_8));
    }
}
