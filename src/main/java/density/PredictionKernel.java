package density;

/**
 * Synchronous boundary between buffered environmental variables and predictions.
 * A caller owns the input/output buffers and supplies a separate state for each
 * evaluation. This interface does not read grids, create threads, or schedule work.
 */
interface PredictionKernel {
    String[] variableNames();
    boolean[] numericVariables();
    PredictionState newState();
    void evaluateBlock(PredictionInput input, PredictionOutput output, PredictionState state);
}

/** A rectangular block, with variables in PredictionKernel.variableNames() order. */
final class PredictionInput {
    final float[][] variables;
    // Includes every source layer, even layers whose model coefficient is zero,
    // and the prior distribution when one is present.
    final boolean[] hasData;
    final float[] priorValues;
    final long firstRow, firstColumn;
    final int rows, columns, offset, length;

    PredictionInput(float[][] variables, boolean[] hasData, float[] priorValues,
                    int firstRow, int firstColumn, int rows, int columns) {
        this(variables, hasData, priorValues, firstRow, firstColumn, rows, columns, 0);
    }

    PredictionInput(float[][] variables, boolean[] hasData, float[] priorValues,
                    long firstRow, long firstColumn, int rows, int columns, int offset) {
        if (variables == null || hasData == null || rows < 0 || columns < 0 || offset < 0 ||
            (long) rows * columns + offset > Integer.MAX_VALUE)
            throw new IllegalArgumentException("Invalid prediction input block");
        this.variables = variables;
        this.hasData = hasData;
        this.priorValues = priorValues;
        this.firstRow = firstRow;
        this.firstColumn = firstColumn;
        this.rows = rows;
        this.columns = columns;
        this.offset = offset;
        length = rows * columns;
        int end = offset + length;
        if (hasData.length < end || (priorValues != null && priorValues.length < end))
            throw new IllegalArgumentException("Prediction input buffer is too short");
        for (int i = 0; i < variables.length; i++)
            if (variables[i] == null || variables[i].length < end)
                throw new IllegalArgumentException("Prediction variable buffer is too short");
    }
}

/** Caller-owned output arrays; a null clamping buffer declines clamping output. */
final class PredictionOutput {
    final float[] predictions, clamping;
    final boolean[] hasData;
    final int offset;

    PredictionOutput(float[] predictions, float[] clamping, boolean[] hasData, int offset) {
        if (predictions == null || hasData == null || offset < 0)
            throw new IllegalArgumentException("Invalid prediction output buffers");
        this.predictions = predictions;
        this.clamping = clamping;
        this.hasData = hasData;
        this.offset = offset;
    }

    void checkLength(int length) {
        long end = (long) offset + length;
        if (end > predictions.length || end > hasData.length ||
            (clamping != null && end > clamping.length))
            throw new IllegalArgumentException("Prediction output buffer is too short");
    }
}

/** Mutable scratch belongs to one grid pair or one caller, never to a model. */
final class PredictionState {
    boolean hasData;
    double clampedPrediction, unclampedPrediction;
    PredictionInput input;
    int cell;
    double[] slotScratch;
}
