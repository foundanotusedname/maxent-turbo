package density.backend;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;

/** A mask with different strip geometry must retain the same data block across windows. */
public final class GeoTiffWindowSourceTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Paths.get("build").toAbsolutePath(), "tiff-mask-");
        Path file = root.resolve("masked.tif");
        Path mask = root.resolve("masked.tif.msk");
        GridGeometry grid = new GridGeometry(63, 257, 70, .02, 0, 50, 0, -.02, 4326, false, false);
        GeoTiffWriter.Layout rasterLayout = new GeoTiffWriter.Layout(grid, GeoTiffWriter.SampleType.FLOAT32,
                GeoTiffWriter.Compression.DEFLATE, 1, 16, 16, "-9999", false);
        GeoTiffWriter.Layout maskLayout = new GeoTiffWriter.Layout(grid, GeoTiffWriter.SampleType.UINT8,
                GeoTiffWriter.Compression.DEFLATE, 1, 63, 1, "0", false);
        GeoTiffWriter raster = new GeoTiffWriter(file, root.resolve("raster.idx"), rasterLayout, 0);
        GeoTiffWriter maskWriter = new GeoTiffWriter(mask, root.resolve("mask.idx"), maskLayout, 0);
        try (GeoTiffWriter.BlockEncoder dataEncoder = rasterLayout.newEncoder();
             GeoTiffWriter.BlockEncoder maskEncoder = maskLayout.newEncoder()) {
            ByteBuffer data = ByteBuffer.allocate(rasterLayout.rawBytes(0)).order(ByteOrder.LITTLE_ENDIAN);
            while (data.hasRemaining()) data.putFloat(.25f);
            byte[] row = new byte[63];
            for (int i = 0; i < row.length; i++) row[i] = (byte) (i % 7 == 0 ? 0 : 255);
            byte[] dataBlock = dataEncoder.compress(data.array()), maskBlock = maskEncoder.compress(row);
            for (long i = 0; i < rasterLayout.blockCount; i++) raster.append(i, dataBlock);
            for (long i = 0; i < maskLayout.blockCount; i++) maskWriter.append(i, maskBlock);
        }
        raster.finish();
        maskWriter.finish();
        long budget;
        try (GeoTiffWindowSource source = new GeoTiffWindowSource(file)) {
            budget = source.minimumReadBytes() + source.nativeBandBytes(0, 31);
        }
        try (GeoTiffWindowSource source = new GeoTiffWindowSource(file, budget)) {
            float[] values = new float[63 * 97];
            boolean[] valid = new boolean[values.length];
            for (int row = 0; row < 257; row += 97) {
                int count = Math.min(97, 257 - row);
                source.read(row, 0, count, 63, values, valid);
                for (int i = 0; i < count * 63; i++) {
                    if (valid[i] != (i % 63 % 7 != 0) || values[i] != .25f)
                        throw new AssertionError("External mask mismatch at row " + row + " cell " + i);
                }
            }
            if (source.decodedBlocks() != source.nativeBlocks()) throw new AssertionError("Re-read a data or mask block");
        }
        System.out.println("GeoTiffWindowSourceTest: separate tiled data and strip mask decoded once");
    }
}
