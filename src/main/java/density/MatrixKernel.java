package density;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** A parsed MaxEnt model with caller-owned buffers for concurrent raster prediction. */
public final class MatrixKernel {
    private static final GridDimension PLACEHOLDER_DIMENSION = new GridDimension(0, 0, 1, 1, 1);
    private final PredictionKernel kernel;

    private MatrixKernel(PredictionKernel kernel) {
        this.kernel = kernel;
    }

    public static MatrixKernel open(Path lambdas, Map<String,Object> options, boolean hasPrior)
            throws IOException {
        if (!Files.isRegularFile(lambdas)) throw new IOException("Missing model weights: " + lambdas);
        Params params = new Params();
        for (Map.Entry<String,Object> option : options.entrySet())
            params.setValue(option.getKey(), String.valueOf(option.getValue()));

        Project project = new Project(params) {
            @Override Grid newGrid(String name) { return placeholder(name); }
        };
        project.bufferFeatures = true;
        if (hasPrior) project.priorDistribution = placeholder("prior");
        Grid[] grids = project.projectGridForFile(lambdas.toString(), null, false);
        if (grids == null) throw new IOException("Model parsing interrupted: " + lambdas);
        return new MatrixKernel((PredictionKernel) grids[0]);
    }

    private static Grid placeholder(String name) {
        return new Grid(PLACEHOLDER_DIMENSION, name) {
            @Override public boolean hasData(int row, int col) { return true; }
            @Override public float eval(int row, int col) {
                throw new IllegalStateException("Matrix projection requires a raster buffer for " + name);
            }
        };
    }

    public String[] variableNames() { return kernel.variableNames(); }
    public boolean[] numericVariables() { return kernel.numericVariables(); }
    public Worker newWorker() { return new Worker(kernel.newState()); }

    public static float legacyAscValue(float value) { return ExactScientificFormatter.round(value); }

    public final class Worker {
        private final PredictionState state;

        private Worker(PredictionState state) { this.state = state; }

        public void evaluate(float[][] variables, boolean[] hasData, float[] prior,
                             long row, long column, int rows, int columns, int inputOffset,
                             float[] prediction, float[] clamping, boolean[] valid, int outputOffset) {
            PredictionInput input = new PredictionInput(variables, hasData, prior,
                    row, column, rows, columns, inputOffset);
            kernel.evaluateBlock(input, new PredictionOutput(prediction, clamping, valid, outputOffset), state);
        }
    }
}
