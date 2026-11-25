package density.backend;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Fixed seeds repeat training runs while producing separate sampling draws within a run. */
public final class FixedSeedReplicateTest {
    private static final int REPLICATES = 3;
    private static final Path FIXTURES = Paths.get("analysis", "fixtures").toAbsolutePath();

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Paths.get("build").toAbsolutePath(), "fixed-seed-");
        List<String> failures = new ArrayList<>();
        for (String method : Arrays.asList("bootstrap", "subsample")) {
            verify(root, method, 0, failures);
            verify(root, method, 42, failures);
        }
        if (!failures.isEmpty()) throw new AssertionError(String.join("\n", failures));
        System.out.println("FixedSeedReplicateTest: fixed seeds reproduce Bootstrap and Subsample without repeating partitions");
    }

    private static void verify(Path root, String method, int seed, List<String> failures) throws Exception {
        Path first = train(root, method, seed, "first");
        Path second = train(root, method, seed, "second");
        String description = method + " seed " + seed;
        List<List<String>> partitions = partitions(first);
        List<String> differing = new ArrayList<>();
        for (int member = 0; member < REPLICATES; member++) {
            for (String suffix : Arrays.asList(".lambdas", "_samplePredictions.csv", "_omission.csv")) {
                String filename = "synthetic_species_" + member + suffix;
                if (!Arrays.equals(Files.readAllBytes(first.resolve(filename)), Files.readAllBytes(second.resolve(filename))))
                    differing.add(filename);
            }
        }
        if (!differing.isEmpty()) failures.add(description + " changed files on repeat: " + differing);
        if (new HashSet<>(partitions).size() != REPLICATES)
            failures.add(description + " reused a sampling draw across replicates");
        if (seed == 42) {
            Path another = train(root, method, 43, "another");
            if (partitions.equals(partitions(another))) failures.add(description + " produced the same partitions as seed 43");
        }
    }

    private static List<List<String>> partitions(Path training) throws Exception {
        List<List<String>> members = new ArrayList<>();
        for (int member = 0; member < REPLICATES; member++) {
            List<String> rows = Files.readAllLines(training.resolve("synthetic_species_" + member + "_samplePredictions.csv"),
                    StandardCharsets.UTF_8);
            List<String> samples = new ArrayList<>();
            for (String row : rows.subList(1, rows.size())) {
                String[] fields = row.split(",", 4);
                samples.add(fields[0] + "," + fields[1] + "," + fields[2]);
            }
            Collections.sort(samples);
            members.add(samples);
        }
        return members;
    }

    private static Path train(Path root, String method, int seed, String run) throws Exception {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("replicates", REPLICATES);
        options.put("replicatetype", method);
        options.put("randomtestpoints", method.equals("subsample") ? 25 : 0);
        options.put("randomseed", false);
        if (seed != 0) options.put("randomseedvalue", seed);
        options.put("pictures", false);
        options.put("maximumiterations", 20);
        options.put("threads", 1);
        Path output = root.resolve(method + "-" + seed + "-" + run);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("samples", FIXTURES.resolve("samples-swd.csv").toString());
        request.put("environment", FIXTURES.resolve("background.csv").toString());
        request.put("outputDirectory", output.toString());
        request.put("options", options);
        if (!"completed".equals(TrainingService.trainArchive(request).get("status")))
            throw new AssertionError("Archived training did not complete: " + output);
        return output.resolve("training");
    }
}
