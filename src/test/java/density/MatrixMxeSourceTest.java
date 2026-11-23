package density;

import java.nio.file.*;

/** Native MXE values and the seekable spill used for column windows. */
public final class MatrixMxeSourceTest {
    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory(Paths.get("build").toAbsolutePath(), "matrix-mxe-");
        Path file = directory.resolve("input.mxe");
        Grid grid = new Grid(new GridDimension(70, 10, .125, 5, 9), "source") {
            @Override public float eval(int row, int column) { return row * 9 + column + .25f; }
            @Override public boolean hasData(int row, int column) { return (row + column) % 4 != 0; }
        };
        Utils.visible = false;
        GridWriter.writeGrids(new Grid[] {grid}, new String[] {file.toString()}, false);
        try (MatrixMxeSource reader = new MatrixMxeSource(file, 4326, false, null)) {
            check(reader, 0, 0, 3, 9, grid);
            check(reader, 3, 0, 2, 9, grid);
        }
        Path spill = directory.resolve("values.f32");
        try (MatrixMxeSource reader = new MatrixMxeSource(file, 4326, false, spill)) {
            check(reader, 3, 2, 2, 4, grid);
            check(reader, 0, 1, 5, 2, grid);
        }
        try (MatrixMxeSource reader = new MatrixMxeSource(file, 4326, false, spill)) {
            check(reader, 4, 8, 1, 1, grid);
        }
        System.out.println("MatrixMxeSourceTest: sequential, tiled and reopened MXE samples match");
    }

    private static void check(MatrixMxeSource reader, int row, int column, int rows, int columns, Grid expected)
            throws Exception {
        float[] values = new float[rows * columns];
        boolean[] valid = new boolean[values.length];
        reader.read(row, column, rows, columns, values, valid);
        for (int i = 0; i < values.length; i++) {
            int y = row + i / columns, x = column + i % columns;
            if (valid[i] != expected.hasData(y, x) || (valid[i] && values[i] != expected.eval(y, x)))
                throw new AssertionError("MXE cell differs at " + y + "/" + x);
        }
    }
}
