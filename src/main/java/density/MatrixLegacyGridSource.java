package density;

import density.backend.CancellationMonitor;
import density.backend.FilesEx;
import density.backend.GridGeometry;
import density.backend.RasterWindowSource;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.Locale;

/** Reads legacy MaxEnt rasters (ASC, GRD, GRI, BIL) in row order, with a seekable Float32 spill for tiles. */
public final class MatrixLegacyGridSource implements RasterWindowSource {
    public static final class Header {
        public final GridGeometry geometry;
        public final String noData;

        Header(GridGeometry geometry, String noData) {
            this.geometry = geometry;
            this.noData = noData;
        }
    }

    private final Path path;
    private final GridGeometry geometry;
    private final float noData;
    private final CancellationMonitor cancel;
    private LazyGrid grid;
    private FileChannel cache;
    private long nextRow;
    private final ByteBuffer scratch = ByteBuffer.allocate(65536).order(ByteOrder.LITTLE_ENDIAN);

    public static boolean isLegacyRaster(String lowerName) {
        return lowerName.endsWith(".asc") || lowerName.endsWith(".grd")
                || lowerName.endsWith(".gri") || lowerName.endsWith(".bil");
    }

    public static Header inspect(Path path, int epsg, boolean projected) throws IOException {
        String lower = path.getFileName().toString().toLowerCase(Locale.ROOT);
        GridDimension dimension;
        double nodata;
        if (lower.endsWith(".asc")) {
            try (BufferedReader in = new BufferedReader(new FileReader(path.toFile()))) {
                dimension = GridIO.getDimension(in);
                nodata = GridIO.getNODATA_value(in);
            }
        } else if (lower.endsWith(".grd") || lower.endsWith(".gri") || lower.endsWith(".bil")) {
            GridIO.GRDHeader header = new GridIO.GRDHeader(GridIO.grdFile(path.toString()));
            dimension = header.dim;
            nodata = header.NODATA_value;
        } else {
            throw new IllegalArgumentException("Unsupported legacy raster format: " + path);
        }
        GridGeometry geom = toGeometry(path, dimension, epsg, projected);
        return new Header(geom, formatNoData((float) nodata));
    }

    public MatrixLegacyGridSource(Path path, int epsg, boolean projected, Path spill) throws IOException {
        this(path, epsg, projected, spill, CancellationMonitor.none());
    }

    public MatrixLegacyGridSource(Path path, int epsg, boolean projected, Path spill, CancellationMonitor cancel) throws IOException {
        this.path = path;
        this.cancel = cancel != null ? cancel : CancellationMonitor.none();
        this.cancel.check("Legacy raster open");
        this.grid = new LazyGrid(path.toString());
        try {
            this.geometry = toGeometry(path, grid.getDimension(), epsg, projected);
            this.noData = (float) grid.getNODATA_value();
            if (spill != null) openCache(spill);
        } catch (IOException | RuntimeException failure) {
            try { close(); } catch (IOException closing) { failure.addSuppressed(closing); }
            throw failure;
        }
    }

    private static GridGeometry toGeometry(Path path, GridDimension dimension, int epsg, boolean projected) throws IOException {
        double size = dimension.getcellsize();
        if (size <= 0 || !Double.isFinite(size)) throw new IOException("Invalid raster cell size: " + path);
        double xMin = dimension.getxllcorner();
        double yMin = dimension.getyllcorner();
        double xMax = xMin + size * dimension.getncols();
        double yMax = yMin + size * dimension.getnrows();
        int resolvedEpsg = epsg;
        boolean resolvedProjected = projected;
        if (resolvedEpsg <= 0) {
            if (xMin >= -180.5 && xMax <= 180.5 && yMin >= -90.5 && yMax <= 90.5) {
                resolvedEpsg = 4326;
                resolvedProjected = false;
            } else {
                throw new IllegalArgumentException("An authoritative CRS (EPSG) is required for projected raster: " + path);
            }
        }
        return new GridGeometry(dimension.getncols(), dimension.getnrows(),
                xMin, size, 0, yMax, 0, -size, resolvedEpsg, resolvedProjected, false);
    }

    private static String formatNoData(float value) {
        if (!Float.isFinite(value)) return "-9999";
        int asInt = (int) value;
        return asInt == value ? Integer.toString(asInt) : Float.toString(value);
    }

    @Override public GridGeometry geometry() { return geometry; }
    public String noData() { return formatNoData(noData); }

    @Override public void read(long row, long column, int rows, int columns, float[] values, boolean[] valid)
            throws IOException {
        cancel.check("Legacy raster read");
        if (cache != null) {
            for (int r = 0; r < rows; r++) {
                cancel.check("Legacy raster read");
                long position = ((row + r) * geometry.width + column) * Float.BYTES;
                for (int c = 0; c < columns; ) {
                    int count = Math.min(columns - c, scratch.capacity() / Float.BYTES);
                    scratch.clear();
                    scratch.limit(count * Float.BYTES);
                    while (scratch.hasRemaining()) {
                        int got = cache.read(scratch, position);
                        if (got <= 0) throw new EOFException("Truncated raster spill cache: " + path);
                        position += got;
                    }
                    scratch.flip();
                    for (int i = 0; i < count; i++) put(scratch.getFloat(), values, valid, r * columns + c + i);
                    c += count;
                }
            }
            return;
        }
        if (column != 0 || columns != geometry.width || row < nextRow)
            throw new IOException("Legacy raster requires row order or a seekable cache: " + path);
        for (int r = 0; r < rows; r++) {
            cancel.check("Legacy raster read");
            float[] src = grid.rowValues((int) (row + r));
            int base = r * columns;
            for (int c = 0; c < columns; c++) put(src[c], values, valid, base + c);
        }
        nextRow = row + rows;
    }

    private void put(float value, float[] values, boolean[] valid, int index) {
        values[index] = value;
        valid[index] = Float.isFinite(value) && value != noData;
    }

    private void openCache(Path spill) throws IOException {
        long cells = Math.multiplyExact(geometry.width, geometry.height);
        long bytes = Math.multiplyExact(cells, Float.BYTES);
        if (Files.isSymbolicLink(spill)) throw new IOException("Symlinked raster spill: " + spill);
        if (!Files.isRegularFile(spill) || Files.size(spill) != bytes) {
            Path pending = Files.createTempFile(spill.getParent(), ".grid-", ".part");
            try {
                try (FileChannel file = FileChannel.open(pending, StandardOpenOption.WRITE)) {
                    scratch.clear();
                    int nr = (int) geometry.height;
                    int nc = (int) geometry.width;
                    for (int r = 0; r < nr; r++) {
                        cancel.check("Legacy raster spill cache");
                        float[] src = grid.rowValues(r);
                        for (int c = 0; c < nc; c++) {
                            scratch.putFloat(src[c]);
                            if (!scratch.hasRemaining()) flush(file);
                        }
                    }
                    flush(file);
                    file.force(true);
                }
                FilesEx.atomicMove(pending, spill);
            } finally { Files.deleteIfExists(pending); }
        }
        grid.close();
        grid = null;
        cache = FileChannel.open(spill, StandardOpenOption.READ);
    }

    private void flush(FileChannel channel) throws IOException {
        scratch.flip();
        while (scratch.hasRemaining()) channel.write(scratch);
        scratch.clear();
    }

    @Override public void close() throws IOException {
        try { if (grid != null) grid.close(); }
        finally { if (cache != null) cache.close(); }
    }
}
