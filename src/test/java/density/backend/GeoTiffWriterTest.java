package density.backend;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.Random;

/** TIFF tile payloads and an optional physical offset higher than 4 GiB. */
public final class GeoTiffWriterTest {
    public static void main(String[] args) throws Exception {
        if (args.length == 1) {
            large(Paths.get(args[0]).toAbsolutePath());
            return;
        }
        Path directory = Files.createTempDirectory(Paths.get("build").toAbsolutePath(), "tiff-codecs-");
        GridGeometry geometry = new GridGeometry(259, 133, 129300, 2.8, .15,
                251000, .14, -2.8, 32648, true, true);
        for (GeoTiffWriter.Compression codec : GeoTiffWriter.Compression.values()) {
            Path target = directory.resolve(codec.name().toLowerCase(java.util.Locale.ROOT) + ".tif");
            GeoTiffWriter.Layout layout = new GeoTiffWriter.Layout(geometry, GeoTiffWriter.SampleType.FLOAT32,
                    codec, 1, 128, 64, "-9999", true, java.util.Collections.emptyMap(),
                    codec == GeoTiffWriter.Compression.NONE ? 1 : 3);
            GeoTiffWriter writer = new GeoTiffWriter(target, target.resolveSibling(target.getFileName() + ".idx"), layout, 0);
            try (GeoTiffWriter.BlockEncoder encoder = layout.newEncoder()) {
                for (long block = 0; block < layout.blockCount; block++) {
                    ByteBuffer raw = samples(block, layout.rawBytes(block));
                    writer.append(block, encoder.compress(raw.array()));
                }
            }
            writer.finish();
            try (GeoTiffWindowSource source = new GeoTiffWindowSource(target)) {
                require(geometry.alignedWith(source.geometry()) && source.geometry().pixelIsPoint, "Rotated GeoTIFF CRS and grid");
                for (long block = 0; block < layout.blockCount; block++) {
                    int width = layout.blockColumns(block), height = layout.blockRows(block);
                    float[] values = new float[width * height];
                    boolean[] mask = new boolean[values.length];
                    source.read(layout.blockRow(block), layout.blockColumn(block), height, width, values, mask);
                    ByteBuffer original = samples(block, layout.rawBytes(block));
                    for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
                        int bits = original.getInt((y * layout.blockWidth + x) * Float.BYTES);
                        float expected = Float.intBitsToFloat(bits);
                        require(mask[y * width + x] == (expected != -9999), "TIFF NoData and tile edge");
                        require(Float.floatToRawIntBits(values[y * width + x]) == bits, "TIFF " + codec + " changed sample bits");
                    }
                }
            }
        }
        System.out.println("GeoTiffWriterTest: Deflate, LZW and uncompressed BigTIFF; tiled edges, rotated projected PixelIsPoint at " + directory);
    }

    private static ByteBuffer samples(long block, int bytes) {
        Random random = new Random(block + 77);
        ByteBuffer values = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int cell = 0; cell < bytes / Float.BYTES; cell++) {
            if (cell % 29 == 0) values.putFloat(-9999f);
            else values.putFloat(random.nextFloat());
        }
        return values;
    }

    private static void large(Path path) throws Exception {
        if (Files.exists(path) || !Files.isDirectory(path.getParent())) throw new IllegalArgumentException("Supply a new test file path");
        GridGeometry geometry = new GridGeometry(16384, 65538, -180, .002, 0, 90, 0, -.002, 4326, false, false);
        GeoTiffWriter.Layout layout = new GeoTiffWriter.Layout(geometry, GeoTiffWriter.SampleType.FLOAT32,
                GeoTiffWriter.Compression.NONE, 1, 16384, 256, "-9999", false);
        require(layout.bigTiff, "BigTIFF selected from capacity");
        Path index = path.resolveSibling(path.getFileName() + ".idx");
        GeoTiffWriter writer = new GeoTiffWriter(path, index, layout, 0);
        byte[] zeros = new byte[layout.rawBytes(0)];
        for (long block = 0; block < layout.blockCount - 1; block++) writer.append(block, zeros);
        long last = layout.blockCount - 1;
        ByteBuffer tail = ByteBuffer.allocate(layout.rawBytes(last)).order(ByteOrder.LITTLE_ENDIAN);
        for (int cell = 0; cell < tail.capacity() / Float.BYTES; cell++) tail.putFloat(0.75f);
        writer.append(last, tail.array());
        writer.finish();
        try (GeoTiffWindowSource source = new GeoTiffWindowSource(path, 128L << 20)) {
            require(source.compressedOffset(last) > 0xffffffffL, "Last strip must start beyond 4 GiB");
            float[] value = new float[1];
            boolean[] mask = new boolean[1];
            source.read(geometry.height - 1, geometry.width - 1, 1, 1, value, mask);
            require(mask[0] && value[0] == .75f, "Tail sample beyond 4 GiB");
            System.out.println("BigTIFF physical block offset " + source.compressedOffset(last) + " with file size " + Files.size(path));
        }
    }

    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
