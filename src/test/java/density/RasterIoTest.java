package density;

import java.io.File;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.GZIPInputStream;

/** Dependency-free regression tests; --compatibility also runs against maxent.jar. */
public final class RasterIoTest {
    private static final int[] TYPES = {
        Grid.FLOAT, Grid.DOUBLE, Grid.INT, Grid.SHORT, Grid.BYTE, Grid.UBYTE
    };
    private static final String[] FORMATS = { "grd", "bil", "mxe" };
    private static final GridDimension DIM = new GridDimension(12.5, -4.0, 0.5, 2, 4);
    private static int checks;

    public static void main(String[] args) throws Exception {
        boolean compatibilityOnly = args.length != 0 && "--compatibility".equals(args[0]);
        Utils.interrupt = false;
        Path directory = Files.createTempDirectory("maxent-raster-io-");
        try {
            testBinaryCompatibility(directory);
            testLazyGridNativeTypes(directory);
            testLazyGridBufferBoundaries(directory);
            testSequentialLazyGridOutput(directory);
            testEmptyGridRange(directory);
            if (!compatibilityOnly) testSingleEvaluation(directory);
            System.out.println("RasterIoTest: " + checks + " checks passed"
                    + (compatibilityOnly ? " (compatibility only)" : ""));
        } finally {
            File[] files = directory.toFile().listFiles();
            if (files != null) for (File file : files) {
                // The legacy BIL header reader keeps its FileReader open on Windows.
                try { Files.delete(file.toPath()); } catch (IOException lockedHeader) { file.deleteOnExit(); }
            }
            try { Files.delete(directory); } catch (IOException lockedHeader) { directory.toFile().deleteOnExit(); }
        }
    }

    private static void testBinaryCompatibility(Path directory) throws Exception {
        for (int type : TYPES) for (String format : FORMATS) {
            double[] values = values(type);
            Counts counts = new Counts();
            Grid grid = countedGrid(type, values, counts);
            Path file = directory.resolve("typed-" + type + "." + format);
            GridWriter writer = new GridWriter(grid, file.toString());
            writer.writeAll();
            byte[] expected = encoded(values, type, !"mxe".equals(format), 4, nodata(type));
            byte[] actual;
            if ("mxe".equals(format)) {
                ObjectInputStream input = new ObjectInputStream(new GZIPInputStream(Files.newInputStream(file)));
                try {
                    GridDimension dimension = new GridDimension(input);
                    check(dimension.nrows == 2 && dimension.ncols == 4, "MXE dimensions");
                    check(input.readInt() == nodata(type), "MXE NODATA");
                    check(input.readInt() == type, "MXE native type");
                    actual = new byte[expected.length];
                    input.readFully(actual);
                    check(input.read() == -1, "MXE has no extra cells");
                } finally {
                    input.close();
                }
            } else {
                actual = Files.readAllBytes(directory.resolve("typed-" + type
                        + ("bil".equals(format) ? ".bil" : ".gri")));
            }
            check(Arrays.equals(expected, actual), "exact binary values for type " + type + " / " + format);
            double min = 0, max = 0;
            boolean started = false;
            for (int i = 0; i < values.length; i++) if (i != 4) {
                double rounded = (float) values[i];
                if (!started || rounded < min) min = rounded;
                if (!started || rounded > max) max = rounded;
                started = true;
            }
            check(Double.doubleToLongBits(writer.minWritten) == Double.doubleToLongBits(min),
                    "float-rounded minimum for " + type + " / " + format);
            check(Double.doubleToLongBits(writer.maxWritten) == Double.doubleToLongBits(max),
                    "float-rounded maximum for " + type + " / " + format);
            if ("grd".equals(format)) {
                String header = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                check(header.contains("MinValue=" + min), "GRD minimum header");
                check(header.contains("MaxValue=" + max), "GRD maximum header");
                check(header.contains("NoDataValue=" + (type == Grid.UBYTE ? -1 : nodata(type))),
                        "DIVA NODATA header");
                check(header.contains("DataType=" + grid.getGrdTypeName()), "GRD type header");
            } else if ("bil".equals(format)) {
                String header = new String(Files.readAllBytes(directory.resolve("typed-" + type + ".hdr")),
                        StandardCharsets.UTF_8);
                check(header.contains("NBITS         " + grid.getNbits()), "BIL bit depth header");
                check(header.contains("NODATA        " + (type == Grid.UBYTE ? -1 : nodata(type))),
                        "BIL NODATA header");
            }
        }
    }

    private static void testSingleEvaluation(Path directory) throws Exception {
        for (int type : TYPES) for (String format : FORMATS) {
            Counts counts = new Counts();
            GridWriter writer = new GridWriter(countedGrid(type, values(type), counts),
                    directory.resolve("counted-" + type + "." + format).toString());
            writer.writeAll();
            check(counts.evaluations == 7, "one native evaluation per valid pixel for type "
                    + type + " / " + format + ": expected 7, got " + counts.evaluations);
            check(counts.presenceChecks == 8, "one hasData call per pixel for type "
                    + type + " / " + format + ": got " + counts.presenceChecks);
        }
    }

    private static void testLazyGridNativeTypes(Path directory) throws Exception {
        for (int type : TYPES) {
            double[] values = values(type);
            values[4] = nodata(type);
            Path input = directory.resolve("lazy-" + type + ".grd");
            writeGrd(input, type, 2, 4, nodata(type), encoded(values, type, true, false, -1, nodata(type)), false);
            verifyLazy(input, legacyInputValues(type, values), 4, nodata(type), true);
            verifyLazy(directory.resolve("typed-" + type + ".mxe"), values, 4, nodata(type), true);
            if (type != Grid.UBYTE) {
                input = directory.resolve("lazy-" + type + ".bil");
                // BIL BYTE inputs use eight signed bits; GRD writer's short promotion is separate.
                writeGrd(input, type, 2, 4, nodata(type), encoded(values, type, true, false, -1, nodata(type)), true);
                verifyLazy(input, legacyInputValues(type, values), 4, nodata(type), true);
            }
        }
        for (int type : new int[] { Grid.FLOAT, Grid.DOUBLE }) {
            double nodata = -3.4028234663852886E38;
            double[] values = { Double.NaN, nodata, -0.0, Double.POSITIVE_INFINITY,
                    1.25, Double.NEGATIVE_INFINITY, 2.5, 3.75 };
            Path input = directory.resolve("nan-" + type + ".grd");
            writeGrd(input, type, 2, 4, nodata, encoded(values, type, true, -1, nodata), false);
            verifyLazy(input, values, 4, nodata, true);
        }
    }

    private static void testLazyGridBufferBoundaries(Path directory) throws Exception {
        int columns = 17003;
        double[] values = new double[columns * 3];
        for (int i = 0; i < values.length; i++) values[i] = i % 101 == 0 ? -9999 : (float) (i * 0.125 - 3000);
        for (String suffix : new String[] { "grd", "bil" }) {
            Path input = directory.resolve("boundary." + suffix);
            writeGrd(input, Grid.FLOAT, 3, columns, -9999,
                    encoded(values, Grid.FLOAT, true, -1, -9999), "bil".equals(suffix));
            verifyLazy(input, values, columns, -9999, false);
            LazyGrid lazy = new LazyGrid(input.toString());
            try {
                new GridWriter(lazy, directory.resolve("boundary-output." + suffix).toString()).writeAll();
            } finally {
                lazy.close();
            }
            Path output = directory.resolve("boundary-output." + ("bil".equals(suffix) ? "bil" : "gri"));
            check(Arrays.equals(encoded(values, Grid.FLOAT, true, -1, -9999), Files.readAllBytes(output)),
                    "binary output crossing multiple buffer boundaries for " + suffix);
        }
        final int mxeColumns=columns;
        final double[] mxeValues=values;
        Path mxe=directory.resolve("boundary.mxe");
        Grid grid=new Grid(new GridDimension(12.5,-4,0.5,3,columns),"boundary") {
            public boolean hasData(int r,int c) { return mxeValues[r*mxeColumns+c]!=-9999; }
            public float eval(int r,int c) { return (float)mxeValues[r*mxeColumns+c]; }
        };
        new GridWriter(grid,mxe.toString()).writeAll();
        verifyLazy(mxe,values,columns,-9999,true);
        LazyGrid lazy=new LazyGrid(mxe.toString());
        Path copied=directory.resolve("boundary-output.mxe");
        try { new GridWriter(lazy,copied.toString()).writeAll(); }
        finally { lazy.close(); }
        check(Arrays.equals(Files.readAllBytes(mxe),Files.readAllBytes(copied)),
                "MXE cross-buffer roundtrip retains complete compressed bytes");
    }

    private static void testSequentialLazyGridOutput(Path directory) throws Exception {
        double[] values = { 1.25, 2.5, -9999, 3.75, -9999, 5, 6.25, 7.5 };
        Path input = directory.resolve("sequential.grd");
        byte[] expected = encoded(values, Grid.FLOAT, true, -1, -9999);
        writeGrd(input, Grid.FLOAT, 2, 4, -9999, expected, false);
        LazyGrid lazy = new LazyGrid(input.toString());
        try {
            new GridWriter(lazy, directory.resolve("sequential-output.grd").toString()).writeAll();
        } finally {
            lazy.close();
        }
        check(Arrays.equals(expected, Files.readAllBytes(directory.resolve("sequential-output.gri"))),
                "sequential LazyGrid is safe as writer input");
    }

    private static void testEmptyGridRange(Path directory) throws Exception {
        Grid grid = new Grid(DIM, "empty") {
            public boolean hasData(int r, int c) { return false; }
            public float eval(int r, int c) { throw new AssertionError("evaluated NODATA"); }
        };
        GridWriter writer = new GridWriter(grid, directory.resolve("empty.grd").toString());
        writer.writeAll();
        check(writer.minWritten == 0 && writer.maxWritten == 0 && !writer.started, "empty grid range stays zero");
    }

    private static void verifyLazy(Path input, double[] expected, int columns, double nodata,
            boolean checkPastRow) throws Exception {
        LazyGrid lazy = new LazyGrid(input.toString());
        try {
            for (int i = 0; i < expected.length; i++) {
                float value = (float) expected[i];
                if (Float.isNaN(value)) value = (float) nodata;
                int r = i / columns, c = i % columns;
                check(lazy.hasData(r, c) == (value != (float) nodata), "LazyGrid presence at " + i + " in " + input);
                check(Float.floatToIntBits(lazy.eval(r, c)) == Float.floatToIntBits(value),
                        "LazyGrid value at " + i + " in " + input + ": expected " + value + ", got " + lazy.eval(r, c));
                check(Float.floatToIntBits(lazy.eval(r, c)) == Float.floatToIntBits(value), "same-row re-read");
            }
            if (checkPastRow) {
                boolean rejected = false;
                try { lazy.eval(0, 0); } catch (RuntimeException expectedFailure) { rejected = true; }
                check(rejected, "backward row access is rejected");
            }
        } finally {
            lazy.close();
        }
    }

    private static void writeGrd(Path path, int type, int rows, int columns, double nodata,
            byte[] bytes, boolean bil) throws IOException {
        String filename = path.toString();
        String root = filename.substring(0, filename.lastIndexOf('.'));
        String header;
        if (bil) {
            int bits = type == Grid.BYTE || type == Grid.UBYTE ? 8 : Grid.nbits[type];
            header = "BYTEORDER I\nLAYOUT BIL\nNROWS " + rows + "\nNCOLS " + columns
                    + "\nNBANDS 1\nNBITS " + bits + "\nNODATA " + nodata
                    + "\nULXMAP 0.5\nULYMAP " + (rows - 0.5) + "\nXDIM 1\nYDIM 1\n"
                    + (type == Grid.FLOAT || type == Grid.DOUBLE ? "PIXELTYPE FLOAT\n" : "");
        } else {
            header = "[GeoReference]\nColumns=" + columns + "\nRows=" + rows
                    + "\nMinX=0\nMinY=0\nMaxX=" + columns + "\nMaxY=" + rows
                    + "\n[Data]\nDataType=" + Grid.typeName[type] + "\nNoDataValue=" + nodata
                    + "\n[General]\nTitle=fixture\n";
        }
        Files.write(new File(root + (bil ? ".hdr" : ".grd")).toPath(), header.getBytes(StandardCharsets.UTF_8));
        Files.write(new File(root + (bil ? ".bil" : ".gri")).toPath(), bytes);
    }

    private static byte[] encoded(double[] values, int type, boolean grd, int missing, double nodata) {
        return encoded(values, type, grd, grd, missing, nodata);
    }

    private static byte[] encoded(double[] values, int type, boolean littleEndian,
            boolean promotedBytes, int missing, double nodata) {
        int bytesPerValue = type == Grid.DOUBLE ? 8 : type == Grid.FLOAT || type == Grid.INT ? 4
                : type == Grid.SHORT || promotedBytes ? 2 : 1;
        ByteBuffer bytes = ByteBuffer.allocate(values.length * bytesPerValue).order(littleEndian
                ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        for (int i = 0; i < values.length; i++) {
            double value = i == missing ? (promotedBytes && type == Grid.UBYTE ? -1 : nodata) : values[i];
            if (type == Grid.DOUBLE) bytes.putLong(Double.doubleToLongBits(value));
            else if (type == Grid.FLOAT) bytes.putInt(Float.floatToIntBits((float) value));
            else if (type == Grid.INT) bytes.putInt((int) value);
            else if (bytesPerValue == 2) bytes.putShort((short) value);
            else bytes.put((byte) value);
        }
        return bytes.array();
    }

    private static int nodata(int type) {
        return type == Grid.BYTE ? -128 : type == Grid.UBYTE ? 255 : type == Grid.SHORT ? -32768 : -9999;
    }

    private static double[] legacyInputValues(int type, double[] values) {
        if (type != Grid.SHORT) return values;
        double[] result = values.clone();
        // Preserve the oracle's readShort precedence bug; this optimization does not fix it.
        for (int i = 0; i < result.length; i++) result[i] = ((int) result[i]) & 255;
        return result;
    }

    private static double[] values(int type) {
        if (type == Grid.BYTE) return new double[] { -127, -1, 0, 127, -128, 42, -100, 1 };
        if (type == Grid.UBYTE) return new double[] { 0, 127, 128, 254, 255, 1, 253, 42 };
        if (type == Grid.SHORT) return new double[] { -32767, -1, 0, 32767, -32768, 42, -100, 1 };
        if (type == Grid.INT) return new double[] { Integer.MIN_VALUE, 16777217, Integer.MAX_VALUE,
                -16777217, -9999, 42, 0, 1 };
        if (type == Grid.DOUBLE) return new double[] { -Math.PI, 1.0000000000000002, Double.MIN_VALUE,
                16777217, -9999, 42, -0.0, 1 };
        return new double[] { -123.5, (float) (1.0 / 3), Float.MIN_VALUE, 100.25, -9999, 42, -0.0, 1 };
    }

    private static Grid countedGrid(int type, final double[] values, final Counts counts) {
        Grid grid;
        switch (type) {
        case Grid.DOUBLE: grid = new GridDouble(DIM, "double") {
            public boolean hasData(int r, int c) { return counts.hasData(r, c); }
            public double evalDouble(int r, int c) { return counts.value(values, r, c); }
        }; break;
        case Grid.INT: grid = new GridInt(DIM, "int") {
            public boolean hasData(int r, int c) { return counts.hasData(r, c); }
            public int evalInt(int r, int c) { return (int) counts.value(values, r, c); }
        }; break;
        case Grid.SHORT: grid = new GridShort(DIM, "short") {
            public boolean hasData(int r, int c) { return counts.hasData(r, c); }
            public short evalShort(int r, int c) { return (short) counts.value(values, r, c); }
        }; break;
        case Grid.BYTE: grid = new GridByte(DIM, "byte") {
            public boolean hasData(int r, int c) { return counts.hasData(r, c); }
            public byte evalByte(int r, int c) { return (byte) counts.value(values, r, c); }
        }; break;
        case Grid.UBYTE: grid = new GridUbyte(DIM, "ubyte") {
            public boolean hasData(int r, int c) { return counts.hasData(r, c); }
            public short evalUbyte(int r, int c) { return (short) counts.value(values, r, c); }
        }; break;
        default: grid = new Grid(DIM, "float") {
            public boolean hasData(int r, int c) { return counts.hasData(r, c); }
            public float eval(int r, int c) { return (float) counts.value(values, r, c); }
        };
        }
        grid.setNODATA_value(nodata(type));
        return grid;
    }

    private static final class Counts {
        int evaluations, presenceChecks;
        boolean hasData(int row, int column) { presenceChecks++; return row * 4 + column != 4; }
        double value(double[] values, int row, int column) {
            int index = row * 4 + column;
            if (index == 4) throw new AssertionError("evaluated NODATA");
            evaluations++;
            return values[index];
        }
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }
}
