package density;

import java.util.Arrays;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Dependency-free regression tests for projection evaluation and its block boundary. */
public final class ProjectionKernelTest {
    private static final String MODEL =
        "x, -2.0, 0.0, 1.0\n" +
        "unused, 0.0, 0.0, 1.0\n" +
        "linearPredictorNormalizer, 0.2\n" +
        "densityNormalizer, 10.0\n" +
        "entropy, 0.7\n";
    private static final String FULL_MODEL =
        "x, 0.3, -1, 1\n" +
        "y, -0.2, -2, 2\n" +
        "category, 0.0, 0, 2\n" +
        "unused, 0.0, 0, 1\n" +
        "x^2, -0.5, 0, 1\n" +
        "x*y, 0.4, -2, 2\n" +
        "(category=1), 0.7, 0, 1\n" +
        "(0.25<x), -0.3, 0, 1\n" +
        "'x, 0.6, 0, 1\n" +
        "`y, -0.15, -1, 1\n" +
        "x^p, 0.2, -1, 1\n" +
        "linearPredictorNormalizer, 2.1\n" +
        "densityNormalizer, 3.2\n" +
        "entropy, 0.7\n";

    private static final class CountingGrid extends Grid {
        float value;
        boolean data = true;
        int evaluations;
        CountingGrid(String name, float value) {
            super(new GridDimension(0, 0, 1, 1, 1), name);
            this.value = value;
        }
        public boolean hasData(int row, int col) { return data; }
        public float eval(int row, int col) { evaluations++; return value; }
    }

    private static final class CountingParams extends Params {
        int formatReads;
        public String getString(String key) {
            if ("outputformat".equalsIgnoreCase(key)) formatReads++;
            return super.getString(key);
        }
    }

    private static class Fixture extends Project {
        final CountingGrid x = new CountingGrid("x", 2);
        final CountingGrid unused = new CountingGrid("unused", 2);
        Fixture(Params params) { super(params); }
        Grid newGrid(String name) { return "x".equals(name) ? x : unused; }
    }

    private static final class DelegatingFixture extends Fixture {
        int factoryCalls;
        boolean customClampMetadata;
        DelegatingFixture(Params params) { super(params); }
        public Grid[] projectGrid(String lambdaFile, String gridDir) throws IOException {
            factoryCalls++;
            Grid[] grids = super.projectGrid(lambdaFile, gridDir);
            if (customClampMetadata) {
                grids[1].name = "Subclass clamping";
                grids[1].setNODATA_value(-4321);
                grids[1].setDimension(new GridDimension(7, 8, 2, 1, 1));
            }
            return grids;
        }
    }

    private static final class CustomProjection extends Project {
        int factoryCalls;
        CustomProjection(Params params) { super(params); }
        public Grid[] projectGrid(String lambdaFile, String gridDir) {
            factoryCalls++;
            return new Grid[] { new CountingGrid("custom", 0.25f), new CountingGrid("custom clamp", 0.5f) };
        }
    }

    private static final class BufferGrid extends Grid {
        final float[] values;
        int evaluations;
        BufferGrid(String name, float[] values) {
            super(new GridDimension(0, 0, 1, 3, 4), name);
            this.values = values;
        }
        public boolean hasData(int row, int col) { return values[row * 4 + col] != -9999; }
        public float eval(int row, int col) { evaluations++; return values[row * 4 + col]; }
    }

    private static final class BlockFixture extends Project {
        final BufferGrid[] sources = {
            new BufferGrid("x", new float[] { -2, -0.5f, 0, 0.25f, 0.5f, 1, 1.5f, 2,
                                             Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0.75f }),
            new BufferGrid("y", new float[] { 2, 0.25f, 0.5f, 1, -2, 1.5f, 0, 0.75f,
                                             -0.25f, 1, 2, Float.NaN }),
            new BufferGrid("category", new float[] { 0, 1, 2, 1, 3, 0, 1, 2, Float.NaN, 1, 0, 2 }),
            new BufferGrid("unused", new float[] { 0, -9999, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0 })
        };
        final BufferGrid prior = new BufferGrid("prior", new float[] {
            0.2f, 0.3f, 0.4f, 0.5f, 0.6f, 0.7f, 0.8f, 1, Float.NaN, -9999,
            Float.POSITIVE_INFINITY, 0
        });
        BlockFixture(Params params, boolean withPrior) {
            super(params);
            if (withPrior) priorDistribution = prior;
            raw2cum = new double[][] { { 0.0001, 0.01, 0.1, 1 }, { 0.1, 5, 50, 100 } };
        }
        Grid newGrid(String name) { return source(name); }
        BufferGrid source(String name) {
            for (BufferGrid source : sources)
                if (source.getName().equals(name)) return source;
            throw new IllegalArgumentException(name);
        }
        int evaluations() {
            int count = prior.evaluations;
            for (BufferGrid source : sources) count += source.evaluations;
            return count;
        }
    }

    public static void main(String[] args) throws Exception {
        Utils.interrupt = false;
        Utils.visible = false;
        Utils.warnings = false;
        if (args.length == 1 && "subclass".equals(args[0])) {
            testSubclassProjection();
            System.out.println("ProjectionKernelTest: subclass regression passed");
            return;
        }
        testDemandSensitiveEvaluation();
        testSubclassProjection();
        testZeroWeightDependencies();
        testDynamicEvaluate();
        testCapturedOptions();
        testClampingFlags();
        testFrozenConfiguration();
        testPairStateIsolation();
        testBlockBuffers();
        testFullFeatureBlocks();
        System.out.println("ProjectionKernelTest: all checks passed");
    }

    private static Params params(String format) {
        Params result = new Params();
        result.setOutputformat(format);
        result.setDoclamp(true);
        result.setExtrapolate(true);
        result.setMinclamping(false);
        result.setFadebyclamping(false);
        return result;
    }

    private static void testDemandSensitiveEvaluation() throws Exception {
        for (int flags = 0; flags < 8; flags++) {
            Params params = params("raw");
            params.setMinclamping((flags & 1) != 0);
            params.setFadebyclamping((flags & 2) != 0);
            Fixture project = new Fixture(params);
            boolean clampOutput = (flags & 4) != 0;
            Grid[] grids = project.projectGridForFile(MODEL, null, clampOutput);
            check(grids[0].hasData(0, 0), "prediction must have data");
            grids[0].eval(0, 0);
            equal(flags == 0 ? 1 : 2, project.x.evaluations,
                  "unclamped prediction demand, flags=" + flags);
            equal(0, project.unused.evaluations, "zero coefficient must not evaluate its feature");
        }
        Params params = params("raw");
        params.setDoclamp(false);
        params.setMinclamping(true);
        params.setFadebyclamping(true);
        Fixture project = new Fixture(params);
        Grid[] grids = project.projectGridForFile(MODEL, null, true);
        grids[0].eval(0, 0);
        equal(1, project.x.evaluations, "doClamp=false needs only one prediction");
        same(0, grids[1].eval(0, 0), "disabled clamping difference");

        project = new Fixture(params("raw"));
        grids = project.projectGrid(MODEL, null);
        grids[0].eval(0, 0);
        equal(2, project.x.evaluations, "public pair retains clamping output");
    }

    private static void testZeroWeightDependencies() throws Exception {
        Fixture project = new Fixture(params("raw"));
        Grid[] grids = project.projectGridForFile(MODEL, null, false);
        project.unused.data = false;
        check(!grids[0].hasData(0, 0), "zero-weight layer still determines NODATA");
        project.unused.data = true;
        project.unused.value = 2;
        project.x.value = 0.5f;
        Params strict = params("raw");
        strict.setExtrapolate(false);
        project = new Fixture(strict);
        project.x.value = 0.5f;
        grids = project.projectGridForFile(MODEL, null, false);
        same(0, grids[0].eval(0, 0), "zero-weight layer retains extrapolation range");
    }

    private static void testSubclassProjection() throws Exception {
        Path directory = Files.createTempDirectory("maxent-subclass-");
        Path predictionFile = directory.resolve("prediction.mxe");
        Path clampFile = directory.resolve("clamping.mxe");
        Path predictionCsv = directory.resolve("prediction.csv");
        Path clampCsv = directory.resolve("clamping.csv");
        try {
            for (boolean writeClamp : new boolean[] { false, true }) {
                CustomProjection custom = new CustomProjection(params("raw"));
                custom.doProject("custom factory supplies the grids", (String) null,
                                 predictionFile.toString(), writeClamp ? clampFile.toString() : null);
                equal(1, custom.factoryCalls, "doProject dispatches to custom projectGrid override");
                same(0.25, GridIO.readGrid(predictionFile.toString()).eval(0, 0), "custom prediction is written");
                if (writeClamp)
                    same(0.5, GridIO.readGrid(clampFile.toString()).eval(0, 0), "custom clamping grid is written");

                DelegatingFixture delegating = new DelegatingFixture(params("raw"));
                delegating.doProject(MODEL, null, predictionFile.toString(),
                                     writeClamp ? clampFile.toString() : null);
                equal(1, delegating.factoryCalls, "doProject dispatches to super-delegating override");
                double p = prediction(2, true, false, "raw", 0.5);
                same(p, GridIO.readGrid(predictionFile.toString()).eval(0, 0), "delegated prediction is written");
                if (writeClamp) {
                    double q = prediction(2, false, false, "raw", 0.5);
                    same(Math.abs(p - q), GridIO.readGrid(clampFile.toString()).eval(0, 0),
                         "delegated clamping grid uses matching frozen prediction state");
                }
            }
            DelegatingFixture metadata = new DelegatingFixture(params("raw"));
            metadata.customClampMetadata = true;
            metadata.unused.data = false;
            metadata.doProject(MODEL, null, predictionCsv.toString(), clampCsv.toString());
            List<String> clampLines = Files.readAllLines(clampCsv, StandardCharsets.UTF_8);
            check("Subclass clamping".equals(clampLines.get(0)), "delegated clamp name is preserved");
            equal(-4321, Integer.parseInt(clampLines.get(1)), "delegated clamp NODATA is preserved");
            metadata.doProject(MODEL, null, predictionFile.toString(), clampFile.toString());
            LazyGrid clampMetadata = new LazyGrid(clampFile.toString());
            try {
                check(clampMetadata.getDimension().equals(new GridDimension(7, 8, 2, 1, 1)),
                      "delegated clamp dimensions are preserved");
                equal(-4321, clampMetadata.getNODATA_value(), "delegated binary clamp NODATA is preserved");
            } finally { clampMetadata.close(); }
        } finally {
            Files.deleteIfExists(predictionFile);
            Files.deleteIfExists(clampFile);
            Files.deleteIfExists(predictionCsv);
            Files.deleteIfExists(clampCsv);
            Files.deleteIfExists(directory);
        }
    }

    private static void testDynamicEvaluate() throws Exception {
        Evaluate evaluate = new Evaluate(MODEL);
        evaluate.setValue("x", 2);
        evaluate.setValue("unused", 0.5);
        Params params = evaluate.getParams();
        for (String format : new String[] { "raw", "logistic", "cloglog" }) {
            params.setOutputformat(format);
            for (boolean clamp : new boolean[] { false, true }) {
                params.setDoclamp(clamp);
                params.setDefaultprevalence(0.23);
                same(reference(2, clamp, false, false, false, false, format, 0.23),
                     evaluate.evaluate(), "Evaluate live format/clamp/prevalence");
                params.setDefaultprevalence(0.71);
                same(reference(2, clamp, false, false, false, false, format, 0.71),
                     evaluate.evaluate(), "Evaluate live prevalence mutation");
            }
        }
    }

    private static void testCapturedOptions() throws Exception {
        Params params = params("raw");
        Fixture project = new Fixture(params);
        Grid grid = project.projectPredictionGrid(MODEL, null);
        params.setMinclamping(true);
        params.setFadebyclamping(true);
        params.setExtrapolate(false);
        same(reference(2, true, false, false, false, false, "raw", 0.5),
             grid.eval(0, 0), "construction-captured options retain upstream behavior");
        project.exponent = true;
        same(reference(2, true, false, false, false, true, "raw", 0.5),
             grid.eval(0, 0), "Project.exponent remains live");
        project.exponent = false;
        project.entropy = 1.7;
        params.setOutputformat("logistic");
        double raw = Math.exp(-2.0 - 0.2) / 10.0;
        same(Project.logistic(raw, 1.7, 0.5), grid.eval(0, 0), "Project.entropy remains live");
        project.priorDistribution = new CountingGrid("prior", 0.25f);
        same(Project.logistic(raw * 0.25, 1.7, 0.5), grid.eval(0, 0), "prior remains live");
    }

    private static void testClampingFlags() throws Exception {
        for (String format : new String[] { "raw", "logistic", "cloglog", "cumulative" }) {
            for (int flags = 0; flags < 32; flags++) {
                Params params = params(format);
                boolean clamp = (flags & 1) != 0, min = (flags & 2) != 0;
                boolean fade = (flags & 4) != 0, strict = (flags & 8) != 0;
                boolean exponent = (flags & 16) != 0;
                params.setDoclamp(clamp);
                params.setMinclamping(min);
                params.setFadebyclamping(fade);
                params.setExtrapolate(!strict);
                Fixture project = new Fixture(params);
                project.exponent = exponent;
                project.raw2cum = new double[][] { { 0.01, 0.1, 1 }, { 1, 10, 100 } };
                Grid[] grids = project.projectGridForFile(MODEL, null, true);
                for (float x : new float[] { -2, 0, 0.25f, 1, 2, Float.NaN,
                                             Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY }) {
                    project.x.value = x;
                    project.unused.value = 0.5f;
                    check(grids[0].hasData(0, 0), "valid cell");
                    double expected = reference(x, clamp, min, fade, strict, exponent, format, 0.5);
                    same(expected, grids[0].eval(0, 0), "clamping flags=" + flags + " format=" + format + " x=" + x);
                    double p = prediction(x, clamp, exponent, format, 0.5);
                    double q = clamp ? prediction(x, false, exponent, format, 0.5) : p;
                    same(Math.abs(p - q), grids[1].eval(0, 0), "paired clamp difference");
                }
            }
        }
    }

    private static void testFrozenConfiguration() throws Exception {
        CountingParams params = new CountingParams();
        params.setOutputformat("logistic");
        params.setMinclamping(false);
        params.setFadebyclamping(false);
        params.setExtrapolate(true);
        Fixture project = new Fixture(params);
        Grid grid = project.projectGridForFile(MODEL, null, false)[0];
        int reads = params.formatReads;
        double expected = grid.eval(0, 0);
        same(expected, grid.eval(0, 0), "frozen prediction repeat");
        equal(reads, params.formatReads, "file pixels must not parse output format");
        params.setOutputformat("raw");
        params.setDoclamp(false);
        params.setDefaultprevalence(0.2);
        same(expected, grid.eval(0, 0), "file configuration is fixed");
    }

    private static void testPairStateIsolation() throws Exception {
        Fixture project = new Fixture(params("raw"));
        Grid[] first = project.projectGrid(MODEL, null);
        Grid[] second = project.projectGrid(MODEL, null);
        check(first[0].hasData(0, 0), "first data");
        first[0].eval(0, 0);
        float difference = first[1].eval(0, 0);
        project.x.value = 0.5f;
        project.unused.data = false;
        check(!second[0].hasData(0, 0), "second missing data");
        second[0].eval(0, 0);
        check(first[1].hasData(0, 0), "first pair keeps its validity state");
        same(difference, first[1].eval(0, 0), "first pair keeps its prediction state");
    }

    private static void testBlockBuffers() throws Exception {
        Fixture project = new Fixture(params("logistic"));
        Grid grid = project.projectGridForFile(MODEL, null, true)[0];
        PredictionKernel kernel = (PredictionKernel) grid;
        String[] names = kernel.variableNames();
        float[][] variables = new float[names.length][3];
        for (int i = 0; i < names.length; i++) {
            variables[i][0] = "x".equals(names[i]) ? 2 : 0.5f;
            variables[i][1] = 0.5f;
            variables[i][2] = -2;
        }
        PredictionInput input = new PredictionInput(variables, new boolean[] { true, false, true },
                                                    null, 0, 0, 1, 3);
        float[] predictions = new float[5], differences = new float[5];
        boolean[] valid = new boolean[5];
        PredictionOutput output = new PredictionOutput(predictions, differences, valid, 1);
        PredictionState first = kernel.newState(), second = kernel.newState();
        kernel.evaluateBlock(input, output, first);
        same(reference(2, true, false, false, false, false, "logistic", 0.5), predictions[1], "block first value");
        same(reference(-2, true, false, false, false, false, "logistic", 0.5), predictions[3], "block last value");
        check(valid[1] && !valid[2] && valid[3], "block validity and output offset");
        same(0, predictions[0], "outside output range");
        equal(0, project.x.evaluations, "block uses caller-owned variable buffers");
        check(first != second, "independent work states");
        check(second.input == null, "other work state untouched");
        check(first.input == null, "block input released after evaluation");
    }

    private static void testFullFeatureBlocks() throws Exception {
        for (String format : new String[] { "raw", "logistic", "cloglog", "cumulative" }) {
            for (int flags = 0; flags < 32; flags++) {
                for (boolean withPrior : new boolean[] { false, true }) {
                    Params params = params(format);
                    params.setDoclamp((flags & 1) != 0);
                    params.setMinclamping((flags & 2) != 0);
                    params.setFadebyclamping((flags & 4) != 0);
                    params.setExtrapolate((flags & 8) == 0);
                    params.setDefaultprevalence(0.23);
                    BlockFixture project = new BlockFixture(params, withPrior);
                    project.bufferFeatures = true;
                    project.exponent = (flags & 16) != 0;
                    Grid[] scalar = project.projectGridForFile(FULL_MODEL, null, true);
                    PredictionKernel kernel = (PredictionKernel) scalar[0];
                    float[] expected = new float[12], clampExpected = new float[12];
                    boolean[] mask = new boolean[12];
                    for (int i = 0; i < expected.length; i++) {
                        mask[i] = scalar[0].hasData(i / 4, i % 4);
                        equal(mask[i] ? 1 : 0, scalar[1].hasData(i / 4, i % 4) ? 1 : 0,
                              "scalar pair validity");
                        expected[i] = mask[i] ? scalar[0].eval(i / 4, i % 4) : scalar[0].getNODATA_value();
                        clampExpected[i] = mask[i] ? scalar[1].eval(i / 4, i % 4) : scalar[1].getNODATA_value();
                    }
                    check(!mask[1], "zero-weight-only layer masks the block");
                    if (withPrior) check(!mask[9], "prior masks the block");

                    String[] names = kernel.variableNames();
                    equal(4, names.length, "all variable buffers, including zero-weight-only layers");
                    float[][] values = new float[names.length][];
                    for (int i = 0; i < names.length; i++) values[i] = project.source(names[i]).values.clone();
                    float[] prior = withPrior ? project.prior.values.clone() : null;
                    PredictionInput input = new PredictionInput(values, mask.clone(), prior, 0, 0, 3, 4);
                    PredictionInput reversed = new PredictionInput(reverse(values), reverse(mask),
                            prior == null ? null : reverse(prior), 0, 0, 3, 4);
                    int reads = project.evaluations();
                    for (boolean writeClamping : new boolean[] { false, true }) {
                        PredictionState first = kernel.newState(), second = kernel.newState();
                        check(first != second, "full-feature states are independent");
                        assertBlock(kernel, input, expected, clampExpected, mask, writeClamping, first);
                        double savedClamped = first.clampedPrediction, savedUnclamped = first.unclampedPrediction;
                        int savedCell = first.cell;
                        boolean savedValidity = first.hasData;
                        assertBlock(kernel, reversed, reverse(expected), reverse(clampExpected), reverse(mask),
                                    !writeClamping, second);
                        equal(savedCell, first.cell, "other state keeps cell cursor");
                        check(savedValidity == first.hasData, "other state keeps validity");
                        sameDouble(savedClamped, first.clampedPrediction, "other state keeps clamped prediction");
                        sameDouble(savedUnclamped, first.unclampedPrediction, "other state keeps unclamped prediction");
                        check(first.input == null && second.input == null, "both states release input buffers");
                    }
                    equal(reads, project.evaluations(), "full-feature blocks must not read source or prior grids");
                }
            }
        }
    }

    private static void assertBlock(PredictionKernel kernel, PredictionInput input,
                                    float[] expected, float[] clampExpected, boolean[] mask,
                                    boolean writeClamping, PredictionState state) {
        int offset = 2;
        float sentinel = Float.intBitsToFloat(0x4f123456);
        float[] predictions = new float[offset + expected.length + 3];
        float[] clamping = writeClamping ? new float[predictions.length] : null;
        boolean[] validity = new boolean[predictions.length];
        Arrays.fill(predictions, sentinel);
        if (clamping != null) Arrays.fill(clamping, sentinel);
        Arrays.fill(validity, true);
        kernel.evaluateBlock(input, new PredictionOutput(predictions, clamping, validity, offset), state);
        for (int i = 0; i < predictions.length; i++) {
            int source = i - offset;
            boolean inRange = source >= 0 && source < expected.length;
            same(inRange ? expected[source] : sentinel, predictions[i], "full-feature block prediction/NODATA/offset");
            check(validity[i] == (inRange ? mask[source] : true), "full-feature block mask/offset");
            if (clamping != null)
                same(inRange ? clampExpected[source] : sentinel, clamping[i], "full-feature block clamping/NODATA/offset");
        }
    }

    private static float[][] reverse(float[][] values) {
        float[][] result = new float[values.length][];
        for (int i = 0; i < values.length; i++) result[i] = reverse(values[i]);
        return result;
    }

    private static float[] reverse(float[] values) {
        float[] result = new float[values.length];
        for (int i = 0; i < values.length; i++) result[i] = values[values.length - i - 1];
        return result;
    }

    private static boolean[] reverse(boolean[] values) {
        boolean[] result = new boolean[values.length];
        for (int i = 0; i < values.length; i++) result[i] = values[values.length - i - 1];
        return result;
    }

    private static double reference(float x, boolean clamp, boolean min, boolean fade,
                                    boolean strict, boolean exponent, String format, double prevalence) {
        double p = prediction(x, clamp, exponent, format, prevalence);
        double q = clamp ? prediction(x, false, exponent, format, prevalence) : p;
        double result = p;
        if (q < result && min) result = q;
        if (strict && (x < 0 || x > 1)) result = exponent ? -100 : 0;
        if (fade) {
            result -= Math.abs(p - q);
            if (result < 0 && !exponent) result = 0;
        }
        return result;
    }

    private static double prediction(float x, boolean clamp, boolean exponent, String format,
                                     double prevalence) {
        double scaled = (x - 0.0) / (1.0 - 0.0);
        if (clamp) {
            if (scaled < 0) scaled = 0;
            if (scaled > 1) scaled = 1;
        }
        double sum = 0.0;
        sum += -2.0 * scaled;
        if (exponent) return sum - 0.2;
        double result = Math.exp(sum - 0.2) / 10.0;
        if (result > 1) result = 1;
        if ("logistic".equals(format)) result = Project.logistic(result, 0.7, prevalence);
        if ("cloglog".equals(format)) result = Project.cloglog(result, 0.7);
        if (Double.isNaN(result) || Double.isInfinite(result) || Float.isInfinite((float) result))
            result = sum > 0.2 ? ("cumulative".equals(format) ? 100 : 1) : 0;
        if ("cumulative".equals(format))
            result = Project.interpolateCumulative(new double[][] { { 0.01, 0.1, 1 }, { 1, 10, 100 } }, result);
        return result;
    }

    private static void same(double expected, double actual, String message) {
        int a = Float.floatToIntBits((float) expected), b = Float.floatToIntBits((float) actual);
        if (a != b) throw new AssertionError(message + ": expected " + (float) expected + " but was " + (float) actual);
    }
    private static void sameDouble(double expected, double actual, String message) {
        if (Double.doubleToLongBits(expected) != Double.doubleToLongBits(actual))
            throw new AssertionError(message + ": expected " + expected + " but was " + actual);
    }
    private static void equal(int expected, int actual, String message) {
        if (expected != actual) throw new AssertionError(message + ": expected " + expected + " but was " + actual);
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
