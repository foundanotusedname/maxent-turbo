package density.backend;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Zero-overhead memory-backed cancellation monitor.
 * A single lightweight daemon thread polls the job's CANCEL file every 200 ms and flips an
 * in-memory AtomicBoolean, so compute and I/O hot loops never touch the filesystem.
 */
public final class CancellationMonitor implements AutoCloseable {
    public static final long POLL_INTERVAL_MS = 200L;
    private static final CancellationMonitor NONE = new CancellationMonitor(null, null);

    private final List<Path> cancelFiles;
    private final CancellationMonitor parent;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Thread poller;

    private CancellationMonitor(List<Path> cancelFiles, CancellationMonitor parent) {
        this.cancelFiles = cancelFiles;
        this.parent = parent;
        boolean alreadyCancelled = (parent != null && parent.isCancelled()) || anyFileExists(cancelFiles);
        if (alreadyCancelled) {
            cancelled.set(true);
            poller = null;
        } else if (cancelFiles != null && !cancelFiles.isEmpty()) {
            Thread thread = new Thread(this::pollLoop, "maxent-cancel-monitor");
            thread.setDaemon(true);
            thread.start();
            poller = thread;
        } else {
            poller = null;
        }
    }

    /** Returns a shared no-op monitor that never spawns a background thread. */
    public static CancellationMonitor none() {
        return NONE;
    }

    /** Creates an in-memory monitor controlled solely via {@link #cancelNow()} (useful for tests). */
    public static CancellationMonitor manual() {
        return new CancellationMonitor(null, null);
    }

    /** Monitors {@code directory/CANCEL} if {@code directory} is non-null. */
    public static CancellationMonitor forDirectory(Path directory) {
        return forDirectory(directory, null);
    }

    /** Monitors {@code directory/CANCEL} and also reflects cancellation from {@code parent}. */
    public static CancellationMonitor forDirectory(Path directory, CancellationMonitor parent) {
        if (directory == null) return parent != null ? parent : NONE;
        List<Path> files = new ArrayList<Path>(1);
        files.add(directory.toAbsolutePath().normalize().resolve("CANCEL"));
        return new CancellationMonitor(files, parent);
    }

    /** Monitors one or more explicit CANCEL marker files. */
    public static CancellationMonitor forFiles(Path... files) {
        if (files == null || files.length == 0) return NONE;
        List<Path> list = new ArrayList<Path>(files.length);
        for (Path file : files) {
            if (file != null) list.add(file.toAbsolutePath().normalize());
        }
        return list.isEmpty() ? NONE : new CancellationMonitor(list, null);
    }

    /** Pure in-memory cancellation check safe for tight loops. */
    public boolean isCancelled() {
        return cancelled.get()
                || (parent != null && parent.isCancelled())
                || Thread.currentThread().isInterrupted();
    }

    /** Throws {@link CancellationException} if cancellation has been requested. */
    public void check() {
        if (isCancelled()) throw new CancellationException("Job cancelled");
    }

    /** Throws {@link CancellationException} with stage context if cancellation has been requested. */
    public void check(String stage) {
        if (isCancelled()) throw new CancellationException((stage == null || stage.isEmpty() ? "Job" : stage) + " cancelled");
    }

    /** Forces immediate in-memory cancellation without waiting for the next poll interval. */
    public void cancelNow() {
        cancelled.set(true);
        if (poller != null) poller.interrupt();
    }

    private void pollLoop() {
        while (!closed.get() && !cancelled.get()) {
            if (parent != null && parent.isCancelled()) {
                cancelled.set(true);
                return;
            }
            if (anyFileExists(cancelFiles)) {
                cancelled.set(true);
                return;
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException wake) {
                if (closed.get() || cancelled.get()) return;
            }
        }
    }

    private static boolean anyFileExists(List<Path> files) {
        if (files == null) return false;
        for (Path file : files) {
            if (Files.exists(file)) return true;
        }
        return false;
    }

    @Override
    public void close() {
        if (this == NONE) return;
        closed.set(true);
        if (poller != null) {
            poller.interrupt();
            try {
                poller.join(500L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
