package density.backend;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;

/** Shared raster masks, GeoTIFF payloads, and unchanged projections on resume. */
public final class MatrixProjectionTest {
    private static Path path;
    private static final float NODATA = -9999f;

    public static void main(String[] args) throws Exception {
        path = Files.createTempDirectory(Paths.get("build").toAbsolutePath(), "matrix-fixture-");
        GridGeometry north = new GridGeometry(7, 25, 70, .1, 0, 48, 0, -.1, 4326, false, false);
        GridGeometry south = new GridGeometry(9, 18, 2, .01, 0, -15, 0, -.02, 4326, false, false);
        Path modelA = model("a", "bio01, 0.25, 0, 1\nunused, 0, 0, 1\n");
        Path modelB = model("b", "bio01, 0.25, 0, 1\nother, 0, 0, 1\n");
        Map<String,Object> current = scenario("current", north);
        Map<String,Object> future = scenario("future", south);
        Map<String,Object> another = scenario("future-2", new GridGeometry(10, 14, 3, .05, 0, -12, 0, -.05, 4326, false, false));
        List<Object> products = Arrays.asList(
                map("id", "mean", "kind", "continuous", "codec", "lzw", "forceBigTiff", true, "predictor", 3),
                map("id", "binary", "kind", "binary", "codec", "deflate", "threshold", map("value", 0.55, "scale", "raw")));
        Map<String,Object> request = map("schemaVersion", 1, "outputDirectory", path.resolve("matrix").toString(),
                "parallelism", 8, "memoryBudgetMiB", 256, "outputScale", "raw",
                "models", Arrays.asList(map("id", "a", "package", modelA.toString()), map("id", "b", "package", modelB.toString())),
                "products", products, "scenarios", Arrays.asList(current, future, another));
        Map<String,Object> plan = MatrixProjection.plan(request);
        require(!Files.exists(path.resolve("matrix")), "planning must have no write side effects");
        require(number(plan, "productCount") == 12, "matrix product count");
        Map<String,Object> result = JobService.run("matrix-project", request);
        require(number(result, "predictionCalls") == 6, "one evaluation per selected model/window");
        require(number(result, "continuousRereadBytes") == 0, "continuous product generated in the same pass");
        for (Object entry : (List<?>) result.get("scenarios")) {
            Map<String,Object> scene = Json.object(entry);
            require(number(scene, "decodedNativeBlocks") == number(scene, "uniqueNativeBlocks"), "each input block is decoded once");
        }
        for (Object entry : (List<?>) result.get("artifacts")) verify(Json.object(entry));

        Map<String,Object> resumed = JobService.resume(path.resolve("matrix"));
        require(number(resumed, "computedBlocks") == 0 && number(resumed, "reusedBlocks") == 3, "completed scenarios are reused");
        require(number(resumed, "predictionCalls") == 0, "resume skips all completed predictions");
        Map<String,Object> inventory = JobService.artifacts(path.resolve("matrix"));
        require(((List<?>) inventory.get("artifacts")).size() == 12, "published GeoTIFFs independently checked");

        for (int product = 0; product < products.size(); product++) {
            Map<String,Object> selected = JobStore.copy(request);
            selected.put("outputDirectory", path.resolve("single-product-" + product).toString());
            selected.put("sourceSealDirectory", result.get("sourceSealDirectory"));
            selected.put("products", Collections.singletonList(products.get(product)));
            Map<String,Object> subset = MatrixProjection.run(selected);
            require(number(subset, "predictionCalls") == number(result, "predictionCalls"),
                    "adding a second product does not repeat predictions");
            require(number(subset, "sourceSealsReused") == 9 && number(subset, "inputAuditBytes") == 0,
                    "sealed inputs skip cold preparation");
            for (Object row : (List<?>) subset.get("scenarios")) {
                Map<String,Object> scene = Json.object(row);
                require(number(scene, "decodedNativeBlocks") == number(scene, "uniqueNativeBlocks"), "single products decode inputs once");
            }
        }

        Path source = Paths.get((String) Json.object(current.get("layers")).get("bio01"));
        FileTime time = Files.getLastModifiedTime(source);
        long at;
        try (GeoTiffWindowSource tif = new GeoTiffWindowSource(source)) { at = tif.compressedOffset(0); }
        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(source.toFile(), "rw")) {
            file.seek(at);
            int value = file.read();
            file.seek(at);
            file.write(value ^ 1);
        }
        Files.setLastModifiedTime(source, time);
        try {
            JobService.resume(path.resolve("matrix"));
            throw new AssertionError("Same-size source edits must be detected by resume");
        } catch (JobService.ExecutionFailure expected) {
            require(expected.getMessage().contains("SHA-256 mismatch") || expected.getMessage().contains("Sealed matrix input changed"), expected.getMessage());
        }
        System.out.println("MatrixProjectionTest: current and two future scenarios, product selection, exact pixels, source seals and durable reuse");
    }

    private static Map<String,Object> scenario(String id, GridGeometry grid) throws Exception {
        return map("id", id, "layers", map("bio01", raster(id + "-values", grid, -1).toString(),
                "unused", raster(id + "-unused", grid, 0).toString(), "other", raster(id + "-other", grid, 1).toString()));
    }

    private static Path raster(String name, GridGeometry grid, int missingColumn) throws Exception {
        Path tif = path.resolve(name + ".tif");
        GeoTiffWriter.Layout layout = new GeoTiffWriter.Layout(grid, GeoTiffWriter.SampleType.FLOAT32,
                GeoTiffWriter.Compression.DEFLATE, 1, (int) grid.width, 1, "-9999", false);
        GeoTiffWriter writer = new GeoTiffWriter(tif, path.resolve(name + ".idx"), layout, 0);
        for (long r = 0; r < grid.height; r++) {
            ByteBuffer samples = ByteBuffer.allocate((int) grid.width * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
            for (int c = 0; c < grid.width; c++) samples.putFloat(c == missingColumn ? NODATA : c / (float) grid.width);
            writer.append(r, layout.compress(samples.array()));
        }
        writer.finish();
        return tif;
    }

    private static Path model(String name, String definitions) throws Exception {
        Path weights = path.resolve(name + ".lambdas");
        Files.write(weights, (definitions + "linearPredictorNormalizer, 0\ndensityNormalizer, 2\nnumBackgroundPoints, 50\nentropy, 0\n").getBytes(StandardCharsets.UTF_8));
        Path model = path.resolve("model-" + name);
        ModelBundle.importModel(weights, model, map("outputformat", "raw"), map());
        return model;
    }

    private static void verify(Map<String,Object> artifact) throws Exception {
        boolean binary = "binary".equals(artifact.get("productId"));
        int missingColumn = "a".equals(artifact.get("modelId")) ? 0 : 1;
        try (GeoTiffWindowSource reader = new GeoTiffWindowSource(Paths.get((String) artifact.get("path")))) {
            int columns = (int) reader.geometry().width, rows = (int) reader.geometry().height;
            float[] values = new float[columns * rows];
            boolean[] valid = new boolean[values.length];
            reader.read(0, 0, rows, columns, values, valid);
            for (int i = 0; i < values.length; i++) {
                int c = i % columns;
                require(valid[i] == (c != missingColumn), "A zero-weight layer still masks its own model");
                if (valid[i]) {
                    float value = (float) (Math.exp(0.25 * (c / (float) columns)) / 2);
                    float wanted = binary ? (value >= .55 ? 1 : 0) : value;
                    require(Float.floatToRawIntBits(wanted) == Float.floatToRawIntBits(values[i]), "Prediction differs at column " + c);
                }
            }
            require(reader.geometry().epsg == 4326, "GeoTIFF CRS");
        }
    }

    private static long number(Map<String,Object> manifest, String name) { return ((Number) manifest.get(name)).longValue(); }
    private static Map<String,Object> map(Object... values) { return JobStore.map(values); }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
