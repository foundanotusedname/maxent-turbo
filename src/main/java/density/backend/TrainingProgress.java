package density.backend;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Best-effort status sidecar for the isolated training process. */
public final class TrainingProgress {
    static final String FILE_PROPERTY = "density.training.progressFile";
    private static final long UPDATE_INTERVAL = TimeUnit.MILLISECONDS.toNanos(500);
    private static final Path DESTINATION = destination();
    private static long lastUpdate;
    private static boolean unavailable;

    private TrainingProgress() {}

    private static Path destination() {
        String value = System.getProperty(FILE_PROPERTY);
        return value == null ? null : Paths.get(JvmArguments.encoded() ? JvmArguments.decode(value) : value);
    }

    public static void stage(String message) {
        if (DESTINATION != null) publish(message, null, null, false);
    }

    public static void progress(String message, double percent) {
        progress(message, percent, null);
    }

    public static void progress(String message, double percent, Long etaSeconds) {
        if (DESTINATION != null && Double.isFinite(percent)) {
            double clamped = Math.max(0, Math.min(100, percent));
            publish(message, clamped, etaSeconds, clamped >= 100.0);
        }
    }

    private static synchronized void publish(String message, Double percent, Long etaSeconds, boolean force) {
        long time = System.nanoTime();
        if (unavailable || (!force && lastUpdate != 0 && time - lastUpdate < UPDATE_INTERVAL)) return;
        try {
            write(DESTINATION, message, percent, etaSeconds);
            lastUpdate = time;
        } catch (IOException error) {
            unavailable = true;
            System.err.println("Could not update training progress: " + error.getMessage());
        }
    }

    static void stage(Path file, String message) {
        if (file == null) return;
        try {
            write(file, message, null, null);
        } catch (IOException ignored) {
            // A missing progress snapshot cannot invalidate a training result.
        }
    }

    static void progress(Path file, String message, double percent, Long etaSeconds) {
        if (file == null || !Double.isFinite(percent)) return;
        try {
            write(file, message, Math.max(0, Math.min(100, percent)), etaSeconds);
        } catch (IOException ignored) {
            // A missing progress snapshot cannot invalidate a training result.
        }
    }

    private static void write(Path file, String message, Double percent, Long etaSeconds) throws IOException {
        Map<String,Object> status = new LinkedHashMap<String,Object>();
        status.put("event", "progress");
        status.put("scope", "stage");
        status.put("message", message == null ? "Training" : message);
        if (percent != null) status.put("percent", percent);
        if (etaSeconds != null) status.put("eta_seconds", etaSeconds);
        FilesEx.writeJson(file, status);
    }
}
