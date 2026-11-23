package density.backend;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Consumer;

/** Reports durable output windows. Throughput counts logical pixels once per model. */
final class MatrixProgress {
    private final Consumer<Map<String,Object>> listener;
    private final int models;
    private final long total;
    private final double totalPixels;
    private long before, sceneStarted, computeStarted;
    private double pixelsBefore, reusedPixels;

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

    void startCompute(MatrixRequest.Scenario scenario, long reused) {
        computeStarted = System.nanoTime();
        reusedPixels = pixels(scenario.layouts[0], reused);
        if (reused > 0) commit(scenario, reused);
    }

    void commit(MatrixRequest.Scenario scenario, long strips) {
        long completed = before + strips;
        double pixels = pixels(scenario.layouts[0], strips);
        double rate = (pixels - reusedPixels) * models / Math.max(1e-9, secondsSince(computeStarted));
        Long eta = null;
        if (completed == total) eta = 0L;
        else if (rate > 0) eta = (long) Math.ceil(Math.max(0, totalPixels - pixelsBefore - pixels) * models / rate);
        listener.accept(JobStore.map("event", "progress", "scenario", scenario.id, "completed_strips", completed,
                "percent", 100.0 * completed / total, "mpixels_per_sec", rate / 1e6, "eta_seconds", eta));
    }

    void completeScenario(MatrixRequest.Scenario scenario) {
        GeoTiffWriter.Layout layout = scenario.layouts[0];
        before += layout.blockCount;
        pixelsBefore += pixels(layout, layout.blockCount);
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
