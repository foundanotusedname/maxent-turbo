package density.backend;

/** Allocates fixed TIFF blocks and a bounded batch of model outputs for a scenario. */
final class StripPlanner {
    private static final long MIB = 1L << 20;
    // Bounds JVM, coordinator, stream buffers and per-job metadata before scheduling arrays.
    private static final long RUNTIME_RESERVE = 112 * MIB;
    private static final long ARRAY_HEADER_RESERVE = 2 * MIB;
    private static final int MIN_TILE = 16;
    private static final int TARGET_BLOCK_ROWS = 256;
    private static final int TARGET_BLOCK_CELLS = 4_000_000;
    private static final int MAX_ARRAY = Integer.MAX_VALUE - 16;

    final int width, height, batchSize, sourceSlots;
    final long estimatedPeakBytes, sourceBytes, bufferBytes;

    private StripPlanner(int width, int height, int batchSize, int sourceSlots, long used, long sourceBytes, long bufferBytes) {
        this.width = width;
        this.height = height;
        this.batchSize = batchSize;
        this.sourceSlots = sourceSlots;
        this.estimatedPeakBytes = used;
        this.sourceBytes = sourceBytes;
        this.bufferBytes = bufferBytes;
    }

    static StripPlanner plan(GridGeometry grid, int memoryMiB, int parallelism, int models,
                             int layers, int members, int products, int bytesPerProductCell,
                             long nativeBuffers, long modelBytes) {
        long budget = memoryMiB * MIB;
        long fixed = Math.addExact(RUNTIME_RESERVE + ARRAY_HEADER_RESERVE,
                Math.addExact(nativeBuffers, modelBytes));
        long singleLayerBytes = 5L * layers;
        // Float32 prediction, optional clamping, valid bits and per-model intersection masks.
        // Raw TIFF buffers and compressed buffers can be live at the same time.
        long perModelCell = 10L * members + 3L * bytesPerProductCell;
        long perModelFixed = 131072L * (1 + products);
        int maxBatch = Math.min(parallelism, models);
        if (fixed < budget) {
            // Keep at least a useful fraction of each worker's batch before cutting rows further.
            for (int batch = maxBatch; batch > 0; batch--) {
                long available = budget - fixed - batch * perModelFixed;
                long bytesPerCell = singleLayerBytes + batch * perModelCell;
                long capacity = available / bytesPerCell;
                long width = grid.width;
                long rows = Math.min(grid.height, capacity / width);
                rows = Math.min(Math.min(rows, TARGET_BLOCK_ROWS), MAX_ARRAY / bytesPerProductCell / width);
                rows = Math.min(rows, Math.max(1L, TARGET_BLOCK_CELLS / width));
                if (rows >= Math.min(grid.height, 8) || (rows > 0 && batch == 1)) {
                    int slots = 1;
                    long chosenPerCell = bytesPerCell;
                    if (parallelism > 1 && rows < grid.height) {
                        long doublePerCell = singleLayerBytes * 2L + batch * perModelCell;
                        long doubleBufs = width * rows * doublePerCell + batch * perModelFixed;
                        if (fixed + doubleBufs <= budget) {
                            slots = 2;
                            chosenPerCell = doublePerCell;
                        }
                    }
                    return result((int) width, (int) rows, batch, slots, fixed, nativeBuffers, chosenPerCell, perModelFixed);
                }
                if (batch == 1 && capacity >= MIN_TILE * MIN_TILE) {
                    long tileWidth = Math.min(Math.min(width - 1, MAX_ARRAY / bytesPerProductCell / MIN_TILE),
                            capacity / MIN_TILE);
                    tileWidth = tileWidth / MIN_TILE * MIN_TILE;
                    if (tileWidth >= MIN_TILE)
                        return result((int) tileWidth, MIN_TILE, batch, 1, fixed, nativeBuffers, bytesPerCell, perModelFixed);
                }
            }
        }
        long minimumWindow = Math.min(grid.width, MIN_TILE * MIN_TILE);
        long minimum = fixed + perModelFixed + minimumWindow * (singleLayerBytes + perModelCell);
        throw new IllegalArgumentException("memoryBudgetMiB leaves no usable TIFF window; approximate minimum "
                + ((minimum + MIB - 1) / MIB) + " MiB");
    }

    private static StripPlanner result(int width, int height, int batch, int sourceSlots, long fixed,
                                       long source, long perCell, long perModelFixed) {
        long buffers = (long) width * height * perCell + batch * perModelFixed;
        return new StripPlanner(width, height, batch, sourceSlots, fixed + buffers, source, buffers);
    }
}
