package density.backend;

import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** A hard-killed process resumes its durable prefix and publishes the same GeoTIFF bytes. */
public final class MatrixResumeTest {
    public static void main(String[] args) throws Exception {
        if (args.length == 1 || args.length == 2) {
            if (args.length == 2) {
                Path gate = Paths.get(args[1]);
                long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (!Files.isRegularFile(gate) && System.nanoTime() < waitUntil) Thread.sleep(5);
            }
            MatrixProjection.run(Json.read(Paths.get(args[0])));
            return;
        }
        Path root = Files.createTempDirectory(Paths.get("build").toAbsolutePath(), "matrix-resume-");
        Path source = source(root);
        Path training = Files.createDirectory(root.resolve("training"));
        Path lambdas = training.resolve("species.lambdas");
        Files.write(lambdas, ("temperature, 0.5, 0, 1\nlinearPredictorNormalizer, 0\ndensityNormalizer, 2\n"
                + "numBackgroundPoints, 1024\nentropy, 0\n").getBytes(StandardCharsets.UTF_8));
        Files.write(training.resolve("maxentResults.csv"), ("Species,10 percentile training presence raw threshold,"
                + "Maximum training sensitivity plus specificity raw threshold\nspecies,0.7,0.57\n").getBytes(StandardCharsets.UTF_8));
        Path archive = root.resolve("model");
        ModelArchive.importArchive(JobStore.map("sourceDirectory", training.toString(), "outputDirectory",
                archive.toString(), "speciesId", "species", "defaults", JobStore.map("outputformat", "raw")));
        Path interrupted = root.resolve("interrupted");
        Map<String,Object> request = JobStore.map("schemaVersion", 1, "outputDirectory", interrupted.toString(),
                "parallelism", 2, "memoryBudgetMiB", 256, "outputScale", "raw",
                "models", Arrays.asList(JobStore.map("id", "species", "package", archive.toString())),
                "scenarios", Arrays.asList(JobStore.map("id", "future", "layers", JobStore.map("temperature", source.toString()))),
                "products", Arrays.asList(JobStore.map("id", "estimate", "kind", "continuous"),
                        JobStore.map("id", "binary_p10", "kind", "binary", "threshold", "p10"),
                        JobStore.map("id", "binary_maxss", "kind", "binary", "threshold", "maxss")));
        Path requestFile = root.resolve("request.json");
        Path gate = root.resolve("start.gate");
        FilesEx.writeJson(requestFile, request);
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        Process child = new ProcessBuilder(java, "-Xmx144m", "-cp", System.getProperty("java.class.path"),
                MatrixResumeTest.class.getName(), requestFile.toString(), gate.toString()).redirectErrorStream(true)
                .redirectOutput(root.resolve("interrupted.log").toFile()).start();
        Files.write(gate, new byte[0]);
        Path progress = interrupted.resolve("matrix-progress.json");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        try {
            while (child.isAlive() && !Files.isRegularFile(progress) && System.nanoTime() < deadline) Thread.sleep(5);
            if (!child.isAlive() || !Files.isRegularFile(progress)) throw new AssertionError("Worker did not publish a live checkpoint: " + root);
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
        Map<String,Object> checkpoint = Json.read(progress);
        long durable = number(checkpoint, "committedBlocks");
        require(durable > 0 && durable < number(checkpoint, "totalBlocks"), "checkpoint must be a partial prefix");
        Path species = interrupted.resolve("scenarios/future/species/species");
        String estimate = "species_future_estimate_float32.tif";
        Path partial = species.resolve(estimate + ".part");
        try (RandomAccessFile tail = new RandomAccessFile(partial.toFile(), "rw")) {
            tail.seek(tail.length());
            tail.writeLong(0xabcdef);
        }
        Map<String,Object> resumed = MatrixProjection.run(request);
        require(number(resumed, "reusedBlocks") >= durable, "durable prefix should be reused");
        require(number(resumed, "computedBlocks") > 0, "remaining windows should be computed");
        Path clean = root.resolve("clean");
        request.put("outputDirectory", clean.toString());
        Map<String,Object> completed = MatrixProjection.run(request);
        for (String product : Arrays.asList(estimate, "species_future_binary_p10_uint8.tif", "species_future_binary_maxss_uint8.tif")) {
            Path actual = species.resolve(product), expected = clean.resolve("scenarios/future/species/species").resolve(product);
            require(FilesEx.sha256(actual).equals(FilesEx.sha256(expected)), "resumed GeoTIFF differs: " + product);
        }
        Map<String,Long> expected = suitableCounts(clean, completed);
        require(expected.get("binary_p10") > 0 && expected.get("binary_p10") < expected.get("binary_maxss"), "distinct viable thresholds");
        require(suitableCounts(interrupted, resumed).equals(expected), "resume must preserve counts for both thresholds");
        Path published = species.resolve(estimate);
        Files.move(published, partial);
        request.put("outputDirectory", interrupted.toString());
        Map<String,Object> replay = MatrixProjection.run(request);
        require(number(replay, "computedBlocks") == 0 && Files.isRegularFile(published), "interrupted publish should finish without prediction");
        require(suitableCounts(interrupted, replay).equals(expected), "publication replay must preserve counts for both thresholds");
        System.out.println("MatrixResumeTest: forced exit after " + durable + " durable windows; verified tail truncation and interrupted publication");
    }

    private static Map<String,Long> suitableCounts(Path output, Map<String,Object> result) throws Exception {
        Object records = result.get("binary_products");
        require(Json.stringify(records).equals(Json.stringify(Json.read(output.resolve("matrix.json")).get("binary_products"))),
                "binary metadata in the report and returned result must agree");
        Map<String,Long> counts = new HashMap<String,Long>();
        for (Object row : (List<?>) records) {
            Map<String,Object> record = Json.object(row);
            counts.put((String) record.get("productId"), number(record, "suitable_cells"));
        }
        require(counts.size() == 2, "both binary products must record counts");
        return counts;
    }

    private static Path source(Path root) throws Exception {
        int columns = 160, rows = 32768, strip = 128;
        GridGeometry grid = new GridGeometry(columns, rows, 10, .002, 0, 70, 0, -.002, 4326, false, false);
        GeoTiffWriter.Layout layout = new GeoTiffWriter.Layout(grid, GeoTiffWriter.SampleType.FLOAT32,
                GeoTiffWriter.Compression.DEFLATE, 1, columns, strip, "-9999", false);
        Path output = root.resolve("source.tif");
        GeoTiffWriter writer = new GeoTiffWriter(output, root.resolve("source.idx"), layout, 0);
        byte[] raw = new byte[columns * strip * 4];
        ByteBuffer pixels = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < columns * strip; i++) pixels.putFloat(i % 17 == 0 ? -9999f : (i % 1024) / 1024f);
        byte[] compressed = layout.compress(raw);
        for (long stripId = 0; stripId < layout.blockCount; stripId++) writer.append(stripId, compressed);
        writer.finish();
        return output;
    }

    private static long number(Map<String,Object> map, String key) { return ((Number) map.get(key)).longValue(); }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
