package density;

import java.io.File;
import java.util.Arrays;
import java.util.HashMap;

/** Run unchanged against both the release and rebuilt jars; emits exact float bits. */
public final class CompatibilityProbe {
    private static void emit(String label, double value) {
        System.out.println(label + "=" + Integer.toHexString(Float.floatToIntBits((float) value)));
    }

    private static void evaluate(Evaluate evaluate, String label) {
        try {
            emit(label, evaluate.evaluate());
        } catch (RuntimeException exception) {
            System.out.println(label + "=throws:" + exception.getClass().getName());
        }
    }

    private static void dynamic(String model) throws Exception {
        Evaluate evaluate = new Evaluate(model);
        double[][] points = {{-3, 7, 0, 2}, {0, 0, 1, 1}, {2, 2, 2, 0}, {4, 4, 1, 4}, {9, -1, 1, 2}};
        String[] names = {"x", "y", "cat", "z"};
        int count = 0;
        for (int point = 0; point < points.length; point++) {
            for (int i = 0; i < names.length; i++) evaluate.setValue(names[i], points[point][i]);
            for (String format : new String[] {"raw", "logistic", "cloglog", "cumulative"}) {
                evaluate.getParams().setOutputformat(format);
                for (boolean clamp : new boolean[] {true, false, true}) {
                    evaluate.getParams().setDoclamp(clamp);
                    for (double prevalence : new double[] {0.2, 0.5, 0.8}) {
                        evaluate.getParams().setDefaultprevalence(prevalence);
                        // These flags are captured at construction by the original API.
                        evaluate.getParams().setFadebyclamping((count & 1) == 0);
                        evaluate.getParams().setMinclamping((count & 2) == 0);
                        evaluate.getParams().setExtrapolate((count & 4) == 0);
                        evaluate(evaluate, "evaluate." + count++);
                    }
                }
            }
        }
        System.out.println("evaluate.mutations=" + count);
        count = 0;
        for (int flags = 0; flags < 8; flags++) {
            Params params = new Params();
            params.setOutputformat("cumulative"); // Preload the cumulative lookup as the original requires.
            params.setFadebyclamping((flags & 1) != 0);
            params.setMinclamping((flags & 2) != 0);
            params.setExtrapolate((flags & 4) != 0);
            Project project = new Project(params);
            project.mapping = true;
            project.varmap = new HashMap();
            final Grid[] grids = project.projectGrid(model, null);
            params.setFadebyclamping(!params.isFadebyclamping());
            params.setMinclamping(!params.isMinclamping());
            params.setExtrapolate(!params.isExtrapolate());
            for (double[] point : points) {
                for (int i = 0; i < names.length; i++) project.varmap.put(names[i], point[i]);
                for (String format : new String[] {"raw", "logistic", "cloglog", "cumulative"}) {
                    params.setOutputformat(format);
                    for (boolean clamp : new boolean[] {true, false}) {
                        params.setDoclamp(clamp);
                        for (boolean exponent : new boolean[] {false, true}) {
                            project.exponent = exponent;
                            project.entropy = (count & 1) == 0 ? 1.4 : -1;
                            project.priorDistribution = (count & 2) == 0 ? null : new Grid(grids[0].getDimension(), "prior") {
                                public float eval(int row, int col) { return 0.4f; }
                                public boolean hasData(int row, int col) { return true; }
                            };
                            grids[0].hasData(0, 0);
                            emit("project." + count++, grids[0].eval(0, 0));
                            emit("clamping." + (count - 1), grids[1].eval(0, 0));
                        }
                    }
                }
            }
        }
        System.out.println("project.mutations=" + count);
    }

    public static void main(String[] args) throws Exception {
        Utils.visible = false;
        if (args[0].equals("dynamic")) {
            dynamic(args[1]);
        } else if (args[0].equals("convert")) {
            File destination = new File(args[2]);
            destination.mkdirs();
            File[] inputs = new File(args[1]).listFiles();
            Arrays.sort(inputs);
            for (File input : inputs) if (input.getName().endsWith(".asc")) {
                Grid grid = GridIO.readGrid(input);
                String name = input.getName().substring(0, input.getName().length() - 4) + "." + args[3];
                new GridWriter(grid, new File(destination, name)).writeAll();
            }
        } else if (args[0].equals("dump")) {
            LazyGrid grid = new LazyGrid(args[1]);
            GridDimension dimension = grid.getDimension();
            System.out.println("dimension=" + dimension.nrows + "," + dimension.ncols);
            for (int row = 0; row < dimension.nrows; row++)
                for (int col = 0; col < dimension.ncols; col++) {
                    if (grid.hasData(row, col)) emit(row + "," + col, grid.eval(row, col));
                    else System.out.println(row + "," + col + "=NODATA");
                }
            grid.close();
        } else throw new IllegalArgumentException(args[0]);
    }
}
