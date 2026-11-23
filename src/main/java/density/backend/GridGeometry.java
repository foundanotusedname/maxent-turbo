package density.backend;

/** An affine raster grid. Origins are pixel corners, including for PixelIsPoint. */
public final class GridGeometry {
    public final long width, height;
    public final double originX, xScale, xShear, originY, yShear, yScale;
    public final int epsg;
    public final boolean projected, pixelIsPoint;

    public GridGeometry(long width, long height, double originX, double xScale, double xShear,
                        double originY, double yShear, double yScale, int epsg,
                        boolean projected, boolean pixelIsPoint) {
        double determinant = xScale * yScale - xShear * yShear;
        if (width <= 0 || height <= 0 || width > 0xffffffffL || height > 0xffffffffL)
            throw new IllegalArgumentException("Grid dimensions must fit positive TIFF LONG values");
        if (!Double.isFinite(originX) || !Double.isFinite(originY) || !Double.isFinite(determinant) || determinant == 0)
            throw new IllegalArgumentException("Grid must have a finite, invertible affine transform");
        if (epsg < 1024 || epsg >= 32767)
            throw new IllegalArgumentException("EPSG code cannot be represented in a GeoTIFF authority key: " + epsg);
        this.width = width;
        this.height = height;
        this.originX = originX;
        this.xScale = xScale;
        this.xShear = xShear;
        this.originY = originY;
        this.yShear = yShear;
        this.yScale = yScale;
        this.epsg = epsg;
        this.projected = projected;
        this.pixelIsPoint = pixelIsPoint;
    }

    /** Largest corner displacement in reference pixels, across both axes. */
    public double maxPixelOffset(GridGeometry candidate) {
        if (width != candidate.width || height != candidate.height ||
                epsg != candidate.epsg || projected != candidate.projected)
            return Double.POSITIVE_INFINITY;
        double determinant = xScale * yScale - xShear * yShear;
        double result = 0;
        for (long col : new long[] {0, width}) {
            for (long row : new long[] {0, height}) {
                double dx = (candidate.originX - originX) + (candidate.xScale - xScale) * col + (candidate.xShear - xShear) * row;
                double dy = (candidate.originY - originY) + (candidate.yShear - yShear) * col + (candidate.yScale - yScale) * row;
                double cols = (yScale * dx - xShear * dy) / determinant;
                double rows = (xScale * dy - yShear * dx) / determinant;
                result = Math.max(result, Math.max(Math.abs(cols), Math.abs(rows)));
            }
        }
        return result;
    }

    public boolean alignedWith(GridGeometry candidate) {
        return maxPixelOffset(candidate) <= 1e-8;
    }
}
