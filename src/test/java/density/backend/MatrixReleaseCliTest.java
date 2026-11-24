package density.backend;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Verifies the public NDJSON contract and preflight diagnostics through the packaged entry point. */
public final class MatrixReleaseCliTest {
    public static void main(String[] ignored) throws Exception {
        Path root = Files.createTempDirectory(Paths.get("build").toAbsolutePath(), "matrix-release-cli-");
        Path weights = root.resolve("fixture.lambdas");
        Files.write(weights, ("temperature, 1, 0, 1\nrain, 0, 0, 1\nlinearPredictorNormalizer, 0\n"
                + "densityNormalizer, 2\nnumBackgroundPoints, 50\nentropy, 0\n").getBytes(StandardCharsets.UTF_8));
        Path model = root.resolve("model");
        ModelBundle.importModel(weights, model, JobStore.map("outputformat", "raw"), JobStore.map());
        GridGeometry geometry = new GridGeometry(8, 17, 100, .1, 0, 30, 0, -.1, 4326, false, false);
        Path raster = raster(root, "aligned", geometry);
        Path shifted = raster(root, "shifted", new GridGeometry(7, 17, 90, .2, 0, 31, 0, -.1, 4269, false, false));
        Path output = root.resolve("output");
        Map<String,Object> goodLayers = JobStore.map("temperature", raster.toString(), "rain", raster.toString());
        Map<String,Object> request = JobStore.map("schemaVersion", 1, "outputDirectory", output.toString(),
                "outputScale", "raw", "memoryBudgetMiB", 256,
                "models", Arrays.asList(JobStore.map("id", "species", "package", model.toString())),
                "scenarios", Arrays.asList(JobStore.map("id", "present", "layers", goodLayers),
                        JobStore.map("id", "ssp245", "layers", goodLayers)),
                "products", Arrays.asList(JobStore.map("id", "binary_035", "kind", "binary", "threshold", "0.35")));
        Path file = root.resolve("request.json");
        FilesEx.writeJson(file, request);

        Map<String,Object> report = Json.object(invoke(root, 0, "preflight", file.toString()).get(0).get("result"));
        require(Boolean.TRUE.equals(report.get("ok")), "preflight should accept the fixture");
        require(((List<?>) report.get("diagnostics")).isEmpty(), "no diagnostics for aligned complete input");
        require(number(report, "estimatedOutputBytes") > 0 && number(report, "estimatedRequiredFreeBytes") >= number(report, "estimatedOutputBytes")
                && number(report, "usableSpaceBytes") >= number(report, "estimatedRequiredFreeBytes"), "storage estimate and capacity");
        require(number(report, "peakPlannedBytes") > 0 && !Files.exists(output), "positive memory estimate with no output directory");

        Map<String,Object> invalid = JobStore.copy(request);
        invalid.put("outputDirectory", root.resolve("invalid-output").toString());
        invalid.put("scenarios", Arrays.asList(JobStore.map("id", "missing", "layers", JobStore.map("temperature", raster.toString())),
                JobStore.map("id", "misaligned", "layers", JobStore.map("temperature", raster.toString(),
                        "rain", raster.toString(), "extra", shifted.toString()))));
        Path badFile = root.resolve("invalid.json");
        FilesEx.writeJson(badFile, invalid);
        Map<String,Object> bad = invoke(root, 2, "preflight", badFile.toString()).get(0);
        require(Boolean.FALSE.equals(bad.get("ok")), "preflight exit status for bad input");
        List<?> problems = (List<?>) Json.object(bad.get("result")).get("diagnostics");
        require(problems.size() == 2, "preflight must diagnose separate scenarios and unused layers");
        Map<String,Object> missing = Json.object(problems.get(0)), mismatch = Json.object(problems.get(1));
        require("MISSING_VARIABLE".equals(missing.get("code")) && "rain".equals(missing.get("layer"))
                && missing.get("suggestion").toString().contains("layers.rain"), "exact dependency diagnostic");
        require("GRID_MISMATCH".equals(mismatch.get("code")) && "extra".equals(mismatch.get("layer"))
                && ((List<?>) mismatch.get("differences")).containsAll(Arrays.asList("dimensions", "resolution", "bounds", "crs")),
                "all geometry fields diagnosed on an unused layer");
        require(!Files.exists(output), "failed preflight also has no write side effects");

        Map<String,Object> lowMemory = JobStore.copy(request);
        lowMemory.put("memoryBudgetMiB", 32);
        Path lowMemoryFile = root.resolve("low-memory.json");
        FilesEx.writeJson(lowMemoryFile, lowMemory);
        List<?> memory = (List<?>) Json.object(invoke(root, 2, "preflight", lowMemoryFile.toString()).get(0).get("result")).get("diagnostics");
        require("MEMORY_BUDGET".equals(Json.object(memory.get(0)).get("code")), "insufficient memory produces an actionable diagnosis");

        List<Map<String,Object>> streamed = invoke(root, 0, "matrix-project", file.toString(), "--progress-events");
        verifyEvents(streamed, "matrix-project");
        verifyEvents(invoke(root, 0, "--progress-events", "resume", output.toString()), "resume");
        List<Map<String,Object>> ordinary = invoke(root, 0, "matrix-project", file.toString());
        require(ordinary.size() == 1 && Boolean.TRUE.equals(ordinary.get(0).get("ok")), "unflagged commands retain one final JSON object");
        List<Map<String,Object>> failed = invoke(root, 1, "matrix-project", badFile.toString(), "--progress-events");
        require(failed.size() == 2 && "error".equals(failed.get(0).get("event"))
                && failed.get(0).get("code").equals(Json.object(failed.get(1).get("error")).get("code")), "worker failure gets one error event and one envelope");

        Path directOutput = root.resolve("direct");
        request.put("outputDirectory", directOutput.toString());
        List<String> direct = new ArrayList<String>();
        MatrixProjection.run(request, event -> {
            String name = (String) event.get("event");
            direct.add(name);
            require(Files.exists(directOutput.resolve("matrix.json")) == "task_complete".equals(name), "Java events are emitted while computing");
        });
        require("task_start".equals(direct.get(0)) && "task_complete".equals(direct.get(direct.size()-1)), "Java API event endpoints");
        verifySpeciesFirst(root, request, weights);
        System.out.println("MatrixReleaseCliTest: NDJSON events, replay, failures, preflight dependency and grid diagnostics, memory and capacity");
    }

    private static void verifySpeciesFirst(Path root, Map<String,Object> template, Path weights) throws Exception {
        Path products = root.resolve("desktop-outputs");
        Path model = products.resolve("species/model");
        Files.createDirectories(model.getParent());
        ModelBundle.importModel(weights, model, JobStore.map("outputformat", "raw"), JobStore.map());
        Path job = products.resolve(".maxent-jobs/one/projection");
        Map<String,Object> request = JobStore.copy(template);
        request.put("outputLayout", "species-first");
        request.put("productDirectory", products.toString());
        request.put("outputDirectory", job.toString());
        request.put("models", Arrays.asList(JobStore.map("id", "species", "package", model.toString())));
        Path input = root.resolve("species-first.json");
        FilesEx.writeJson(input, request);
        invoke(root, 0, "preflight", input.toString());
        require(!Files.exists(job), "species-first preflight must not create the private job");
        verifyEvents(invoke(root, 0, "matrix-project", input.toString(), "--progress-events"), "matrix-project");
        Path image = products.resolve("species/projections/present/species_present_binary_035_uint8.tif");
        require(Files.isRegularFile(image) && Files.isRegularFile(job.resolve("matrix.json")),
                "species-first products and private job summary must be published");
        String hash = FilesEx.sha256(image);
        Map<String,Object> artifacts = Json.object(invoke(root, 0, "artifacts", job.toString()).get(0).get("result"));
        require(((List<?>) artifacts.get("artifacts")).size() == 2, "the job must verify all external raster products");
        verifyEvents(invoke(root, 0, "resume", job.toString(), "--progress-events"), "resume");
        require(hash.equals(FilesEx.sha256(image)), "species-first resume must preserve the same raster");
        request.put("outputDirectory", products.resolve(".maxent-jobs/two/projection").toString());
        FilesEx.writeJson(input, request);
        invoke(root, 2, "preflight", input.toString());
        require(hash.equals(FilesEx.sha256(image)), "another job must not take over a product folder");
    }

    private static void verifyEvents(List<Map<String,Object>> events, String command) {
        Map<String,Object> start = events.get(0);
        require("task_start".equals(start.get("event")) && number(start, "total_models") == 1
                && number(start, "total_scenarios") == 2, "task start totals");
        long total = number(start, "total_strips"), completed = 0;
        int scenarios = 0;
        List<String> scenarioNames = Arrays.asList("present", "ssp245");
        for (int i = 1; i < events.size() - 2; i++) {
            Map<String,Object> event = events.get(i);
            require(scenarioNames.get(scenarios).equals(event.get("scenario")), "scenario label and order");
            if ("scenario_complete".equals(event.get("event"))) {
                require(number(event, "elapsed_seconds") >= 0, "scenario time");
                scenarios++;
            } else {
                require("progress".equals(event.get("event")), "progress event type");
                long next = number(event, "completed_strips");
                require(next > completed && next <= total, "progress tracks a monotonic durable count");
                require(((Number) event.get("percent")).doubleValue() == 100.0 * next / total
                        && number(event, "mpixels_per_sec") >= 0 && event.containsKey("eta_seconds"), "progress metrics and ETA");
                completed = next;
            }
        }
        require(scenarios == 2 && completed == total, "completion accounts for all scenarios and strips");
        Map<String,Object> done = events.get(events.size()-2), finalEnvelope = events.get(events.size()-1);
        require("task_complete".equals(done.get("event")) && number(done, "total_elapsed_seconds") >= 0
                && done.get("result").equals(finalEnvelope.get("result")) && command.equals(finalEnvelope.get("command"))
                && Boolean.TRUE.equals(finalEnvelope.get("ok")), "task result matches usual JSON envelope");
    }

    private static List<Map<String,Object>> invoke(Path root, int exit, String... args) throws Exception {
        List<String> command = new ArrayList<String>(Arrays.asList(Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), BackendCli.class.getName()));
        command.addAll(Arrays.asList(args));
        Path stdout = root.resolve("cli.stdout"), stderr = root.resolve("cli.stderr");
        Process process = new ProcessBuilder(command).redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        try {
            require(process.waitFor(30, TimeUnit.SECONDS), "CLI did not finish");
            require(process.exitValue() == exit, "unexpected CLI exit " + process.exitValue() + " for " + Arrays.toString(args)
                    + "\n" + new String(Files.readAllBytes(stdout), StandardCharsets.UTF_8));
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
        List<Map<String,Object>> events = new ArrayList<Map<String,Object>>();
        for (String line : Files.readAllLines(stdout, StandardCharsets.UTF_8)) events.add(Json.object(Json.parse(line)));
        return events;
    }

    private static Path raster(Path root, String name, GridGeometry geometry) throws Exception {
        Path path = root.resolve(name + ".tif");
        GeoTiffWriter.Layout layout = new GeoTiffWriter.Layout(geometry, GeoTiffWriter.SampleType.FLOAT32,
                GeoTiffWriter.Compression.NONE, 1, (int) geometry.width, 4, "-9999", false);
        GeoTiffWriter writer = new GeoTiffWriter(path, root.resolve(name + ".idx"), layout, 0);
        for (long block = 0; block < layout.blockCount; block++) writer.append(block, new byte[layout.rawBytes(block)]);
        writer.finish();
        return path;
    }

    private static long number(Map<String,Object> map, String field) { return ((Number) map.get(field)).longValue(); }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
