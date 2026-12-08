package density.backend;

import density.MatrixKernel;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.RecursiveAction;

/** Evaluates a species against one shared window and encodes requested statistics. */
final class MatrixModel {
    final MatrixRequest.Model model;
    private final MatrixRequest request;
    private final MatrixRequest.Scenario scenario;
    private final MatrixKernel[] kernels;
    private final String[][] variables;
    private final List<List<String>> dependencies;
    private final boolean prior;
    private final boolean predictionMean, predictionStd, clampMean, clampStd;
    private final int suitablePixel;

    MatrixModel(MatrixRequest.Model model, MatrixRequest request, MatrixRequest.Scenario scenario,
                boolean prior, Map<String,MatrixKernel> parsed) throws IOException {
        this.model = model;
        this.request = request;
        this.scenario = scenario;
        this.prior = prior;
        kernels = new MatrixKernel[model.members.size()];
        variables = new String[kernels.length][];
        dependencies = new ArrayList<List<String>>(kernels.length);
        String options = Json.stringify(model.options);
        for (int i = 0; i < kernels.length; i++) {
            ModelArchive.Member member = model.members.get(i);
            String key = member.lambdas().toString() + '\n' + options;
            MatrixKernel kernel = parsed.get(key);
            if (kernel == null) {
                kernel = MatrixKernel.open(member.lambdas(), model.options, prior);
                parsed.put(key, kernel);
            }
            kernels[i] = kernel;
            variables[i] = kernel.variableNames();
            if (!new TreeSet<String>(Arrays.asList(variables[i])).equals(new TreeSet<String>(member.variables())))
                throw new IOException("Kernel variable list differs from model archive: " + model.id + "/" + member.id());
            List<String> required = new ArrayList<String>(Arrays.asList(variables[i]));
            if (prior) required.add(MatrixRequest.PRIOR);
            Collections.sort(required);
            dependencies.add(required);
        }
        predictionMean = needs(false, MatrixRequest.Statistic.MEAN) || needs(false, MatrixRequest.Statistic.STD);
        predictionStd = needs(false, MatrixRequest.Statistic.STD);
        clampMean = needs(true, MatrixRequest.Statistic.MEAN) || needs(true, MatrixRequest.Statistic.STD);
        clampStd = needs(true, MatrixRequest.Statistic.STD);
        suitablePixel = request.profile == PipelineProductProfile.LEGACY ? 10000 : 1;
    }

    private boolean needs(boolean clamping, MatrixRequest.Statistic statistic) {
        for (MatrixRequest.Product product : scenario.products)
            if ((product.kind == MatrixRequest.Kind.CLAMPING) == clamping && product.statistic == statistic) return true;
        return false;
    }

    Binding bind(SharedScenarioSource source, Map<List<String>,boolean[]> masks, int cells) {
        return bind(source, 0, masks, cells, null);
    }

    Binding bind(SharedScenarioSource source, int slot, Map<List<String>,boolean[]> masks, int cells, MatrixScheduler scheduler) {
        float[][][] values = new float[kernels.length][][];
        boolean[][] valid = new boolean[kernels.length][];
        for (int m = 0; m < kernels.length; m++) {
            values[m] = new float[variables[m].length][];
            for (int v = 0; v < variables[m].length; v++) values[m][v] = source.values(variables[m][v], slot);
            valid[m] = masks.computeIfAbsent(dependencies.get(m), names -> intersect(source, slot, names, cells, scheduler));
        }
        return new Binding(values, valid, prior ? source.values(MatrixRequest.PRIOR, slot) : null);
    }

    private static boolean[] intersect(SharedScenarioSource source, int slot, List<String> names, int cells, MatrixScheduler scheduler) {
        boolean[] first = source.valid(names.get(0), slot);
        if (names.size() == 1) return first;
        final boolean[][] layers = new boolean[names.size()][];
        for (int layer = 0; layer < names.size(); layer++) layers[layer] = source.valid(names.get(layer), slot);
        final boolean[] mask = new boolean[cells];
        if (scheduler != null && scheduler.predictionThreads() > 1 && cells >= 65536) {
            scheduler.intersectMask(layers, mask, cells);
            return mask;
        }
        System.arraycopy(first, 0, mask, 0, cells);
        for (int layer = 1; layer < layers.length; layer++) {
            boolean[] valid = layers[layer];
            for (int i = 0; i < cells; i++) mask[i] &= valid[i];
        }
        return mask;
    }

    static final class Binding {
        final float[][][] values;
        final boolean[][] valid;
        final float[] prior;

        Binding(float[][][] values, boolean[][] valid, float[] prior) {
            this.values = values;
            this.valid = valid;
            this.prior = prior;
        }
    }

    byte[][] evaluate(Binding input, GeoTiffWriter.Layout[] layouts, long block, int rowTasks,
                      LegacyProjectionSummary summary, long[] suitableCells) {
        return evaluate(input, layouts, block, rowTasks, summary, suitableCells, CancellationMonitor.none());
    }

    byte[][] evaluate(Binding input, GeoTiffWriter.Layout[] layouts, long block, int rowTasks,
                      LegacyProjectionSummary summary, long[] suitableCells, CancellationMonitor cancel) {
        CancellationMonitor monitor = cancel != null ? cancel : CancellationMonitor.none();
        monitor.check("Matrix projection");
        int rows = layouts[0].blockRows(block), columns = layouts[0].blockColumns(block);
        int cells = Math.multiplyExact(rows, columns);
        long row = layouts[0].blockRow(block), column = layouts[0].blockColumn(block);
        float[][] values = new float[kernels.length][cells];
        float[][] clamping = scenario.clamp ? new float[kernels.length][cells] : null;
        boolean[][] valid = new boolean[kernels.length][cells];
        byte[][] products = new byte[layouts.length][];
        int[] noData = new int[layouts.length];
        for (int p = 0; p < layouts.length; p++) {
            products[p] = new byte[layouts[p].rawBytes(block)];
            noData[p] = layouts[p].sampleType == GeoTiffWriter.SampleType.FLOAT32
                    ? Float.floatToRawIntBits(Float.parseFloat(layouts[p].noData)) : Integer.parseInt(layouts[p].noData);
        }
        if (rowTasks <= 1 || rows <= 1) {
            evaluateRows(input, row, column, rows, columns, 0, values, clamping, valid, monitor);
            encodeRows(layouts, 0, rows, columns, values, clamping, valid, products, noData, suitableCells, monitor);
        } else {
            int chunks = Math.min(rowTasks, rows);
            long[][] counts = suitableCells == null ? null : new long[chunks][layouts.length];
            List<RecursiveAction> actions = new ArrayList<RecursiveAction>(chunks);
            for (int i = 0; i < chunks; i++) {
                int first = rows * i / chunks;
                int count = rows * (i + 1) / chunks - first;
                long[] chunkCounts = counts == null ? null : counts[i];
                actions.add(new RecursiveAction() {
                    @Override protected void compute() {
                        evaluateRows(input, row + first, column, count, columns, first * columns, values, clamping, valid, monitor);
                        encodeRows(layouts, first, count, columns, values, clamping, valid, products, noData, chunkCounts, monitor);
                    }
                });
            }
            ForkJoinTask.invokeAll(actions);
            if (counts != null) for (long[] chunk : counts)
                for (int p = 0; p < chunk.length; p++) suitableCells[p] += chunk[p];
        }
        if (summary != null) summary.add(layouts[0].geometry, row, rows, columns, layouts[0].blockWidth,
                products[scenario.summaryProduct], clamping, valid);
        return products;
    }

    private void evaluateRows(Binding input, long row, long column, int rows, int columns, int offset,
                              float[][] values, float[][] clamping, boolean[][] valid, CancellationMonitor monitor) {
        for (int m = 0; m < kernels.length; m++) {
            monitor.check("Matrix projection");
            kernels[m].newWorker().evaluate(input.values[m], input.valid[m], input.prior, row, column, rows, columns,
                    offset, values[m], clamping == null ? null : clamping[m], valid[m], offset);
            if (request.profile == PipelineProductProfile.LEGACY) {
                for (int i = offset, end = offset + rows * columns; i < end; i++) {
                    if (valid[m][i]) {
                        values[m][i] = request.profile.prediction(values[m][i]);
                        if (clamping != null) clamping[m][i] = request.profile.prediction(clamping[m][i]);
                    }
                }
            }
        }
    }

    private void encodeRows(GeoTiffWriter.Layout[] layouts, int first, int rows, int columns, float[][] values,
                            float[][] clamping, boolean[][] valid, byte[][] output, int[] noData, long[] suitableCells,
                            CancellationMonitor monitor) {
        monitor.check("Matrix projection");
        for (int row = first; row < first + rows; row++) {
            int source = row * columns;
            int target = row * layouts[0].blockWidth;
            for (int column = 0; column < columns; column++) {
                int cell = source + column;
                float mean = predictionMean ? PipelineProductProfile.mean(values, valid, cell) : Float.NaN;
                float std = predictionStd ? PipelineProductProfile.std(values, valid, cell, mean) : Float.NaN;
                float cMean = clampMean ? PipelineProductProfile.mean(clamping, valid, cell) : Float.NaN;
                float cStd = clampStd ? PipelineProductProfile.std(clamping, valid, cell, cMean) : Float.NaN;
                for (int p = 0; p < output.length; p++) {
                    int globalIdx = scenario.productIndices[p];
                    MatrixRequest.Product product = scenario.products.get(p);
                    boolean clamp = product.kind == MatrixRequest.Kind.CLAMPING;
                    int member = model.productMembers[globalIdx];
                    float value;
                    if (member >= 0) value = valid[member][cell] ? (clamp ? clamping : values)[member][cell] : Float.NaN;
                    else if (product.statistic == MatrixRequest.Statistic.STD) value = clamp ? cStd : std;
                    else value = clamp ? cMean : mean;
                    int bits = encode(value, product.kind, model.thresholds[globalIdx], noData[p]);
                    put(output[p], target + column, layouts[p].sampleType.bytes, bits);
                    if (suitableCells != null && bits == suitablePixel && product.kind == MatrixRequest.Kind.BINARY)
                        suitableCells[p]++;
                }
            }
        }
    }

    private int encode(float value, MatrixRequest.Kind kind, double threshold, int noData) {
        if (!Float.isFinite(value)) return noData;
        if (kind == MatrixRequest.Kind.BINARY)
            return request.profile.suitable(value, threshold) ? suitablePixel : 0;
        if (request.profile == PipelineProductProfile.LEGACY) return PipelineProductProfile.scaledUInt16(value);
        if (value == Float.intBitsToFloat(noData)) throw new IllegalArgumentException("Valid Float32 prediction equals the NoData marker for " + model.id);
        return Float.floatToRawIntBits(value);
    }

    private static void put(byte[] buffer, int cell, int bytes, int bits) {
        int pos = cell * bytes;
        buffer[pos] = (byte) bits;
        if (bytes > 1) buffer[pos + 1] = (byte) (bits >>> 8);
        if (bytes > 2) {
            buffer[pos + 2] = (byte) (bits >>> 16);
            buffer[pos + 3] = (byte) (bits >>> 24);
        }
    }
}
