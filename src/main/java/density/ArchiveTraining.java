package density;

import density.backend.FilesEx;
import density.backend.JvmArguments;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Headless Runner with all original reports and a record of the computed thresholds. */
public final class ArchiveTraining extends Runner {
    public static final String OBSERVATIONS = ".archive-thresholds.json";
    private final Map<String,Object> observations = new LinkedHashMap<String,Object>();
    private volatile boolean failed;

    private ArchiveTraining(Params params) {
        super(params);
    }

    @Override void popupError(String message, Throwable cause) {
        failed = true;
        Utils.interrupt = true;
        super.popupError(message, cause);
    }

    @Override void writeThresholds(Thresholdinfo[] thresholds, int testSamples) {
        super.writeThresholds(thresholds, testSamples);
        String occurrenceScale = params.occurrenceProbabilityTransform().toLowerCase(Locale.ROOT);
        List<Object> rules = new ArrayList<Object>();
        for (Thresholdinfo threshold : thresholds) {
            boolean initialized = threshold.threshold >= 0.0;
            rules.add(record("label", threshold.meaning,
                "raw", decimal(initialized, threshold.threshold),
                "cumulative", decimal(initialized, threshold.cumulative),
                occurrenceScale, decimal(initialized, threshold.occurrenceProbability)));
        }
        observations.put(theSpecies, record("testSamples", testSamples, "rules", rules));
    }

    @Override void replicateHtmlPage(String species, Feature[] baseFeatures) throws IOException {
        try {
            super.replicateHtmlPage(species, baseFeatures);
        } catch (IOException failure) {
            failed = true;
            throw failure;
        }
    }

    private Map<String,Object> inventory() {
        Map<String,List<String>> groups = new LinkedHashMap<String,List<String>>();
        for (String name : params.species) {
            String species = replicates() > 1 ? name.replaceFirst("_[0-9]+$", "") : name;
            groups.computeIfAbsent(species, key -> new ArrayList<String>()).add(name);
        }
        return record("groups", groups, "members", observations,
            "jackknifeApplicable", is("jackknife") && params.layers.length > 1,
            "responseCurvesApplicable", is("responsecurves"),
            "plotsApplicable", is("plots"),
            "writePlotDataApplicable", is("writeplotdata"),
            "singleVariableResponseApplicable", is("responsecurves") && (is("linear") || is("quadratic") || is("threshold") || is("hinge")),
            "rasterPictures", is("outputGrids") && is("pictures") && !gridsFromFile());
    }

    private static String decimal(boolean initialized, double value) {
        return initialized && Double.isFinite(value) && value >= 0 ? Double.toString(value) : "na";
    }

    private static Map<String,Object> record(Object... fields) {
        Map<String,Object> result = new LinkedHashMap<String,Object>();
        for (int i = 0; i < fields.length; i += 2) result.put((String) fields[i], fields[i+1]);
        return result;
    }

    public static void main(String[] args) throws IOException {
        Params params = new Params();
        if (params.readFromArgs(JvmArguments.decode(args)) != null) throw new IllegalArgumentException("Invalid training parameters");
        params.setVisible(false);
        Utils.applyStaticParams(params);
        params.setSelections();
        ArchiveTraining runner = new ArchiveTraining(params);
        try {
            runner.start();
        } finally {
            if (runner.parallelRunner != null) runner.parallelRunner.close();
            runner.end();
        }
        if (runner.failed || Utils.interrupt || runner.observations.isEmpty())
            throw new IOException("Training did not produce complete model reports");
        Path output = Paths.get(params.getOutputdirectory());
        FilesEx.writeJson(output.resolve(OBSERVATIONS), runner.inventory());
        Files.createFile(output.resolve(BackendTraining.COMPLETION_FILE));
    }
}
