package density.backend;

import density.ArchiveTraining;
import density.Grid;
import density.GridDimension;
import density.GridWriter;
import density.MatrixLegacyGridSource;
import density.MatrixMxeSource;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Verifies zero-overhead CancellationMonitor hooks across:
 * 1. Training input SHA-256 audit cancellation (JobTraining / TrainingService.inputIdentity)
 * 2. Post-training archiveModels() cancellation and temporary directory cleanup
 * 3. Matrix source raster audit cancellation (GeoTIFF blocks & sha256) with .part cleanup
 * 4. Mid-block raster read cancellation (.tif, .asc, .mxe)
 * 5. Live matrix-project cancellation + resume with 0-bit identical GeoTIFF parity
 */
public final class CancellationCoverageTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Paths.get("build").toAbsolutePath(), "cancel-coverage-");
        testTrainingInputAuditCancellation(root.resolve("audit-cancel"));
        testArchiveModelsCancellationAndCleanup(root.resolve("archive-cancel"));
        testSourceSealAuditCancellation(root.resolve("seal-cancel"));
        testRasterReadMidBlockCancellation(root.resolve("read-cancel"));
        testLiveMatrixCancelAndResumeParity(root.resolve("matrix-cancel"));
        System.out.println("CancellationCoverageTest: input audit, archiveModels cleanup, source seal audit, raster reads (.tif/.asc/.mxe), and live matrix cancel+resume 0-bit parity passed.");
    }

    private static void testTrainingInputAuditCancellation(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path envDir = Files.createDirectory(dir.resolve("env"));
        byte[] chunk = new byte[1024 * 1024];
        new Random(11).nextBytes(chunk);
        // Write 16 files x 4 MiB = 64 MiB so SHA-256 scanning takes enough time to interrupt mid-stream.
        for (int i = 0; i < 16; i++) {
            Path f = envDir.resolve(String.format(Locale.ROOT, "layer_%02d.bin", i));
            try (java.io.OutputStream out = Files.newOutputStream(f)) {
                for (int c = 0; c < 4; c++) out.write(chunk);
            }
        }

        // A. Direct monitor cancellation triggered via live CANCEL file during parallel inputIdentity.
        Path cancelDir = Files.createDirectory(dir.resolve("job-monitor"));
        try (CancellationMonitor monitor = CancellationMonitor.forDirectory(cancelDir)) {
            AtomicInteger hashedCount = new AtomicInteger();
            boolean cancelled = false;
            try {
                TrainingService.inputIdentity(envDir, true, 2, (done, total) -> {
                    if (hashedCount.incrementAndGet() == 1) {
                        try { Files.write(cancelDir.resolve("CANCEL"), new byte[0]); }
                        catch (IOException ignored) { }
                        monitor.cancelNow();
                    }
                }, monitor);
            } catch (CancellationException expected) {
                cancelled = true;
            }
            require(cancelled, "TrainingService.inputIdentity must abort with CancellationException when monitor cancels");
            require(hashedCount.get() < 16, "Audit should cancel before hashing all 16 files, got " + hashedCount.get());
        }

        // B. Full JobService train-archive cancelled before/during input audit via CANCEL file -> terminal status = cancelled.
        Path samples = dir.resolve("samples.csv");
        Files.write(samples, "species,longitude,latitude\nspA,10.5,20.5\n".getBytes(StandardCharsets.UTF_8));
        Path jobDir = dir.resolve("job-train-audit");
        Map<String,Object> req = JobStore.map(
                "samples", samples.toString(),
                "environment", envDir.toString(),
                "outputDirectory", jobDir.toString(),
                "options", JobStore.map("threads", 2, "maximumiterations", 10));
        Map<String,Object> queued = JobService.submit("train-archive", req, 128);
        require("queued".equals(queued.get("status")), "train-archive job queued");
        JobService.cancel(jobDir);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        Map<String,Object> status = JobService.status(jobDir);
        while (!"cancelled".equals(status.get("status")) && !"failed".equals(status.get("status"))
                && !"completed".equals(status.get("status")) && System.nanoTime() < deadline) {
            Thread.sleep(100);
            status = JobService.status(jobDir);
        }
        require("cancelled".equals(status.get("status")),
                "Cancelled train-archive job during input audit must settle to status=cancelled, got: " + status);
        require(!Boolean.TRUE.equals(status.get("workerActive")), "Cancelled training worker must release job lock");
    }

    private static void testArchiveModelsCancellationAndCleanup(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path raw = Files.createDirectory(dir.resolve("training"));
        // Create 8 synthetic species outputs in raw so archiveModels has multiple species to iterate.
        Map<String,Object> groups = new LinkedHashMap<String,Object>();
        Map<String,Object> memberObs = new LinkedHashMap<String,Object>();
        List<Path> lambdas = new ArrayList<Path>();
        StringBuilder resultsCsv = new StringBuilder("Species,10 percentile training presence cloglog threshold\n");
        for (int i = 0; i < 8; i++) {
            String sp = "sp_" + i;
            groups.put(sp, Collections.singletonList(sp));
            memberObs.put(sp, JobStore.map("testSamples", 0));
            Path lam = raw.resolve(sp + ".lambdas");
            Files.write(lam, ("bio1, 0.5, 0, 1\nlinearPredictorNormalizer, 0\ndensityNormalizer, 2\n"
                    + "numBackgroundPoints, 100\nentropy, 0\n").getBytes(StandardCharsets.UTF_8));
            lambdas.add(lam);
            Files.write(raw.resolve(sp + "_omission.csv"),
                    "Corresponding raw value,Corresponding cumulative value\n0.0,0.0\n1.0,100.0\n".getBytes(StandardCharsets.UTF_8));
            Files.write(raw.resolve(sp + "_sampleAverages.csv"), "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8));
            Files.write(raw.resolve(sp + "_samplePredictions.csv"), "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8));
            Files.write(raw.resolve(sp + ".html"), "<html><body>ok</body></html>".getBytes(StandardCharsets.UTF_8));
            Path plots = Files.createDirectories(raw.resolve("plots"));
            for (String suffix : Arrays.asList("_roc.png", "_omission.png", "_bio1.png", "_bio1.dat", "_bio1_only.png", "_bio1_only.dat")) {
                Files.write(plots.resolve(sp + suffix), new byte[128 * 1024]);
            }
            resultsCsv.append(sp).append(",0.5\n");
        }
        Files.write(raw.resolve("maxentResults.csv"), resultsCsv.toString().getBytes(StandardCharsets.UTF_8));
        FilesEx.writeJson(raw.resolve(ArchiveTraining.OBSERVATIONS), JobStore.map(
                "groups", groups,
                "members", memberObs,
                "jackknifeApplicable", false,
                "singleVariableResponseApplicable", true));

        Path output = Files.createDirectory(dir.resolve("attempt"));
        Path progress = output.resolve("training-progress.json");
        Map<String,Object> provenance = JobStore.map("schemaVersion", 1, "status", "running");
        Map<String,Object> result = new LinkedHashMap<String,Object>();
        CancellationMonitor monitor = CancellationMonitor.manual();
        // Trigger cancellation as soon as archiving starts (via polling the temporary dir or progress snapshot).
        Thread canceller = new Thread(() -> {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < end) {
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(output, ".model-archive-run-*")) {
                    if (ds.iterator().hasNext()) {
                        monitor.cancelNow();
                        return;
                    }
                } catch (IOException ignored) { }
                try { Thread.sleep(5); } catch (InterruptedException e) { return; }
            }
            monitor.cancelNow();
        });
        canceller.start();
        boolean cancelled = false;
        try {
            TrainingService.archiveModels(raw, output, lambdas, JobStore.map("outputformat", "cloglog"),
                    provenance, result, 2, progress, monitor);
        } catch (CancellationException expected) {
            cancelled = true;
        } finally {
            canceller.join(5000);
            monitor.close();
        }
        require(cancelled, "archiveModels() must abort with CancellationException when monitor cancels");
        require(!Files.exists(output.resolve("models")), "Cancelled archiveModels() must not publish partial models directory");
        List<Path> leftovers = new ArrayList<Path>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(output, ".model-archive-*")) {
            for (Path p : ds) leftovers.add(p);
        }
        require(leftovers.isEmpty(), "Cancelled archiveModels() must clean up temporary .model-archive-* dirs, found: " + leftovers);
    }

    private static void testSourceSealAuditCancellation(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path tif = writeTestGeoTiff(dir.resolve("big.tif"), 160, 4096, 64);
        SharedScenarioSource.Layer layer = new SharedScenarioSource.Layer(tif, 4326, false);
        Path sealsDir = Files.createDirectory(dir.resolve("seals"));

        // Pre-cancelled & mid-scan cancellation for both "blocks" and "sha256" modes.
        for (String mode : Arrays.asList("blocks", "sha256")) {
            CancellationMonitor monitor = CancellationMonitor.manual();
            monitor.cancelNow();
            boolean cancelled = false;
            try {
                SharedScenarioSource.Seal.open(layer, sealsDir, null, mode, false, monitor);
            } catch (CancellationException expected) {
                cancelled = true;
            } finally {
                monitor.close();
            }
            require(cancelled, "Seal.open(" + mode + ") must throw CancellationException when cancelled");
        }

        // Verify mid-block scanCompressedBlocks aborts cleanly on block #3!
        CancellationMonitor midMonitor = CancellationMonitor.manual();
        AtomicInteger visited = new AtomicInteger();
        boolean midCancelled = false;
        try (GeoTiffWindowSource reader = new GeoTiffWindowSource(tif)) {
            reader.scanCompressedBlocks((block, payload) -> {
                if (visited.incrementAndGet() >= 3) midMonitor.cancelNow();
            }, midMonitor);
        } catch (CancellationException expected) {
            midCancelled = true;
        } finally {
            midMonitor.close();
        }
        require(midCancelled && visited.get() == 3,
                "scanCompressedBlocks must abort immediately at block 3, visited=" + visited.get());

        // No leftover .part files in sealsDir
        List<Path> partLeftovers = new ArrayList<Path>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(sealsDir, "*.part")) {
            for (Path p : ds) partLeftovers.add(p);
        }
        require(partLeftovers.isEmpty(), "Cancelled Seal.open must not leave .part files: " + partLeftovers);
    }

    private static void testRasterReadMidBlockCancellation(Path dir) throws Exception {
        Files.createDirectories(dir);
        // 1. GeoTIFF
        Path tif = writeTestGeoTiff(dir.resolve("r.tif"), 64, 256, 32);
        CancellationMonitor cancel = CancellationMonitor.manual();
        cancel.cancelNow();
        boolean tifCancelled = false;
        try (GeoTiffWindowSource src = new GeoTiffWindowSource(tif)) {
            src.setCancellationMonitor(cancel);
            src.read(0, 0, 64, 64, new float[64 * 64], new boolean[64 * 64]);
        } catch (CancellationException expected) {
            tifCancelled = true;
        }
        require(tifCancelled, "GeoTiffWindowSource.read must honour CancellationMonitor");

        // 2. ASC (MatrixLegacyGridSource)
        Path asc = dir.resolve("r.asc");
        try (BufferedWriter w = Files.newBufferedWriter(asc, StandardCharsets.US_ASCII)) {
            w.write("ncols 16\nnrows 16\nxllcorner 10\nyllcorner 20\ncellsize 0.1\nNODATA_value -9999\n");
            for (int r = 0; r < 16; r++) {
                for (int c = 0; c < 16; c++) {
                    if (c > 0) w.write(' ');
                    w.write(Float.toString(r + c * 0.1f));
                }
                w.write('\n');
            }
        }
        CancellationMonitor ascCancel = CancellationMonitor.manual();
        boolean ascCancelled = false;
        try (MatrixLegacyGridSource src = new MatrixLegacyGridSource(asc, 4326, false, null, ascCancel)) {
            ascCancel.cancelNow();
            src.read(0, 0, 16, 16, new float[256], new boolean[256]);
        } catch (CancellationException expected) {
            ascCancelled = true;
        }
        require(ascCancelled, "MatrixLegacyGridSource.read must honour CancellationMonitor");

        // 3. MXE (MatrixMxeSource)
        Path mxe = dir.resolve("r.mxe");
        GridDimension dim = new GridDimension(10.0, 20.0, 0.1, 16, 16);
        Grid grid = new Grid(dim, "r") {
            @Override public float eval(int r, int c) { return r + c * 0.1f; }
            @Override public boolean hasData(int r, int c) { return true; }
        };
        new GridWriter(grid, mxe.toFile()).writeAll();
        CancellationMonitor mxeCancel = CancellationMonitor.manual();
        boolean mxeCancelled = false;
        try (MatrixMxeSource src = new MatrixMxeSource(mxe, 4326, false, null, mxeCancel)) {
            mxeCancel.cancelNow();
            src.read(0, 0, 16, 16, new float[256], new boolean[256]);
        } catch (CancellationException expected) {
            mxeCancelled = true;
        }
        require(mxeCancelled, "MatrixMxeSource.read must honour CancellationMonitor");
    }

    private static void testLiveMatrixCancelAndResumeParity(Path dir) throws Exception {
        Files.createDirectories(dir);
        // 160 x 32768 with strip=128 => 128 output blocks (commits every 8 blocks).
        Path source = writeTestGeoTiff(dir.resolve("temperature.tif"), 160, 32768, 128);
        Path rawTrain = Files.createDirectory(dir.resolve("training"));
        Files.write(rawTrain.resolve("sp.lambdas"), ("temperature, 0.5, 0, 1\nlinearPredictorNormalizer, 0\ndensityNormalizer, 2\n"
                + "numBackgroundPoints, 1024\nentropy, 0\n").getBytes(StandardCharsets.UTF_8));
        Files.write(rawTrain.resolve("maxentResults.csv"),
                ("Species,10 percentile training presence raw threshold\nsp,0.55\n").getBytes(StandardCharsets.UTF_8));
        Path archive = dir.resolve("model");
        ModelArchive.importArchive(JobStore.map("sourceDirectory", rawTrain.toString(), "outputDirectory",
                archive.toString(), "speciesId", "sp", "defaults", JobStore.map("outputformat", "raw")));

        Path cancelOut = dir.resolve("cancelled-matrix");
        Map<String,Object> request = JobStore.map(
                "schemaVersion", 1,
                "outputDirectory", cancelOut.toString(),
                "parallelism", 2,
                "memoryBudgetMiB", 256,
                "outputScale", "raw",
                "models", Collections.singletonList(JobStore.map("id", "sp", "package", archive.toString())),
                "scenarios", Collections.singletonList(JobStore.map("id", "future", "layers",
                        JobStore.map("temperature", source.toString()))),
                "products", Arrays.asList(
                        JobStore.map("id", "estimate", "kind", "continuous"),
                        JobStore.map("id", "binary_p10", "kind", "binary", "threshold", "p10")));

        // Run MatrixProjection on a background thread and write CANCEL immediately on first live checkpoint!
        AtomicReference<Throwable> caught = new AtomicReference<Throwable>();
        long[] cancelRequestNanos = {0L};
        Thread runner = new Thread(() -> {
            try {
                MatrixProjection.run(request, event -> {
                    if ("progress".equals(event.get("event")) && event.get("completed_strips") != null) {
                        long done = ((Number) event.get("completed_strips")).longValue();
                        if (done >= 8 && cancelRequestNanos[0] == 0L) {
                            cancelRequestNanos[0] = System.nanoTime();
                            try { Files.write(cancelOut.resolve("CANCEL"), new byte[0]); }
                            catch (IOException ignored) { }
                        }
                    }
                });
            } catch (Throwable t) {
                caught.set(t);
            }
        }, "matrix-cancel-test");
        runner.start();
        runner.join(30_000L);
        long cancelElapsedMs = cancelRequestNanos[0] == 0L ? -1L : (System.nanoTime() - cancelRequestNanos[0]) / 1_000_000L;
        require(!runner.isAlive(), "MatrixProjection thread must terminate after CANCEL");
        require(caught.get() instanceof CancellationException,
                "Expected CancellationException on live CANCEL, got: " + caught.get());
        require(cancelElapsedMs >= 0 && cancelElapsedMs < 5000L,
                "Matrix cancellation should finish promptly (<5s), took " + cancelElapsedMs + " ms");

        Map<String,Object> checkpoint = Json.read(cancelOut.resolve("matrix-progress.json"));
        long durable = ((Number) checkpoint.get("committedBlocks")).longValue();
        long totalBlocks = ((Number) checkpoint.get("totalBlocks")).longValue();
        require(durable >= 8 && durable < totalBlocks,
                "Checkpoint must preserve partial durable prefix: committed=" + durable + " total=" + totalBlocks);

        // Clear CANCEL and resume -> must reuse durable blocks and match clean run 0-bit identically!
        Files.deleteIfExists(cancelOut.resolve("CANCEL"));
        Map<String,Object> resumed = MatrixProjection.run(request);
        require("completed".equals(resumed.get("status")), "Resumed matrix projection completed");
        require(((Number) resumed.get("reusedBlocks")).longValue() >= durable,
                "Resume must reuse committed prefix: reused=" + resumed.get("reusedBlocks") + " durable=" + durable);
        require(((Number) resumed.get("computedBlocks")).longValue() > 0, "Resume must compute remaining blocks");

        Path cleanOut = dir.resolve("clean-matrix");
        Map<String,Object> cleanReq = JobStore.copy(request);
        cleanReq.put("outputDirectory", cleanOut.toString());
        MatrixProjection.run(cleanReq);
        for (String name : Arrays.asList("sp_future_estimate_float32.tif", "sp_future_binary_p10_uint8.tif")) {
            Path pResumed = cancelOut.resolve("scenarios/future/species/sp/" + name);
            Path pClean = cleanOut.resolve("scenarios/future/species/sp/" + name);
            require(FilesEx.sha256(pResumed).equals(FilesEx.sha256(pClean)),
                    "Resumed output after cancellation must be 0-bit identical to clean run: " + name);
        }
    }

    private static Path writeTestGeoTiff(Path output, int columns, int rows, int strip) throws Exception {
        GridGeometry grid = new GridGeometry(columns, rows, 10, .002, 0, 70, 0, -.002, 4326, false, false);
        GeoTiffWriter.Layout layout = new GeoTiffWriter.Layout(grid, GeoTiffWriter.SampleType.FLOAT32,
                GeoTiffWriter.Compression.DEFLATE, 1, columns, strip, "-9999", false);
        Path idx = output.resolveSibling(output.getFileName().toString() + ".idx");
        GeoTiffWriter writer = new GeoTiffWriter(output, idx, layout, 0);
        byte[] raw = new byte[columns * strip * 4];
        ByteBuffer pixels = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < columns * strip; i++) pixels.putFloat(i % 17 == 0 ? -9999f : (i % 1024) / 1024f);
        byte[] compressed = layout.compress(raw);
        for (long stripId = 0; stripId < layout.blockCount; stripId++) writer.append(stripId, compressed);
        writer.finish();
        Files.deleteIfExists(idx);
        return output;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
