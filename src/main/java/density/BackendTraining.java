package density;

import density.backend.JvmArguments;
import java.io.IOException;
import java.nio.file.*;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** Runs the existing trainer without automatically projecting replicate maps. */
public final class BackendTraining extends Runner {
    public static final String COMPLETION_FILE = ".training-completed";
    private volatile boolean failed;

    private BackendTraining(Params params) { super(params); }

    @Override void popupError(String message, Throwable cause) {
        failed = true;
        Utils.interrupt = true;
        super.popupError(message, cause);
    }

    @Override void makeReplicateGridsAndPics(String species, String project, String directory) {
        // Replicate diagnostics continue in Runner; raster products belong to projection.
    }

    public static void main(String[] args) throws IOException {
        Params params = new Params();
        if (params.readFromArgs(JvmArguments.decode(args)) != null) throw new IllegalArgumentException("Invalid training parameters");
        params.setVisible(false);
        params.setOutputgrids(false);
        params.setProjectionlayers("");
        Utils.applyStaticParams(params);
        params.setSelections();
        BackendTraining runner = new BackendTraining(params);
        try { runner.start(); }
        finally {
            if (runner.parallelRunner != null) runner.parallelRunner.close();
            runner.end();
        }
        if (runner.failed || Utils.interrupt) throw new IOException("Training did not finish successfully");
        Files.createFile(Paths.get(params.getOutputdirectory()).resolve(COMPLETION_FILE));
    }

    /** Includes the same BIL/GRD sidecars used by the native raster reader. */
    public static Set<Path> inputFiles(Path source) throws IOException {
        Set<Path> files = new LinkedHashSet<Path>();
        files.add(source);
        String lower = source.toString().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".bil") || lower.endsWith(".grd") || lower.endsWith(".gri")) {
            files.add(Paths.get(GridIO.grdFile(source.toString())));
            files.add(Paths.get(GridIO.griFile(source.toString())));
        }
        return files;
    }
}
