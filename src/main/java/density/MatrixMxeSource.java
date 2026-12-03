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

/** Reads MXE in row order, with a spill file for column tiles. */
public final class MatrixMxeSource implements RasterWindowSource {
    private final Path path;
    private final GridGeometry geometry;
    private final int noData, type;
    private final CancellationMonitor cancel;
    private ObjectInputStream input;
    private FileChannel cache;
    private long nextCell;
    private final ByteBuffer scratch = ByteBuffer.allocate(65536).order(ByteOrder.LITTLE_ENDIAN);

    public MatrixMxeSource(Path path, int epsg, boolean projected, Path spill) throws IOException {
        this(path, epsg, projected, spill, CancellationMonitor.none());
    }

    public MatrixMxeSource(Path path, int epsg, boolean projected, Path spill, CancellationMonitor cancel) throws IOException {
        this.path = path;
        this.cancel = cancel != null ? cancel : CancellationMonitor.none();
        if (epsg <= 0) throw new IllegalArgumentException("An authoritative CRS is required for MXE: " + path);
        this.cancel.check("MXE open");
        input = LazyGrid.openMxe(Files.newInputStream(path));
        try {
            GridDimension dimension = new GridDimension(input);
            noData = input.readInt();
            type = input.readInt();
            if (type < Grid.SHORT || type > Grid.UBYTE) throw new IOException("Unknown MXE cell type: " + path);
            double size = dimension.getcellsize();
            if (size <= 0) throw new IOException("Invalid MXE cell size: " + path);
            geometry = new GridGeometry(dimension.getncols(), dimension.getnrows(),
                    dimension.getxllcorner(), size, 0, dimension.getyllcorner() + size * dimension.getnrows(),
                    0, -size, epsg, projected, false);
            if (spill != null) openCache(spill);
        } catch (IOException | RuntimeException failure) {
            try { close(); } catch (IOException closing) { failure.addSuppressed(closing); }
            throw failure;
        }
    }

    @Override public GridGeometry geometry() { return geometry; }
    public String noData() { return Integer.toString(noData); }

    @Override public void read(long row, long column, int rows, int columns, float[] values, boolean[] valid)
            throws IOException {
        cancel.check("MXE read");
        if (cache != null) {
            for (int r = 0; r < rows; r++) {
                cancel.check("MXE read");
                long position = ((row + r) * geometry.width + column) * Float.BYTES;
                for (int c = 0; c < columns; ) {
                    int count = Math.min(columns - c, scratch.capacity() / Float.BYTES);
                    scratch.clear();
                    scratch.limit(count * Float.BYTES);
                    while (scratch.hasRemaining()) {
                        int got = cache.read(scratch, position);
                        if (got <= 0) throw new EOFException("Truncated MXE cache: " + path);
                        position += got;
                    }
                    scratch.flip();
                    for (int i = 0; i < count; i++) put(scratch.getFloat(), values, valid, r * columns + c + i);
                    c += count;
                }
            }
            return;
        }
        long start = row * geometry.width;
        if (column != 0 || columns != geometry.width || start < nextCell)
            throw new IOException("MXE requires row order or a seekable cache: " + path);
        while (nextCell < start) {
            if ((nextCell & 8191L) == 0L) cancel.check("MXE read");
            sample();
            nextCell++;
        }
        int cells = Math.multiplyExact(rows, columns);
        for (int i = 0; i < cells; i++) {
            if ((i & 8191) == 0) cancel.check("MXE read");
            put(sample(), values, valid, i);
        }
        nextCell += cells;
        if (nextCell == geometry.width * geometry.height && input.read() != -1)
            throw new IOException("Unexpected MXE trailing data: " + path);
    }

    private void put(float value, float[] values, boolean[] valid, int index) {
        values[index] = value;
        valid[index] = Float.isFinite(value) && value != (float) noData;
    }

    private float sample() throws IOException {
        switch (type) {
        case Grid.SHORT: return input.readShort();
        case Grid.FLOAT: return input.readFloat();
        case Grid.BYTE: return input.readByte();
        case Grid.INT: return input.readInt();
        case Grid.DOUBLE: return (float) input.readDouble();
        case Grid.UBYTE: return input.readUnsignedByte();
        default: throw new AssertionError(type);
        }
    }

    private void openCache(Path spill) throws IOException {
        long cells = Math.multiplyExact(geometry.width, geometry.height);
        long bytes = Math.multiplyExact(cells, Float.BYTES);
        if (Files.isSymbolicLink(spill)) throw new IOException("Symlinked MXE spill: " + spill);
        if (!Files.isRegularFile(spill) || Files.size(spill) != bytes) {
            Path pending = Files.createTempFile(spill.getParent(), ".mxe-", ".part");
            try {
                try (FileChannel file = FileChannel.open(pending, StandardOpenOption.WRITE)) {
                    scratch.clear();
                    for (long i = 0; i < cells; i++) {
                        if ((i & 8191L) == 0L) cancel.check("MXE spill cache");
                        scratch.putFloat(sample());
                        if (!scratch.hasRemaining()) flush(file);
                    }
                    flush(file);
                    if (input.read() != -1) throw new IOException("Unexpected MXE trailing data: " + path);
                    file.force(true);
                }
                FilesEx.atomicMove(pending, spill);
            } finally { Files.deleteIfExists(pending); }
        }
        input.close();
        input = null;
        cache = FileChannel.open(spill, StandardOpenOption.READ);
    }

    private void flush(FileChannel channel) throws IOException {
        scratch.flip();
        while (scratch.hasRemaining()) channel.write(scratch);
        scratch.clear();
    }

    @Override public void close() throws IOException {
        try { if (input != null) input.close(); }
        finally { if (cache != null) cache.close(); }
    }
}
