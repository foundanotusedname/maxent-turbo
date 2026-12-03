package density.backend;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/** Verifies MXE-free archive training, native ASC/PRJ matrix input, and scenario-level productIds overrides. */
public final class MatrixScenarioOverrideTest {
    private static final int COLS = 32;
    private static final int ROWS = 24;
    private static final float NODATA = -9999f;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Paths.get("build").toAbsolutePath(), "matrix-scenario-override-");

        // 1. Prepare identical environmental rasters in ASC (with ESRI Workstation .prj), ASC (no .prj), and GeoTIFF.
        Path ascWithPrj = root.resolve("current_asc_prj");
        Path ascNoPrj = root.resolve("current_asc_noprj");
        Path futureTif = root.resolve("future_tif");
        writeAscScenario(ascWithPrj, true, 0.0f);
        writeAscScenario(ascNoPrj, false, 0.0f);
        writeTifScenario(futureTif, 0.35f);
        Path currentTif = root.resolve("current_tif");
        writeTifScenario(currentTif, 0.0f);

        Path samples = root.resolve("samples.csv");
        writeSamples(samples);

        // 2. Test 1: Pure training (0 scenarios) with 3-fold Bootstrap produces complete archive and ZERO .mxe/.asc/.grd/.bil grids.
        Path trainOut = root.resolve("pure-training");
        Map<String,Object> trainReq = JobStore.map(
                "samples", samples.toString(),
                "environment", ascWithPrj.toString(),
                "outputDirectory", trainOut.toString(),
                "skipInputAudit", true,
                "options", JobStore.map("replicates", 3, "replicatetype", "Bootstrap", "randomtestpoints", 25,
                        "randomseed", false, "randomseedvalue", 42, "maximumiterations", 40, "threads", 2));
        Map<String,Object> trainRes = TrainingService.trainArchive(trainReq);
        require("completed".equals(trainRes.get("status")), "Archive training completed");
        try (Stream<Path> walk = Files.walk(trainOut)) {
            List<Path> legacyGrids = new ArrayList<Path>();
            walk.filter(Files::isRegularFile).forEach(p -> {
                String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                if (n.endsWith(".mxe") || n.endsWith(".asc") || n.endsWith(".grd") || n.endsWith(".gri") || n.endsWith(".bil")) {
                    legacyGrids.add(p);
                }
            });
            require(legacyGrids.isEmpty(), "Training must produce zero legacy prediction/summary rasters, found: " + legacyGrids);
        }
        List<?> trainedModels = (List<?>) trainRes.get("models");
        require(trainedModels.size() == 1, "Expected 1 species model archive");
        Path archiveDir = Paths.get((String) Json.object(trainedModels.get(0)).get("directory"));
        String packageId = (String) Json.object(trainedModels.get(0)).get("packageId");
        require(Files.isRegularFile(trainOut.resolve("training/maxent.log")), "Single training maxent.log should remain in training root");
        require(!Files.exists(archiveDir.resolve("diagnostics/maxent.log")), "maxent.log must NOT be duplicated into species archive diagnostics");
        verifyCoreArtifactsOnly((List<?>) trainRes.get("artifacts"), "trainArchive");
        require(ModelArchive.verifyManifestId(archiveDir, packageId), "verifyManifestId matches trained packageId");
        require(packageId.equals(ModelArchive.open(archiveDir, false).packageId()), "open(dir, false) validates published core metadata");
        Map<String,Object> verified = ModelArchive.verify(archiveDir);
        require("verified".equals(verified.get("status")), "Model archive verified");
        require("complete".equals(Json.object(verified.get("diagnostics")).get("mode")),
                "Diagnostics remain complete without MXE grids: " + verified.get("diagnostics"));
        ModelArchive archive = ModelArchive.open(archiveDir);
        require(archive.threshold("maxss", "species-average", "cloglog", null) != null,
                "Species-average maxss cloglog threshold captured in archive");

        // Verify JobService train-archive also records ONLY core inference artifacts (no full-attempt SHA-256 storm) and passes JobService.artifacts!
        Path trainJobOut = root.resolve("job-train-archive");
        Map<String,Object> trainJobReq = JobStore.map(
                "samples", samples.toString(),
                "environment", ascWithPrj.toString(),
                "outputDirectory", trainJobOut.toString(),
                "skipInputAudit", true,
                "progressSnapshots", true,
                "options", JobStore.map("replicates", 2, "replicatetype", "Bootstrap", "randomtestpoints", 25,
                        "randomseed", false, "randomseedvalue", 42, "maximumiterations", 30, "threads", 2));
        Map<String,Object> trainJobRes = JobService.run("train-archive", trainJobReq);
        require("completed".equals(trainJobRes.get("status")), "JobService train-archive completed");
        verifyCoreArtifactsOnly((List<?>) trainJobRes.get("artifacts"), "JobService train-archive");
        Map<String,Object> trainJobArt = JobService.artifacts(trainJobOut);
        verifyCoreArtifactsOnly((List<?>) trainJobArt.get("artifacts"), "JobService.artifacts(train-archive)");

        // 3. Test 2: ASC with ESRI .prj and ASC without .prj match GeoTIFF 0-bit identically in MatrixProjection.
        Path ascPrjOut = root.resolve("proj-asc-prj");
        Path ascNoPrjOut = root.resolve("proj-asc-noprj");
        Path tifRefOut = root.resolve("proj-tif-ref");
        Map<String,Object> ascPrjReq = simpleMatrixRequest(ascPrjOut, archiveDir, "current", ascLayers(ascWithPrj),
                Arrays.asList(
                        JobStore.map("id", "mean", "kind", "continuous", "statistic", "mean"),
                        JobStore.map("id", "binary_maxss", "kind", "binary", "statistic", "mean", "threshold", "maxss")));
        Map<String,Object> preflightAsc = MatrixPreflight.check(ascPrjReq);
        require(Boolean.TRUE.equals(preflightAsc.get("ok")), "Preflight accepts ASC + ESRI .prj: " + preflightAsc);
        Map<String,Object> ascNoPrjReq = simpleMatrixRequest(ascNoPrjOut, archiveDir, "current", ascLayers(ascNoPrj),
                Arrays.asList(
                        JobStore.map("id", "mean", "kind", "continuous", "statistic", "mean"),
                        JobStore.map("id", "binary_maxss", "kind", "binary", "statistic", "mean", "threshold", "maxss")));
        require(Boolean.TRUE.equals(MatrixPreflight.check(ascNoPrjReq).get("ok")), "Preflight accepts WGS84 ASC without .prj");
        Map<String,Object> tifRefReq = simpleMatrixRequest(tifRefOut, archiveDir, "current", tifLayers(currentTif),
                Arrays.asList(
                        JobStore.map("id", "mean", "kind", "continuous", "statistic", "mean"),
                        JobStore.map("id", "binary_maxss", "kind", "binary", "statistic", "mean", "threshold", "maxss")));
        Map<String,Object> ascPrjRes = MatrixProjection.run(ascPrjReq);
        Map<String,Object> ascNoPrjRes = MatrixProjection.run(ascNoPrjReq);
        Map<String,Object> tifRefRes = MatrixProjection.run(tifRefReq);
        for (String name : Arrays.asList("spA_current_mean_float32.tif", "spA_current_binary_maxss_uint8.tif")) {
            Path pAsc1 = ascPrjOut.resolve("scenarios/current/species/spA/" + name);
            Path pAsc2 = ascNoPrjOut.resolve("scenarios/current/species/spA/" + name);
            Path pTif = tifRefOut.resolve("scenarios/current/species/spA/" + name);
            verifyGeoTiffStandard(pAsc1, 4326);
            verifyGeoTiffStandard(pAsc2, 4326);
            require(FilesEx.sha256(pAsc1).equals(FilesEx.sha256(pTif)), "ASC+PRJ GeoTIFF output must be 0-bit identical to GeoTIFF input: " + name);
            require(FilesEx.sha256(pAsc2).equals(FilesEx.sha256(pTif)), "ASC(no PRJ) GeoTIFF output must be 0-bit identical to GeoTIFF input: " + name);
        }
        for (Object artObj : (List<?>) ascPrjRes.get("artifacts")) {
            require("DEFLATE".equals(Json.object(artObj).get("codec")), "Output GeoTIFF must use Deflate compression");
        }
        require(((List<?>) ascNoPrjRes.get("artifacts")).size() == 2 && ((List<?>) tifRefRes.get("artifacts")).size() == 2,
                "Expected 2 artifacts per reference run");

        // 4. Test 3: Heterogeneous single job (species-first via JobService):
        //    current (ASC) -> continuous + stddev + clamping + binary_maxss
        //    future  (TIF) -> binary_maxss ONLY (1-byte UINT8, zero Float32 files)
        Path desktopProducts = root.resolve("desktop-products");
        Path heteroJob = desktopProducts.resolve(".maxent-jobs/hetero/projection");
        List<Object> allProducts = Arrays.asList(
                JobStore.map("id", "mean", "kind", "continuous", "statistic", "mean"),
                JobStore.map("id", "stddev", "kind", "continuous", "statistic", "std"),
                JobStore.map("id", "clamping", "kind", "clamping", "statistic", "mean"),
                JobStore.map("id", "binary_maxss", "kind", "binary", "statistic", "mean", "threshold", "maxss"));
        Map<String,Object> heteroReq = JobStore.map(
                "schemaVersion", 1,
                "outputLayout", "species-first",
                "productDirectory", desktopProducts.toString(),
                "outputDirectory", heteroJob.toString(),
                "outputScale", "cloglog",
                "parallelism", 4,
                "memoryBudgetMiB", 512,
                "inputVerification", "none",
                "models", Collections.singletonList(JobStore.map("id", "spA", "package", archiveDir.toString())),
                "scenarios", Arrays.asList(
                        JobStore.map("id", "current", "layers", ascLayers(ascWithPrj)),
                        JobStore.map("id", "future", "layers", tifLayers(futureTif),
                                "productIds", Collections.singletonList("binary_maxss"))),
                "products", allProducts);

        // Verify plan allocates ONLY UINT8 for future scenario
        Map<String,Object> plan = MatrixProjection.plan(heteroReq);
        require(((Number) plan.get("productCount")).longValue() == 5L, "Expected 4 + 1 = 5 planned products, got " + plan.get("productCount"));
        List<?> plannedScenarios = (List<?>) plan.get("scenarios");
        List<?> currentPlannedProducts = (List<?>) Json.object(plannedScenarios.get(0)).get("products");
        List<?> futurePlannedProducts = (List<?>) Json.object(plannedScenarios.get(1)).get("products");
        require(currentPlannedProducts.size() == 4, "current scenario plans 4 products");
        require(futurePlannedProducts.size() == 1
                && "binary_maxss".equals(Json.object(futurePlannedProducts.get(0)).get("id"))
                && "UINT8".equals(Json.object(futurePlannedProducts.get(0)).get("type")),
                "future binary-only scenario plans ONLY 1-byte UINT8 channel: " + futurePlannedProducts);

        // Execute through JobService to also verify JobStore.verifyArtifacts / artifacts / resume!
        Map<String,Object> heteroRes = JobService.run("matrix-project", heteroReq);
        require("completed".equals(heteroRes.get("status")), "Heterogeneous matrix job completed");
        require(((List<?>) heteroRes.get("artifacts")).size() == 5, "Expected 5 total artifacts (4 current + 1 future)");

        Path curOutDir = desktopProducts.resolve("spA/projections/current");
        Path futOutDir = desktopProducts.resolve("spA/projections/future");
        List<String> curFiles = listTifs(curOutDir);
        List<String> futFiles = listTifs(futOutDir);
        require(curFiles.equals(Arrays.asList(
                "spA_current_binary_maxss_uint8.tif",
                "spA_current_clamping_float32.tif",
                "spA_current_mean_float32.tif",
                "spA_current_stddev_float32.tif")), "Unexpected current files: " + curFiles);
        require(futFiles.equals(Collections.singletonList("spA_future_binary_maxss_uint8.tif")),
                "Future binary-only directory must contain ONLY uint8 binary TIFF, found: " + futFiles);

        // Compare future binary-only output against full-mode future run -> must be 0-bit SHA-256 identical!
        Path futFullOut = root.resolve("future-full-control");
        Map<String,Object> futFullReq = simpleMatrixRequest(futFullOut, archiveDir, "future", tifLayers(futureTif), allProducts);
        MatrixProjection.run(futFullReq);
        Path futBinaryOnly = futOutDir.resolve("spA_future_binary_maxss_uint8.tif");
        Path futBinaryFull = futFullOut.resolve("scenarios/future/species/spA/spA_future_binary_maxss_uint8.tif");
        verifyGeoTiffStandard(futBinaryOnly, 4326);
        require(FilesEx.sha256(futBinaryOnly).equals(FilesEx.sha256(futBinaryFull)),
                "Binary-only future GeoTIFF must be 0-bit SHA-256 identical to full continuous+binary run");

        // Verify JobService.artifacts and JobService.resume work cleanly with species-first heterogeneous scenarios!
        Map<String,Object> artReport = JobService.artifacts(heteroJob);
        require(((List<?>) artReport.get("artifacts")).size() == 5, "JobService.artifacts verified all 5 external products");
        Map<String,Object> resumed = JobService.resume(heteroJob);
        require("completed".equals(resumed.get("status")), "Resuming heterogeneous species-first job succeeds");

        // Verify invalid productIds are rejected cleanly
        Map<String,Object> badUnknown = JobStore.copy(heteroReq);
        badUnknown.put("outputDirectory", root.resolve("bad-unknown").toString());
        badUnknown.put("productDirectory", root.resolve("bad-unknown-prod").toString());
        Json.object(((List<?>) badUnknown.get("scenarios")).get(1)).put("productIds", Collections.singletonList("does_not_exist"));
        expectInvalid(badUnknown, "unknown productId");

        Map<String,Object> badDup = JobStore.copy(heteroReq);
        badDup.put("outputDirectory", root.resolve("bad-dup").toString());
        badDup.put("productDirectory", root.resolve("bad-dup-prod").toString());
        Json.object(((List<?>) badDup.get("scenarios")).get(1)).put("productIds", Arrays.asList("binary_maxss", "binary_maxss"));
        expectInvalid(badDup, "duplicates productId");

        System.out.println("MatrixScenarioOverrideTest: MXE-free training, ASC/PRJ native matrix input, and scenario-level binary-only overrides passed.");
    }

    private static void expectInvalid(Map<String,Object> request, String expectedText) {
        try {
            new MatrixRequest(request, 256);
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage().contains(expectedText), "Expected '" + expectedText + "', got: " + expected.getMessage());
            return;
        } catch (IOException unexpected) {
            throw new AssertionError("Expected IllegalArgumentException, got IOException", unexpected);
        }
        throw new AssertionError("Expected rejection containing: " + expectedText);
    }

    private static List<String> listTifs(Path dir) throws IOException {
        List<String> names = new ArrayList<String>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.tif")) {
            for (Path p : stream) names.add(p.getFileName().toString());
        }
        Collections.sort(names);
        return names;
    }

    private static void verifyGeoTiffStandard(Path tif, int expectedEpsg) throws IOException {
        try (GeoTiffWindowSource src = new GeoTiffWindowSource(tif)) {
            GridGeometry g = src.geometry();
            require(g.width == COLS && g.height == ROWS, "GeoTIFF dimensions mismatch: " + tif);
            require(g.epsg == expectedEpsg && !g.projected, "GeoTIFF CRS mismatch: epsg=" + g.epsg + " in " + tif);
            require(src.noData() != null, "GeoTIFF missing GDAL_NODATA tag: " + tif);
            float[] vals = new float[COLS * ROWS];
            boolean[] valid = new boolean[COLS * ROWS];
            src.read(0, 0, ROWS, COLS, vals, valid);
            int validCount = 0;
            for (boolean ok : valid) if (ok) validCount++;
            require(validCount > 0 && validCount < COLS * ROWS, "GeoTIFF should preserve both valid cells and NoData mask: " + tif);
        }
    }

    private static Map<String,Object> simpleMatrixRequest(Path out, Path archive, String scenarioId,
            Map<String,Object> layers, List<Object> products) {
        return JobStore.map(
                "schemaVersion", 1,
                "outputDirectory", out.toString(),
                "outputScale", "cloglog",
                "parallelism", 4,
                "memoryBudgetMiB", 512,
                "inputVerification", "none",
                "models", Collections.singletonList(JobStore.map("id", "spA", "package", archive.toString())),
                "scenarios", Collections.singletonList(JobStore.map("id", scenarioId, "layers", layers)),
                "products", products);
    }

    private static Map<String,Object> ascLayers(Path dir) {
        return JobStore.map("bio1", dir.resolve("bio1.asc").toString(), "bio2", dir.resolve("bio2.asc").toString());
    }

    private static Map<String,Object> tifLayers(Path dir) {
        return JobStore.map("bio1", dir.resolve("bio1.tif").toString(), "bio2", dir.resolve("bio2.tif").toString());
    }

    private static void writeSamples(Path file) throws IOException {
        StringBuilder sb = new StringBuilder("species,longitude,latitude\n");
        Random rng = new Random(7);
        for (int i = 0; i < 40; i++) {
            double lon = 100.2 + rng.nextInt(COLS - 4) * 0.1 + 0.05;
            double lat = 20.2 + rng.nextInt(ROWS - 4) * 0.1 + 0.05;
            sb.append("spA,").append(lon).append(',').append(lat).append('\n');
        }
        Files.write(file, sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void writeAscScenario(Path dir, boolean writeEsriPrj, float shift) throws IOException {
        Files.createDirectories(dir);
        String esriPrj = "Projection    GEOGRAPHIC\nDatum         WGS84\nSpheroid      WGS84\nUnits         DD\nZunits        NO\nParameters    \n";
        for (int v = 0; v < 2; v++) {
            String name = "bio" + (v + 1);
            try (BufferedWriter w = Files.newBufferedWriter(dir.resolve(name + ".asc"), StandardCharsets.US_ASCII)) {
                w.write("ncols " + COLS + "\n");
                w.write("nrows " + ROWS + "\n");
                w.write("xllcorner 100.0\n");
                w.write("yllcorner 20.0\n");
                w.write("cellsize 0.1\n");
                w.write("NODATA_value -9999\n");
                for (int r = 0; r < ROWS; r++) {
                    for (int c = 0; c < COLS; c++) {
                        if (c > 0) w.write(' ');
                        float val = cellValue(v, r, c, shift);
                        w.write(val == NODATA ? "-9999" : Float.toString(val));
                    }
                    w.write('\n');
                }
            }
            if (writeEsriPrj) Files.write(dir.resolve(name + ".prj"), esriPrj.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void writeTifScenario(Path dir, float shift) throws IOException {
        Files.createDirectories(dir);
        GridGeometry geom = new GridGeometry(COLS, ROWS, 100.0, 0.1, 0, 20.0 + ROWS * 0.1, 0, -0.1, 4326, false, false);
        for (int v = 0; v < 2; v++) {
            String name = "bio" + (v + 1);
            Path tif = dir.resolve(name + ".tif");
            GeoTiffWriter.Layout layout = new GeoTiffWriter.Layout(geom, GeoTiffWriter.SampleType.FLOAT32,
                    GeoTiffWriter.Compression.DEFLATE, 1, COLS, ROWS, "-9999", false);
            GeoTiffWriter writer = new GeoTiffWriter(tif, dir.resolve(name + ".idx"), layout, 0);
            ByteBuffer buf = ByteBuffer.allocate(COLS * ROWS * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (int r = 0; r < ROWS; r++) {
                for (int c = 0; c < COLS; c++) {
                    buf.putFloat(cellValue(v, r, c, shift));
                }
            }
            writer.append(0, layout.newEncoder().compress(buf.array()));
            writer.finish();
            Files.deleteIfExists(dir.resolve(name + ".idx"));
        }
    }

    private static float cellValue(int v, int r, int c, float shift) {
        if (r == 0 && c == 0) return NODATA;
        return (float) ((v == 0 ? (r * 0.5 + c * 0.3) : (c * 0.4 - r * 0.2)) + shift);
    }

    private static void verifyCoreArtifactsOnly(List<?> artifacts, String label) {
        require(artifacts != null && !artifacts.isEmpty(), label + " must include core artifacts");
        boolean hasLambdas = false, hasManifest = false, hasResults = false;
        for (Object item : artifacts) {
            String path = String.valueOf(Json.object(item).get("path"));
            String name = Paths.get(path).getFileName().toString().toLowerCase(Locale.ROOT);
            boolean core = name.endsWith(".lambdas") || name.endsWith("_omission.csv")
                    || name.equals("maxentresults.csv") || name.equals("model.json");
            require(core, label + " must only register core inference files, found: " + path);
            if (name.endsWith(".lambdas")) hasLambdas = true;
            if (name.equals("model.json")) hasManifest = true;
            if (name.equals("maxentresults.csv")) hasResults = true;
        }
        require(hasLambdas && hasManifest && hasResults, label + " missing expected core inference files: " + artifacts);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
