package density.backend;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/** Window reductions used by the existing UInt16 climate pipeline. */
final class LegacyProjectionSummary {
    private static final int BINS = 10001;
    private long valid, suitable, clamped;
    private double area, clampedArea;
    private final Clamping[] members;

    LegacyProjectionSummary(int count) {
        members = new Clamping[count];
        for (int i = 0; i < count; i++) members[i] = new Clamping();
    }

    void add(GridGeometry grid, long firstRow, int rows, int columns, int stride, byte[] classes,
             float[][] clamping, boolean[][] masks) {
        for (int r = 0; r < rows; r++) {
            double latitude = grid.originY + (firstRow + r + .5) * grid.yScale;
            double cellArea = grid.projected || grid.epsg != 4326 || grid.xShear != 0 || grid.yShear != 0 ? 0
                    : Math.max(111.32 * Math.cos(Math.toRadians(latitude)), 0) * Math.abs(grid.xScale) * 111.32 * Math.abs(grid.yScale);
            long positive = 0;
            for (int c = 0; c < columns; c++) {
                int p = (r * stride + c) * 2;
                int value = (classes[p] & 255) | ((classes[p + 1] & 255) << 8);
                if (value != 65535) valid++;
                if (value == 10000) positive++;
            }
            suitable += positive;
            area += positive * cellArea;

            long positiveClamping = 0;
            for (int m = 0; m < members.length; m++) {
                Clamping stats = members[m];
                for (int c = 0; c < columns; c++) {
                    int p = r * columns + c;
                    float v = clamping[m][p];
                    if (masks[m][p] && Float.isFinite(v)) {
                        stats.count++;
                        stats.sum += v;
                        if (v > stats.max) stats.max = v;
                        if (v > 0f) positiveClamping++;
                        stats.histogram[PipelineProductProfile.scaledUInt16(v)]++;
                    }
                }
            }
            clamped += positiveClamping;
            clampedArea += positiveClamping * cellArea;
        }
    }

    Map<String,Object> report(String species, String scenario, double threshold, GridGeometry geometry) {
        long count = 0;
        int nonempty = 0;
        double mean = 0, p95 = 0;
        double maximum = Double.NEGATIVE_INFINITY;
        for (Clamping member : members) {
            if (member.count > 0) {
                count += member.count;
                nonempty++;
                mean += member.sum / member.count;
                long quantile = (long) Math.ceil(.95 * member.count);
                int bin = 0;
                for (long cumulative = member.histogram[bin]; cumulative < quantile; cumulative += member.histogram[++bin]) { }
                p95 += bin / 10000.0;
                maximum = Math.max(maximum, member.max);
            }
        }
        boolean areaSupported = !geometry.projected && geometry.epsg == 4326 && geometry.xShear == 0 && geometry.yShear == 0;
        return JobStore.map("species_slug", species, "scenario_slug", scenario, "replicates", members.length,
                "threshold_10pct_cloglog", threshold, "valid_cells", valid, "suitable_cells", suitable,
                "suitable_fraction", round(valid > 0 ? suitable / (double) valid : Double.NaN, 1e6),
                "suitable_area_km2", areaSupported ? round(area, 100) : null, "clamping_files", members.length,
                "clamping_mean", round(mean / nonempty, 1e6), "clamping_p95_mean", round(p95 / nonempty, 1e6),
                "clamping_max", round(maximum, 1e6),
                "clamping_positive_fraction", round(count > 0 ? clamped / (double) count : Double.NaN, 1e6),
                "clamping_positive_area_km2", areaSupported ? round(clampedArea, 100) : null);
    }

    private static Double round(double value, double scale) { return Double.isFinite(value) ? Math.rint(value * scale) / scale : null; }

    private static final class Clamping {
        long count;
        double sum, max = Double.NEGATIVE_INFINITY;
        final long[] histogram = new long[BINS];
    }

    private void write(DataOutputStream output) throws IOException {
        output.writeLong(valid);
        output.writeLong(suitable);
        output.writeLong(clamped);
        output.writeDouble(area);
        output.writeDouble(clampedArea);
        for (Clamping stats : members) {
            output.writeLong(stats.count);
            output.writeDouble(stats.sum);
            output.writeDouble(stats.max);
            int occupied = 0;
            for (long count : stats.histogram) if (count > 0) occupied++;
            output.writeShort(occupied);
            for (int i = 0; i < BINS; i++) if (stats.histogram[i] > 0) {
                output.writeShort(i);
                output.writeLong(stats.histogram[i]);
            }
        }
    }

    private void read(DataInputStream input) throws IOException {
        valid = input.readLong();
        suitable = input.readLong();
        clamped = input.readLong();
        area = input.readDouble();
        clampedArea = input.readDouble();
        for (Clamping stats : members) {
            stats.count = input.readLong();
            stats.sum = input.readDouble();
            stats.max = input.readDouble();
            int occupied = input.readUnsignedShort();
            if (occupied > BINS) throw new IOException("Invalid clamping histogram in checkpoint");
            long sum = 0;
            for (int i = 0; i < occupied; i++) {
                int bin = input.readUnsignedShort();
                long count = input.readLong();
                if (bin >= BINS || count <= 0 || stats.histogram[bin] != 0) throw new IOException("Invalid clamping bin in checkpoint");
                stats.histogram[bin] = count;
                sum = Math.addExact(sum, count);
            }
            if (sum != stats.count) throw new IOException("Clamping histogram count mismatch in checkpoint");
        }
    }

    static void save(Path work, long block, LegacyProjectionSummary[] summaries) throws IOException {
        Path temporary = Files.createTempFile(work, ".summaries-", ".part");
        try {
            try (DataOutputStream output = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temporary)))) {
                output.writeLong(block);
                for (LegacyProjectionSummary summary : summaries) summary.write(output);
            }
            try (FileChannel file = FileChannel.open(temporary, StandardOpenOption.WRITE)) { file.force(true); }
            FilesEx.atomicMove(temporary, checkpoint(work, block));
        } finally { Files.deleteIfExists(temporary); }
    }

    static void load(Path work, long block, LegacyProjectionSummary[] summaries) throws IOException {
        if (block == 0) return;
        Path snapshot = checkpoint(work, block);
        if (Files.isSymbolicLink(snapshot)) throw new IOException("Symlinked matrix summaries: " + snapshot);
        try (DataInputStream input = new DataInputStream(new BufferedInputStream(Files.newInputStream(snapshot)))) {
            if (input.readLong() != block) throw new IOException("Matrix summary checkpoint differs from raster checkpoint");
            for (LegacyProjectionSummary summary : summaries) summary.read(input);
            if (input.read() != -1) throw new IOException("Unexpected data in matrix summaries");
        }
    }

    static Path checkpoint(Path work, long block) { return work.resolve("summaries-" + block + ".bin"); }
}
