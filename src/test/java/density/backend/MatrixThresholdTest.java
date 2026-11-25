package density.backend;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Named and absolute thresholds share predictions, preserve NoData and report exact counts. */
public final class MatrixThresholdTest {
    private static final int COLUMNS = 8;
    private static final int ROWS = 12;
    private static final float NODATA = -9999f;
    private static final String AVERAGE = "lynx (average)";
    private static final String[] RULES = {
            "10_percentile_training_presence", "maximum_training_sensitivity_plus_specificity",
            "minimum_training_presence", "equal_training_sensitivity_and_specificity"
    };
    private static final String[][] ALIASES = {
            {"p10", "10pct", RULES[0], "training_presence_p10"},
            {"maxss", "max_sens_spec", RULES[1]},
            {"mtp", "min_presence", RULES[2]},
            {"eqss", "equal_sens_spec", RULES[3]}
    };
    private static final String HEADER = "Species,10 percentile training presence raw threshold,"
            + "Maximum training sensitivity plus specificity raw threshold,Minimum training presence raw threshold,"
            + "Equal training sensitivity and specificity raw threshold\n";
    private static final String FOLDS = "lynx_0,0.55,0.65,0.51,0.70\nlynx_1,0.63,0.75,0.52,0.72\n";
    private static final String AVERAGE_ROW = AVERAGE + ",0.60,0.72,0.53,0.76\n";

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Paths.get("build").toAbsolutePath(), "matrix-threshold-");
        Path raster = raster(root);
        Path archive = archive(root, "complete", HEADER + FOLDS + AVERAGE_ROW);
        Path csv = archive.resolve("diagnostics/maxentResults.csv");
        archiveRules(csv);
        requestAliases(root, archive, raster);
        verifyProjectionOnlyImport(root, archive, raster);
        multiThreshold(root, archive, raster);
        Path withoutAverage = archive(root, "without-average", HEADER + FOLDS);
        rejected(request(root.resolve("invalid-mean"), withoutAverage, raster, binary("binary", "p10")), AVERAGE);
        System.out.println("MatrixThresholdTest: alias and row alignment, multi-threshold TIFFs and suitable-cell counts");
    }

    private static void verifyProjectionOnlyImport(Path root, Path archive, Path raster) throws Exception {
        Path training = root.resolve("training-complete");
        Path lightweight = training.resolve("projection-jobs/archive-lightweight");
        require(Files.isRegularFile(archive.resolve("diagnostics/lynx.html")), "standard import preserves the original report");
        ModelArchive.importArchive(map("speciesId", "lynx", "sourceDirectory", training.toString(),
                "outputDirectory", lightweight.toString(), "includeDiagnostics", false));
        require(!Files.exists(lightweight.resolve("diagnostics/lynx.html")), "projection import skips the original report");
        require(FilesEx.sha256(archive.resolve("diagnostics/maxentResults.csv"))
                .equals(FilesEx.sha256(lightweight.resolve("diagnostics/maxentResults.csv"))), "preserves the exact threshold source");
        require("verified".equals(ModelArchive.verify(lightweight).get("status")), "projection archive remains verifiable");
        require(Json.stringify(ModelArchive.open(archive).manifest().get("thresholds"))
                .equals(Json.stringify(ModelArchive.open(lightweight).manifest().get("thresholds"))), "preserves all thresholds");
        rejectOverlappingImport(training, training.resolve("full-archive"), true);
        rejectOverlappingImport(training, training, false);
        rejectOverlappingImport(training, root, false);
        Path reference = root.resolve("projection-full"), compact = root.resolve("projection-lightweight");
        for (int i = 0; i < 2; i++) {
            MatrixProjection.run(request(i == 0 ? reference : compact, i == 0 ? archive : lightweight,
                    raster, binary("p10", "p10"), map("id", "mean", "kind", "continuous")));
        }
        for (String filename : Arrays.asList("lynx_future_p10_uint8.tif", "lynx_future_mean_float32.tif")) {
            String relative = "scenarios/future/species/lynx/" + filename;
            require(FilesEx.sha256(reference.resolve(relative)).equals(FilesEx.sha256(compact.resolve(relative))),
                    "projection import preserves the output bytes for " + filename);
        }
    }

    private static void rejectOverlappingImport(Path training, Path output, boolean includeDiagnostics) throws Exception {
        try {
            ModelArchive.importArchive(map("speciesId", "lynx", "sourceDirectory", training.toString(),
                    "outputDirectory", output.toString(), "includeDiagnostics", includeDiagnostics));
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage().contains("must be separate"), "overlapping archive path is rejected");
            return;
        }
        throw new AssertionError("Overlapping archive path was accepted: " + output);
    }

    private static void archiveRules(Path csv) throws Exception {
        Map<String,String> members = new LinkedHashMap<String,String>();
        members.put("lynx_0", "rep-0");
        members.put("lynx_1", "rep-1");
        Map<String,Object> observed = map("lynx_0", map("rules", Arrays.asList(
                map("label", "10 percentile training presence", "raw", "0.99", "cloglog", "0.99"),
                map("label", "Minimum training presence", "raw", "0.49"))));
        List<Object> entries = ThresholdArchive.capture(csv, FilesEx.sha256(csv), "lynx", members, observed);
        require(.55 == ThresholdArchive.find(entries, "p10", "member", "raw", "rep-0", null), "CSV fold value must precede Runner value");
        require(ThresholdArchive.find(entries, "p10", "member", "cloglog", "rep-0", null) == null, "missing CSV scale");

        Map<String,Object> legacyAverage = null;
        Map<String,Object> firstFold = null;
        for (Object entry : entries) {
            Map<String,Object> threshold = Json.object(entry);
            if (!RULES[0].equals(threshold.get("rule")) || !"raw".equals(threshold.get("scale"))) continue;
            threshold.put("rule", "training_presence_p10");
            Map<String,Object> provenance = Json.object(threshold.get("csv"));
            provenance.remove("species");
            if ("species-average".equals(threshold.get("scope"))) legacyAverage = threshold;
            if ("rep-0".equals(threshold.get("memberId"))) firstFold = provenance;
        }
        require(.60 == ThresholdArchive.find(entries, "10pct", "species-average", "raw", null, AVERAGE),
                "older archives with a genuine average should still work");
        legacyAverage.put("csv", firstFold);
        require(ThresholdArchive.find(entries, "p10", "species-average", "raw", null, AVERAGE) == null,
                "a copy of a fold must not masquerade as an average in older archives");
    }

    private static void requestAliases(Path root, Path archive, Path raster) throws Exception {
        List<Object> products = new ArrayList<Object>();
        for (String[] aliases : ALIASES) {
            for (String alias : aliases) products.add(binary("rule-" + products.size(), alias));
        }
        Map<String,Object> options = map("rule", "training_presence_p10", "scope", "species-average", "scale", "raw");
        products.add(binary("legacy", options));
        MatrixRequest config = new MatrixRequest(request(root.resolve("aliases"), archive, raster, products.toArray()), 256);
        double[] thresholds = {.60, .72, .53, .76};
        int p = 0;
        for (int i = 0; i < ALIASES.length; i++) {
            for (String ignored : ALIASES[i]) {
                require(RULES[i].equals(config.products.get(p).thresholdRule), "canonical rule");
                require(thresholds[i] == config.models.get(0).thresholds[p++], "alias threshold");
            }
        }
        require(.60 == config.models.get(0).thresholds[p], "legacy threshold object");
        Map<String,Object> singleton = request(root.resolve("singleton"), archive, raster, binary("binary", "p10"));
        Json.object(((List<?>) singleton.get("models")).get(0)).put("members", Collections.singletonList("rep-1"));
        require(.63 == new MatrixRequest(singleton, 256).models.get(0).thresholds[0], "selected singleton threshold");
        for (Object invalid : Arrays.asList(-.2, "-0.5", "NaN", "Infinity", "1e999"))
            rejected(request(root.resolve("invalid"), archive, raster, binary("binary", invalid)), "nonnegative");
    }

    private static void multiThreshold(Path root, Path archive, Path raster) throws Exception {
        Map<String,Object> fold = binary("fold", "p10");
        fold.put("member", "rep-0");
        Path output = root.resolve("combined");
        Map<String,Object> request = request(output, archive, raster, binary("binary_p10", "p10"), binary("binary_maxss", "maxss"),
                fold, binary("absolute_string", "0.65"), binary("absolute_number", 0.65),
                map("id", "mean", "kind", "continuous"));
        Map<String,Object> result = MatrixProjection.run(request);
        require(number(result, "predictionCalls") == 2, "each fold is predicted once with all products selected");
        require(number(result, "continuousRereadBytes") == 0, "no continuous raster reread");
        Map<String,Object> scenario = Json.object(((List<?>) result.get("scenarios")).get(0));
        require(number(scenario, "decodedNativeBlocks") == number(scenario, "uniqueNativeBlocks"), "source blocks decoded once");
        List<?> metadata = (List<?>) result.get("binary_products");
        require(metadata.size() == 5, "one metadata entry per binary product");
        require(Json.stringify(metadata).equals(Json.stringify(Json.read(output.resolve("matrix.json")).get("binary_products"))),
                "matrix.json must retain each binary product's metadata");
        Map<String,Object> expected = map("binary_p10", .60, "binary_maxss", .72, "fold", .55, "absolute_string", .65, "absolute_number", .65);
        Map<String,Object> rules = map("binary_p10", RULES[0], "binary_maxss", RULES[1], "fold", RULES[0],
                "absolute_string", "absolute", "absolute_number", "absolute");
        for (Object entry : metadata) {
            Map<String,Object> record = Json.object(entry);
            String product = (String) record.get("productId");
            double threshold = (Double) expected.get(product);
            require(threshold == ((Number) record.get("threshold_value")).doubleValue(), "resolved threshold for " + product);
            require(rules.get(product).equals(record.get("threshold_rule")), "recorded rule for " + product);
            Path file = Paths.get((String) record.get("path"));
            require(file.getFileName().toString().equals("lynx_future_" + product + "_uint8.tif"), "standard binary filename");
            require(number(record, "suitable_cells") == checkPixels(file, threshold, "fold".equals(product)),
                    "suitable cells counted from their encoded category for " + product);
        }
        require(Files.isRegularFile(output.resolve("scenarios/future/species/lynx/lynx_future_mean_float32.tif")), "standard continuous filename");
    }

    private static long checkPixels(Path file, double threshold, boolean member) throws Exception {
        float[] values = new float[COLUMNS * ROWS];
        boolean[] valid = new boolean[values.length];
        try (GeoTiffWindowSource source = new GeoTiffWindowSource(file)) {
            source.read(0, 0, ROWS, COLUMNS, values, valid);
        }
        long count = 0;
        for (int cell = 0; cell < values.length; cell++) {
            int column = cell % COLUMNS;
            require(valid[cell] == (column != 0), "NoData mask preserved");
            if (!valid[cell]) continue;
            float x = column / (float) COLUMNS;
            float first = (float) (Math.exp(.5 * x) / 2);
            float second = (float) (Math.exp(.75 * x) / 2);
            boolean suitable = (member ? first : (first + second) / 2) >= threshold;
            require(values[cell] == (suitable ? 1 : 0), "wrong classification for " + file.getFileName());
            if (suitable) count++;
        }
        return count;
    }

    private static Path archive(Path root, String label, String results) throws Exception {
        Path training = Files.createDirectory(root.resolve("training-" + label));
        for (int fold = 0; fold < 2; fold++) {
            String weight = "temperature, " + (fold == 0 ? "0.5" : "0.75") + ", 0, 1\n";
            Files.write(training.resolve("lynx_" + fold + ".lambdas"), (weight
                    + "linearPredictorNormalizer, 0\ndensityNormalizer, 2\nnumBackgroundPoints, 50\nentropy, 0\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
        Files.write(training.resolve("maxentResults.csv"), results.getBytes(StandardCharsets.UTF_8));
        Files.write(training.resolve("lynx.html"), "<html><body>MaxEnt report</body></html>".getBytes(StandardCharsets.UTF_8));
        Path archive = root.resolve("archive-" + label);
        ModelArchive.importArchive(map("speciesId", "lynx", "sourceDirectory", training.toString(), "outputDirectory", archive.toString()));
        return archive;
    }

    private static Path raster(Path root) throws Exception {
        GridGeometry grid = new GridGeometry(COLUMNS, ROWS, 20, .1, 0, 40, 0, -.1, 4326, false, false);
        GeoTiffWriter.Layout layout = new GeoTiffWriter.Layout(grid, GeoTiffWriter.SampleType.FLOAT32,
                GeoTiffWriter.Compression.DEFLATE, 1, COLUMNS, 1, "-9999", false);
        Path file = root.resolve("temperature.tif");
        GeoTiffWriter writer = new GeoTiffWriter(file, root.resolve("temperature.idx"), layout, 0);
        ByteBuffer samples = ByteBuffer.allocate(COLUMNS * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (int c = 0; c < COLUMNS; c++) samples.putFloat(c == 0 ? NODATA : c / (float) COLUMNS);
        byte[] row = layout.compress(samples.array());
        for (int r = 0; r < ROWS; r++) writer.append(r, row);
        writer.finish();
        return file;
    }

    private static Map<String,Object> request(Path output, Path archive, Path raster, Object... products) {
        return map("schemaVersion", 1, "outputDirectory", output.toString(), "parallelism", 4, "memoryBudgetMiB", 256,
                "outputScale", "raw", "models", Arrays.asList(map("id", "lynx", "package", archive.toString())),
                "scenarios", Arrays.asList(map("id", "future", "layers", map("temperature", raster.toString()))),
                "products", Arrays.asList(products));
    }

    private static Map<String,Object> binary(String id, Object threshold) { return map("id", id, "kind", "binary", "threshold", threshold); }
    private static Map<String,Object> map(Object... pairs) { return JobStore.map(pairs); }
    private static long number(Map<String,Object> map, String key) { return ((Number) map.get(key)).longValue(); }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }

    private static void rejected(Map<String,Object> request, String reason) throws Exception {
        try {
            new MatrixRequest(request, 256);
            throw new AssertionError("Expected threshold validation failure");
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage().contains(reason), expected.getMessage());
        }
    }
}
