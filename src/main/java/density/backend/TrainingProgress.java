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
        if (DESTINATION != null) publish(message, null);
    }

    public static void progress(String message, double percent) {
        if (DESTINATION != null && Double.isFinite(percent)) {
            publish(message, Math.max(0, Math.min(100, percent)));
        }
    }

    private static synchronized void publish(String message, Double percent) {
        long time = System.nanoTime();
        if (unavailable || lastUpdate != 0 && time - lastUpdate < UPDATE_INTERVAL) return;
        try {
            write(DESTINATION, message, percent);
            lastUpdate = time;
        } catch (IOException error) {
            unavailable = true;
            System.err.println("Could not update training progress: " + error.getMessage());
        }
    }

    static void stage(Path file, String message) {
        if (file == null) return;
        try {
            write(file, message, null);
        } catch (IOException ignored) {
            // A missing progress snapshot cannot invalidate a training result.
        }
    }

    private static void write(Path file, String message, Double percent) throws IOException {
        Map<String,Object> status = new LinkedHashMap<String,Object>();
        status.put("event", "progress");
        status.put("scope", "stage");
        status.put("message", message == null ? "Training" : message);
        if (percent != null) status.put("percent", percent);
        FilesEx.writeJson(file, status);
    }
}
