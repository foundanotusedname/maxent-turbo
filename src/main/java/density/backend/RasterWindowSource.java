package density.backend;

import java.io.Closeable;
import java.io.IOException;

/** Reads numeric cells and validity in row-major order into caller-owned arrays. */
public interface RasterWindowSource extends Closeable {
    GridGeometry geometry();

    /** A null values array requests validity alone. */
    void read(long row, long column, int rows, int columns, float[] values, boolean[] valid) throws IOException;
}
