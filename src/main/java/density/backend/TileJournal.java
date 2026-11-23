package density.backend;

import java.io.IOException;
import java.nio.file.*;
import java.util.Map;

/** Durable prefix. TIFF data and its disk index must be forced before advancing. */
final class TileJournal {
    private final Path file;
    private final String fingerprint;
    private final long totalBlocks;
    private long committed;

    TileJournal(Path file, String fingerprint, long totalBlocks) throws IOException {
        this.file = file;
        this.fingerprint = fingerprint;
        this.totalBlocks = totalBlocks;
        if (Files.isSymbolicLink(file)) throw new IOException("Symlinked TIFF journal: " + file);
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            Map<String,Object> data = FilesEx.readJson(file);
            if (!fingerprint.equals(data.get("fingerprint")) || !Long.toString(totalBlocks).equals(data.get("totalBlocks")))
                throw new IOException("Matrix inputs, models or layout changed: " + file);
            try { committed = Long.parseLong((String) data.get("committedBlocks")); }
            catch (RuntimeException invalid) { throw new IOException("Invalid TIFF checkpoint: " + file, invalid); }
            if (committed < 0 || committed > totalBlocks) throw new IOException("TIFF checkpoint out of range: " + file);
        } else save(0);
    }

    long committed() { return committed; }

    void commit(long blocks) throws IOException {
        if (blocks < committed || blocks > totalBlocks) throw new IllegalArgumentException("Invalid TIFF commit: " + blocks);
        if (blocks != committed) save(blocks);
    }

    private void save(long blocks) throws IOException {
        FilesEx.writeJson(file, JobStore.map("fingerprint", fingerprint, "totalBlocks", Long.toString(totalBlocks),
                "committedBlocks", Long.toString(blocks)));
        committed = blocks;
    }
}
