package density.backend;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/** Reports durable output windows. Throughput counts logical pixels once per model. */
final class MatrixProgress {
    private final Consumer<Map<String,Object>> listener;
    private final boolean stageEvents = Boolean.getBoolean("density.backend.stageEvents");
    private final int models;
    private final long total;
    private final double totalPixels;
    private long before, sceneStarted, computeStarted;
    private double pixelsBefore, reusedPixels, completedComputePixels, completedComputeSeconds;

    MatrixProgress(MatrixRequest config, Consumer<Map<String,Object>> listener) {
        this.listener = listener;
        models = config.models.size();
        long strips = 0;
        double pixels = 0;
        for (MatrixRequest.Scenario scenario : config.scenarios) {
            strips = Math.addExact(strips, scenario.layouts[0].blockCount);
            pixels += (double) scenario.grid.width * scenario.grid.height;
        }
        total = strips;
        totalPixels = pixels;
        listener.accept(JobStore.map("event", "task_start", "total_scenarios", config.scenarios.size(),
                "total_models", models, "total_strips", total));
    }

    void startScenario() { sceneStarted = System.nanoTime(); }

    void log(String message) {
        if (stageEvents && message != null) listener.accept(JobStore.map("event", "log", "message", message));
    }

    void startAudit(String scenarioId, int totalLayers) {
        if (!stageEvents || totalLayers <= 0) return;
        log("Auditing " + totalLayers + " source rasters for scenario [" + scenarioId + "]...");
        Map<String,Object> event = JobStore.map("event", "progress", "scope", "stage", "phase", "audit",
                "scenario", scenarioId, "completed", 0, "total", totalLayers, "percent", 0.0,
                "message", "Auditing raster inputs [" + scenarioId + "] (0/" + totalLayers + ")");
        listener.accept(event);
    }

    void auditLayer(String scenarioId, int done, int totalLayers, long auditStartNanos, SharedScenarioSource.Seal seal) {
        if (!stageEvents || totalLayers <= 0) return;
        double elapsed = Math.max(1e-6, (System.nanoTime() - auditStartNanos) / 1e9);
        Long eta = done >= totalLayers ? Long.valueOf(0L)
                : (elapsed >= 0.3 && done > 0 ? Long.valueOf((long) Math.ceil((totalLayers - done) * elapsed / done)) : null);
        Map<String,Object> event = JobStore.map("event", "progress", "scope", "stage", "phase", "audit",
                "scenario", scenarioId, "completed", done, "total", totalLayers,
                "percent", 100.0 * done / totalLayers,
                "message", "Auditing raster inputs [" + scenarioId + "] (" + done + "/" + totalLayers + ")");
        if (eta != null) event.put("eta_seconds", eta);
        listener.accept(event);
        if (seal != null) {
            log(String.format(Locale.ROOT, "Audited [%s] %s (%s, %.1f MiB)",
                    scenarioId, seal.layer.path.getFileName(),
                    seal.reused ? "reused seal" : "hashed", seal.auditBytes / 1048576.0));
        }
    }

    void startCompute(MatrixRequest.Scenario scenario, long reused) {
        computeStarted = System.nanoTime();
        reusedPixels = pixels(scenario.layouts[0], reused);
        if (reused > 0) commit(scenario, reused);
    }

    void commit(MatrixRequest.Scenario scenario, long strips) {
        long completed = before + strips;
        double pixels = pixels(scenario.layouts[0], strips);
        double scenarioPixels = Math.max(0.0, pixels - reusedPixels);
        double scenarioSeconds = secondsSince(computeStarted);
        double totalWorkPixels = completedComputePixels + scenarioPixels;
        double totalWorkSeconds = Math.max(1e-6, completedComputeSeconds + scenarioSeconds);
        double rate = totalWorkPixels > 0 ? totalWorkPixels * models / totalWorkSeconds : 0.0;
        Long eta = null;
        if (completed == total) eta = 0L;
        else if (rate > 0) eta = (long) Math.ceil(Math.max(0, totalPixels - pixelsBefore - pixels) * models / rate);
        listener.accept(JobStore.map("event", "progress", "scenario", scenario.id, "completed_strips", completed,
                "percent", 100.0 * completed / total, "mpixels_per_sec", rate / 1e6, "eta_seconds", eta));
    }

    void completeScenario(MatrixRequest.Scenario scenario) {
        GeoTiffWriter.Layout layout = scenario.layouts[0];
        double scenarioTotalPixels = pixels(layout, layout.blockCount);
        completedComputePixels += Math.max(0.0, scenarioTotalPixels - reusedPixels);
        if (computeStarted != 0) completedComputeSeconds += secondsSince(computeStarted);
        before += layout.blockCount;
        pixelsBefore += scenarioTotalPixels;
        listener.accept(JobStore.map("event", "scenario_complete", "scenario", scenario.id,
                "elapsed_seconds", secondsSince(sceneStarted)));
    }

    private static double pixels(GeoTiffWriter.Layout layout, long strips) {
        if (strips == layout.blockCount) return (double) layout.geometry.width * layout.geometry.height;
        return (double) layout.blockRow(strips) * layout.geometry.width + (double) layout.blockRows(strips) * layout.blockColumn(strips);
    }

    static Map<String,Object> complete(Map<String,Object> result, long started) {
        return JobStore.map("event", "task_complete", "total_elapsed_seconds", secondsSince(started), "result", result);
    }

    static Map<String,Object> error(String code, Object message) {
        return JobStore.map("event", "error", "code", code, "message", message);
    }

    static void write(PrintStream stream, Map<String,Object> item) {
        byte[] json = (Json.stringify(item) + "\n").getBytes(StandardCharsets.UTF_8);
        stream.write(json, 0, json.length);
        stream.flush();
    }

    private static double secondsSince(long start) { return (System.nanoTime() - start) / 1e9; }
}
