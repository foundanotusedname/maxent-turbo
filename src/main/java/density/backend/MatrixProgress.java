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
    private final double totalWork;
    private long before, sceneStarted, computeStarted, reusedStrips, completedComputeStrips;
    private double workBefore, reusedWork, completedComputeWork, completedComputePixels, completedComputeSeconds;
    private double currentScenarioWeight = 1.0;
    private double lastRateWork = 0.0, lastRateSeconds = 0.0, emaWorkRate = 0.0, smoothedEta = -1.0;

    MatrixProgress(MatrixRequest config, Consumer<Map<String,Object>> listener) {
        this.listener = listener;
        models = config.models.size();
        long strips = 0;
        double work = 0;
        for (MatrixRequest.Scenario scenario : config.scenarios) {
            strips = Math.addExact(strips, scenario.layouts[0].blockCount);
            work += (double) scenario.grid.width * scenario.grid.height * scenarioWeight(config, scenario);
        }
        total = strips;
        totalWork = work;
        listener.accept(JobStore.map("event", "task_start", "total_scenarios", config.scenarios.size(),
                "total_models", models, "total_strips", total));
    }

    private static double scenarioWeight(MatrixRequest config, MatrixRequest.Scenario scenario) {
        int productBytes = 0;
        for (MatrixRequest.Product product : scenario.products) productBytes += product.bytes(config.profile);
        return 1.0 + 0.35 * Math.max(1, productBytes);
    }

    private static double scenarioWeight(MatrixRequest.Scenario scenario) {
        int productBytes = 0;
        for (GeoTiffWriter.Layout layout : scenario.layouts) productBytes += layout.sampleType.bytes;
        return 1.0 + 0.35 * Math.max(1, productBytes);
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
        currentScenarioWeight = scenarioWeight(scenario);
        reusedStrips = reused;
        reusedWork = pixels(scenario.layouts[0], reused) * currentScenarioWeight;
        if (reused > 0) commit(scenario, reused);
    }

    void commit(MatrixRequest.Scenario scenario, long strips) {
        long completed = before + strips;
        double px = pixels(scenario.layouts[0], strips);
        double weight = currentScenarioWeight > 0 ? currentScenarioWeight : scenarioWeight(scenario);
        double work = px * weight;
        double scenarioPixels = Math.max(0.0, px - (reusedStrips > 0 ? pixels(scenario.layouts[0], reusedStrips) : 0.0));
        double scenarioWork = Math.max(0.0, work - reusedWork);
        double scenarioSeconds = secondsSince(computeStarted);
        long computedStripsNow = completedComputeStrips + Math.max(0L, strips - reusedStrips);
        double totalWorkPixels = completedComputePixels + scenarioPixels;
        double totalWorkDone = completedComputeWork + scenarioWork;
        double totalWorkSeconds = Math.max(1e-6, completedComputeSeconds + scenarioSeconds);
        double pixelRate = totalWorkPixels > 0 ? totalWorkPixels * models / totalWorkSeconds : 0.0;

        double dt = totalWorkSeconds - lastRateSeconds;
        if (dt >= 0.5 && totalWorkDone > lastRateWork) {
            double instWorkRate = (totalWorkDone - lastRateWork) / dt;
            emaWorkRate = emaWorkRate <= 0.0 ? instWorkRate : (0.25 * instWorkRate + 0.75 * emaWorkRate);
            lastRateSeconds = totalWorkSeconds;
            lastRateWork = totalWorkDone;
        }

        Long eta = null;
        if (completed == total) {
            eta = 0L;
            smoothedEta = 0.0;
        } else if (computedStripsNow >= 2 && totalWorkSeconds >= 1.5 && totalWorkDone > 0) {
            double cumWorkRate = totalWorkDone / totalWorkSeconds;
            double blendedRate = emaWorkRate > 0.0 ? (0.55 * cumWorkRate + 0.45 * emaWorkRate) : cumWorkRate;
            if (blendedRate > 0) {
                double remainingWork = Math.max(0.0, totalWork - workBefore - work);
                double rawEta = remainingWork / blendedRate;
                smoothedEta = smoothedEta < 0.0 ? rawEta : (0.30 * rawEta + 0.70 * smoothedEta);
                eta = (long) Math.ceil(smoothedEta);
            }
        }
        listener.accept(JobStore.map("event", "progress", "scenario", scenario.id, "completed_strips", completed,
                "percent", 100.0 * completed / total, "mpixels_per_sec", pixelRate / 1e6, "eta_seconds", eta));
    }

    void completeScenario(MatrixRequest.Scenario scenario) {
        GeoTiffWriter.Layout layout = scenario.layouts[0];
        double scenarioTotalPixels = pixels(layout, layout.blockCount);
        double weight = currentScenarioWeight > 0 ? currentScenarioWeight : scenarioWeight(scenario);
        double scenarioTotalWork = scenarioTotalPixels * weight;
        completedComputeStrips += Math.max(0L, layout.blockCount - reusedStrips);
        completedComputePixels += Math.max(0.0, scenarioTotalPixels - (reusedStrips > 0 ? pixels(layout, reusedStrips) : 0.0));
        completedComputeWork += Math.max(0.0, scenarioTotalWork - reusedWork);
        if (computeStarted != 0) completedComputeSeconds += secondsSince(computeStarted);
        before += layout.blockCount;
        workBefore += scenarioTotalWork;
        reusedStrips = 0;
        reusedWork = 0;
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
