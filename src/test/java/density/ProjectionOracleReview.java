package density;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Independent oracle probe: compile once, run unchanged against both JARs. */
public final class ProjectionOracleReview {
    private static final int COLUMNS = 129;
    private static final String[] VARIABLES = { "v1", "v2", "cat", "unused" };
    private static final double[] BOUNDARIES = {
        -9999, -100, -4, -3, -2, -0.0, 0, 0.5, 1,
        1.00000001, 2, 5, 7, 8, 9, 100,
        Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY
    };

    private static final class ProbeProject extends Project {
        final float[][] values;
        ProbeProject(Params params, float[][] values) {
            super(params);
            this.values = values;
        }
        Grid newGrid(final String name) {
            int found = -1;
            for (int i = 0; i < VARIABLES.length; i++)
                if (VARIABLES[i].equals(name)) found = i;
            if (found < 0) throw new IllegalArgumentException(name);
            final int index = found;
            return new Grid(new GridDimension(0, 0, 1, 1, COLUMNS), name) {
                public float eval(int row, int column) { return values[index][column]; }
                public boolean hasData(int row, int column) {
                    return values[index][column] != -9999;
                }
            };
        }
    }

    private static void put(MessageDigest digest, int bits) {
        digest.update((byte) (bits >>> 24));
        digest.update((byte) (bits >>> 16));
        digest.update((byte) (bits >>> 8));
        digest.update((byte) bits);
    }

    private static void put(MessageDigest digest, double value) {
        long bits = Double.doubleToLongBits(value);
        put(digest, (int) (bits >>> 32));
        put(digest, (int) bits);
    }

    private static float[][] values() {
        float[][] values = new float[VARIABLES.length][COLUMNS];
        for (int c = 0; c < COLUMNS; c++) {
            values[0][c] = (float) BOUNDARIES[c % BOUNDARIES.length];
            values[1][c] = (float) BOUNDARIES[(c * 7 + 3) % BOUNDARIES.length];
            values[2][c] = c % 4;
            // A zero-weight-only layer must still mask the prediction.
            values[3][c] = c % 13 == 0 ? -9999 : 0;
        }
        return values;
    }

    private static void write(File file, String contents) throws Exception {
        PrintWriter writer = new PrintWriter(new OutputStreamWriter(
                new FileOutputStream(file), StandardCharsets.UTF_8));
        try { writer.print(contents); } finally { writer.close(); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("output fixture directory");
        File directory = new File(args[0]);
        if (!directory.isDirectory() && !directory.mkdirs())
            throw new IllegalStateException("Cannot create fixture directory");
        Utils.visible = false;
        Utils.warnings = false;
        Utils.interrupt = false;
        File model = new File(directory, "review.lambdas");
        write(model,
            "v1, 0.2, -3, 8\n" +
            "v2, -0.1, -4, 9\n" +
            "cat, 0.0, 0, 2\n" +
            "unused, 0.0, 0, 1\n" +
            "v1^2, -0.45, 0, 64\n" +
            "v1*v2, 0.35, -32, 72\n" +
            "(cat=1), 0.7, 0, 1\n" +
            "(0.5<v1), -0.3, 0, 1\n" +
            "'v1, 0.55, 1, 5\n" +
            "`v2, -0.15, -2, 7\n" +
            "v1^p, 0.2, -8, 12\n" +
            "linearPredictorNormalizer, 2.8\n" +
            "densityNormalizer, 5.5\n" +
            "numBackgroundPoints, 100\n" +
            "entropy, 0.7\n");
        write(new File(directory, "review_omission.csv"),
            "Raw,Cumulative\n0.00001,0.1\n0.001,3\n0.01,20\n0.1,70\n1,100\n");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        int checked = 0;
        String[] formats = { "raw", "logistic", "cloglog", "cumulative" };
        for (String format : formats) {
            for (int flags = 0; flags < 16; flags++) {
                Params params = new Params();
                params.setValue("outputformat", format);
                params.setValue("doclamp", (flags & 1) != 0);
                params.setValue("minclamping", (flags & 2) != 0);
                params.setValue("fadebyclamping", (flags & 4) != 0);
                params.setValue("extrapolate", (flags & 8) != 0);
                ProbeProject project = new ProbeProject(params, values());
                Grid[] pair = project.projectGrid(model.getAbsolutePath(), null);
                for (int c = 0; c < COLUMNS; c++) {
                    // These options were live in the original predictor.
                    params.setValue("doclamp", (c % 7) == 0 ? false : (flags & 1) != 0);
                    params.setValue("defaultprevalence", (c & 1) == 0 ? 0.2 : 0.8);
                    // These options were captured when projectGrid was called.
                    params.setValue("minclamping", (c & 1) != 0);
                    params.setValue("fadebyclamping", (c & 1) != 0);
                    params.setValue("extrapolate", (c & 1) == 0);
                    project.exponent = c % 5 == 0;
                    project.entropy = c % 11 == 0 ? -1.0 : 0.7;
                    if (!format.equals("cumulative"))
                        params.setValue("outputformat", formats[c % 3]);
                    boolean hasData = pair[0].hasData(0, c);
                    put(digest, hasData ? 1 : 0);
                    if (hasData) {
                        put(digest, Float.floatToIntBits(pair[0].eval(0, c)));
                        put(digest, pair[1].hasData(0, c) ? 1 : 0);
                        put(digest, Float.floatToIntBits(pair[1].eval(0, c)));
                        // Explain inspects this list directly after changing exponent.
                        for (Project.Pfeature feature : project.allFeatures)
                            put(digest, feature.eval(0, c));
                    }
                    checked++;
                }
                project.close();
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte value : digest.digest()) hex.append(String.format("%02x", value & 255));
        System.out.println("projection_cases=" + checked);
        System.out.println("oracle_sha256=" + hex);
    }
}
