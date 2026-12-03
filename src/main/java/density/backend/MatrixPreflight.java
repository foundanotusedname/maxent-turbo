package density.backend;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Read-only matrix resource and alignment diagnostics using the projection reader and planner. */
public final class MatrixPreflight {
    private MatrixPreflight() { }

    public static Map<String,Object> check(Map<String,Object> request) {
        long started = System.nanoTime();
        List<Map<String,Object>> diagnostics = new ArrayList<Map<String,Object>>();
        Map<String,Object> report = JobStore.map("diagnostics", diagnostics);
        MatrixRequest plan = null;
        try {
            plan = new MatrixRequest(request, JobService.currentHeapMiB());
        } catch (IOException | IllegalArgumentException | ArithmeticException failure) {
            diagnose(request, diagnostics);
            if (message(failure).startsWith("memoryBudgetMiB")) {
                diagnostics.add(issue("MEMORY_BUDGET", message(failure), "Increase memoryBudgetMiB or reduce parallelism."));
            } else {
                if (diagnostics.isEmpty()) diagnostics.add(issue("INVALID_REQUEST", message(failure),
                        "Correct the indicated field, model archive, threshold, or raster path in the matrix request."));
                else report.put("requestError", message(failure));
            }
        }
        if (plan != null) {
            List<?> scenarios = MatrixRequest.list(request, "scenarios");
            for (int i = 0; i < plan.scenarios.size(); i++) {
                MatrixRequest.Scenario scene = plan.scenarios.get(i);
                inspectLayers(Json.object(scenarios.get(i)), Collections.emptySet(), scene, diagnostics);
            }
            try {
                JobStore.separate(plan.output, JobStore.inputs("matrix-project", request));
                if (plan.speciesFirst) MatrixOutput.validateSpeciesFolders(plan, MatrixProjection.fingerprint(plan.request));
                capacity(plan, report, diagnostics);
            } catch (IOException | IllegalArgumentException | ArithmeticException failure) {
                diagnostics.add(issue("OUTPUT_UNAVAILABLE", message(failure),
                        "Choose a writable output directory on a drive with enough free space, outside the input directories."));
            }
        }
        report.put("ok", diagnostics.isEmpty());
        report.put("elapsedMillis", (System.nanoTime() - started) / 1_000_000L);
        return report;
    }

    private static void diagnose(Map<String,Object> request, List<Map<String,Object>> diagnostics) {
        try {
            Set<String> variables = new TreeSet<String>();
            Map<Path,ModelArchive> archives = new HashMap<Path,ModelArchive>();
            for (Object item : MatrixRequest.list(request, "models")) {
                Map<String,Object> model = Json.object(item);
                try {
                    Path path = JobStore.path(model, "package").toRealPath();
                    ModelArchive archive = archives.get(path);
                    if (archive == null) {
                        archive = ModelArchive.open(path);
                        archives.put(path, archive);
                    }
                    if (model.containsKey("members")) {
                        for (Object member : MatrixRequest.list(model, "members"))
                            variables.addAll(archive.member(MatrixRequest.string(member, "selected member")).variables());
                    } else {
                        for (ModelArchive.Member member : archive.members()) variables.addAll(member.variables());
                    }
                } catch (IOException | IllegalArgumentException failure) {
                    Map<String,Object> diagnostic = issue("MODEL_INVALID", message(failure),
                            "Check the model package path and selected members. Use model-verify to inspect the archive.");
                    diagnostic.put("model", model.get("id"));
                    diagnostics.add(diagnostic);
                }
            }
            for (Object item : MatrixRequest.list(request, "scenarios"))
                inspectLayers(Json.object(item), variables, null, diagnostics);
        } catch (IllegalArgumentException failure) {
            diagnostics.add(issue("INVALID_REQUEST", message(failure), "Correct the models and scenarios arrays in the matrix request."));
        }
    }

    private static void inspectLayers(Map<String,Object> scene, Set<String> required, MatrixRequest.Scenario planned,
                                      List<Map<String,Object>> diagnostics) {
        Object id = scene.get("id");
        Map<String,Object> layers;
        int epsg;
        boolean projected;
        try {
            layers = Json.object(scene.get("layers"));
            epsg = scene.containsKey("epsg") ? JobService.integer(scene.get("epsg"), "epsg", 1024, 32766) : 0;
            projected = MatrixRequest.bool(scene, "projectedCrs", false);
        } catch (IllegalArgumentException failure) {
            diagnostics.add(layerIssue(id, null, "SCENARIO_INVALID", message(failure),
                    "Provide a layers object and correct the EPSG override for this scenario."));
            return;
        }
        Set<String> names = new LinkedHashSet<String>(required);
        names.addAll(layers.keySet());
        if (scene.containsKey("prior")) names.add(MatrixRequest.PRIOR);
        GridGeometry reference = planned == null ? null : planned.grid;
        String referenceName = planned == null ? null : planned.layers.keySet().iterator().next();
        Map<Path,GridGeometry> inspected = new HashMap<Path,GridGeometry>();
        if (planned != null) for (SharedScenarioSource.Layer layer : planned.distinct.values()) inspected.put(layer.path, layer.geometry);
        for (String name : names) {
            if (planned != null && planned.layers.containsKey(name)) continue;
            boolean prior = MatrixRequest.PRIOR.equals(name);
            String label = prior ? "prior" : name;
            if (!prior && !layers.containsKey(name)) {
                diagnostics.add(layerIssue(id, label, "MISSING_VARIABLE", "Missing required variable " + name,
                        "Add layers." + name + " with the absolute path to its raster, aligned to this scenario."));
                continue;
            }
            try {
                Path path = JobStore.path(prior ? scene : layers, label).toRealPath();
                GridGeometry grid = inspected.get(path);
                if (grid == null) {
                    grid = new SharedScenarioSource.Layer(path, epsg, projected).geometry;
                    inspected.put(path, grid);
                }
                if (reference == null) {
                    reference = grid;
                    referenceName = label;
                } else if (!reference.alignedWith(grid)) {
                    diagnoseGrid(id, label, referenceName, path, reference, grid, diagnostics);
                }
            } catch (IOException | IllegalArgumentException | ArithmeticException failure) {
                diagnostics.add(layerIssue(id, label, "LAYER_UNREADABLE", message(failure),
                        "Check the raster path, single-band encoding and CRS against the scenario grid."));
            }
        }
    }

    private static void diagnoseGrid(Object scene, String layer, String reference, Path path,
                                     GridGeometry expected, GridGeometry actual, List<Map<String,Object>> diagnostics) {
        List<String> differences = new ArrayList<String>();
        if (expected.width != actual.width || expected.height != actual.height) differences.add("dimensions");
        if (expected.epsg != actual.epsg || expected.projected != actual.projected) differences.add("crs");
        double[] res = resolution(expected), observed = resolution(actual);
        if (!close(res[0], observed[0], res[0]) || !close(res[1], observed[1], res[1])) differences.add("resolution");
        List<Double> box = bounds(expected), actualBox = bounds(actual);
        for (int i = 0; i < box.size(); i++) {
            if (!close(box.get(i), actualBox.get(i), res[i % 2])) {
                differences.add("bounds");
                break;
            }
        }
        if (differences.isEmpty()) differences.add("transform");
        Map<String,Object> issue = layerIssue(scene, layer, "GRID_MISMATCH", "Layer " + layer + " differs from " + reference + " in " + differences,
                "Reproject, resample and snap " + layer + " to the grid of " + reference + " in the same scenario.");
        issue.put("path", path.toString());
        issue.put("referenceLayer", reference);
        issue.put("differences", differences);
        issue.put("expectedGrid", grid(expected, res, box));
        issue.put("actualGrid", grid(actual, observed, actualBox));
        diagnostics.add(issue);
    }

    private static boolean close(double x, double y, double scale) { return Math.abs(x - y) <= 1e-8 * scale; }

    private static double[] resolution(GridGeometry g) {
        return new double[] {Math.hypot(g.xScale, g.yShear), Math.hypot(g.xShear, g.yScale)};
    }

    private static List<Double> bounds(GridGeometry g) {
        double xMin = g.originX, xMax = g.originX, yMin = g.originY, yMax = g.originY;
        for (long col : new long[] {0, g.width}) {
            for (long row : new long[] {0, g.height}) {
                double x = g.originX + col * g.xScale + row * g.xShear;
                double y = g.originY + col * g.yShear + row * g.yScale;
                xMin = Math.min(xMin, x); xMax = Math.max(xMax, x);
                yMin = Math.min(yMin, y); yMax = Math.max(yMax, y);
            }
        }
        return Arrays.asList(xMin, yMin, xMax, yMax);
    }

    private static Map<String,Object> grid(GridGeometry g, double[] resolution, List<Double> bounds) {
        Map<String,Object> grid = SharedScenarioSource.geometry(g);
        grid.put("resolution", Arrays.asList(resolution[0], resolution[1]));
        grid.put("bounds", bounds);
        return grid;
    }

    private static void capacity(MatrixRequest plan, Map<String,Object> report, List<Map<String,Object>> diagnostics) throws IOException {
        long outputBytes = 0, scratchBytes = 0, peakBytes = 0;
        Set<Path> sources = new HashSet<Path>();
        for (MatrixRequest.Scenario scene : plan.scenarios) {
            peakBytes = Math.max(peakBytes, scene.strips.estimatedPeakBytes);
            for (GeoTiffWriter.Layout layout : scene.layouts) {
                outputBytes = Math.addExact(outputBytes, Math.multiplyExact(layout.maximumFileBytes(), plan.models.size()));
                scratchBytes = Math.addExact(scratchBytes, Math.multiplyExact(layout.checkpointIndexBytes(), plan.models.size()));
            }
            for (SharedScenarioSource.Layer layer : scene.distinct.values()) {
                if (!"none".equals(plan.verification) && sources.add(layer.path))
                    scratchBytes = Math.addExact(scratchBytes, Math.multiplyExact(32L, layer.nativeBlocks));
                if (layer.isSequential() && scene.layouts[0].tiled) scratchBytes = Math.addExact(scratchBytes,
                        Math.multiplyExact(4L * scene.grid.width, scene.grid.height));
            }
        }
        long needed = Math.addExact(outputBytes, scratchBytes);
        report.put("estimatedOutputBytes", outputBytes);
        report.put("estimatedRequiredFreeBytes", needed);
        report.put("peakPlannedBytes", peakBytes);
        report.put("workerHeapMiB", plan.workerHeapMiB);
        report.put("memoryBudgetMiB", plan.memoryMiB);
        report.put("outputDirectory", plan.output.toString());
        FileStore jobStore = Files.getFileStore(MatrixOutput.writableAncestor(plan.output));
        FileStore productStore = plan.productDirectory.equals(plan.output) ? jobStore
                : Files.getFileStore(MatrixOutput.writableAncestor(plan.productDirectory));
        long usable = productStore.getUsableSpace();
        report.put("usableSpaceBytes", usable);
        if (plan.speciesFirst) {
            report.put("outputLayout", "species-first");
            report.put("productDirectory", plan.productDirectory.toString());
        }
        if (jobStore.equals(productStore)) {
            checkSpace(diagnostics, "Output and checkpoints", needed, usable);
        } else {
            long checkpointUsable = jobStore.getUsableSpace();
            report.put("checkpointUsableSpaceBytes", checkpointUsable);
            report.put("estimatedCheckpointBytes", scratchBytes);
            checkSpace(diagnostics, "GeoTIFF products", outputBytes, usable);
            checkSpace(diagnostics, "Job checkpoints", scratchBytes, checkpointUsable);
        }
    }

    private static void checkSpace(List<Map<String,Object>> diagnostics, String description, long needed, long usable) {
        if (usable < needed) diagnostics.add(issue("INSUFFICIENT_SPACE", description + " require up to " + needed +
                " bytes, but only " + usable + " bytes are available.", "Use a drive with more free space or select fewer products, models or scenarios."));
    }

    private static Map<String,Object> layerIssue(Object id, String layer, String code, String message, String suggestion) {
        Map<String,Object> issue = issue(code, message, suggestion);
        issue.put("scenario", id);
        if (layer != null) issue.put("layer", layer);
        return issue;
    }

    private static Map<String,Object> issue(String code, String message, String suggestion) {
        return JobStore.map("severity", "error", "code", code, "message", message, "suggestion", suggestion);
    }

    private static String message(Exception error) { return error.getMessage() == null ? error.toString() : error.getMessage(); }
}
