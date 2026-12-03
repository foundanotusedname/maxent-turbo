package density.desktop;

import density.Csv;
import density.ModelInspector;
import density.backend.FilesEx;
import density.backend.Json;
import density.backend.ModelArchive;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static density.DesktopText.text;

/** Discovers archive and legacy model sources and publishes fully validated archives. */
final class DesktopModels {
    static final List<String> SCALES = Collections.unmodifiableList(Arrays.asList("cloglog", "logistic", "cumulative", "raw"));
    static final Map<String, String> RULES = rules();
    private static final Pattern REPLICATE = Pattern.compile("(.+)_[0-9]+");

    private DesktopModels() {}

    static List<Map<String, Object>> discover(Path input) throws IOException {
        List<Map<String, Object>> models = new ArrayList<Map<String, Object>>();
        if (Files.isRegularFile(input)) {
            if (!input.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".lambdas"))
                throw new IOException(text("Select a .lambdas file or a model folder.", "请选择 .lambdas 文件或模型目录。"));
            String label = lambdaName(input);
            models.add(raw(input, label, Collections.singletonList(input), false, Collections.emptyMap()));
        } else if (Files.isDirectory(input)) {
            Path root = input.toRealPath();
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                    if (!directory.equals(root) && directory.getFileName().toString().startsWith("."))
                        return FileVisitResult.SKIP_SUBTREE;
                    if (Files.isRegularFile(directory.resolve("model.json"), LinkOption.NOFOLLOW_LINKS)) {
                        models.add(archive(directory));
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    collectRaw(directory, models);
                    return FileVisitResult.CONTINUE;
                }
            });
        } else throw new IOException(text("Model path not found: ", "找不到模型路径：") + input);
        models.sort(Comparator.comparing((Map<String, Object> row) -> (String) row.get("label"))
                .thenComparing(row -> (String) row.get("path")));
        return models;
    }

    private static void collectRaw(Path directory, List<Map<String, Object>> models) throws IOException {
        Map<String, Path> lambdas = new TreeMap<String, Path>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path path : entries) {
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".lambdas")) {
                    String name = lambdaName(path);
                    if (lambdas.put(name, path) != null)
                        throw new IOException(text("Duplicate model weights name: ", "模型权重文件重名：") + name);
                }
            }
        }
        if (lambdas.isEmpty()) return;
        Path results = directory.resolve("maxentResults.csv");
        Map<String, Map<String, List<String>>> available = readLegacyRules(results);
        Map<String, List<Path>> folds = new TreeMap<String, List<Path>>();
        for (Map.Entry<String, Path> entry : lambdas.entrySet()) {
            Matcher matcher = REPLICATE.matcher(entry.getKey());
            if (matcher.matches() && !lambdas.containsKey(matcher.group(1))
                    && entry.getValue().getFileName().toString().endsWith(".lambdas")) {
                folds.computeIfAbsent(matcher.group(1), key -> new ArrayList<Path>()).add(entry.getValue());
            }
        }
        Set<Path> grouped = new LinkedHashSet<Path>();
        for (Map.Entry<String, List<Path>> group : folds.entrySet()) {
            String average = group.getKey() + " (average)";
            if (group.getValue().size() > 1 || available.containsKey(average)) {
                String row = group.getValue().size() == 1 ? lambdaName(group.getValue().get(0)) : average;
                models.add(raw(directory, group.getKey(), group.getValue(), true, available.getOrDefault(row, Collections.emptyMap())));
                grouped.addAll(group.getValue());
            }
        }
        for (Map.Entry<String, Path> entry : lambdas.entrySet()) {
            if (grouped.contains(entry.getValue())) continue;
            String label = entry.getKey();
            Map<String, List<String>> rules = available.getOrDefault(label, Collections.emptyMap());
            boolean archiveImport = Files.isRegularFile(results) && entry.getValue().getFileName().toString().endsWith(".lambdas");
            models.add(raw(archiveImport ? directory : entry.getValue(), label, Collections.singletonList(entry.getValue()),
                    archiveImport, archiveImport ? rules : Collections.emptyMap()));
        }
    }

    static Map<String, Object> archive(Path directory) {
        return archive(directory, true);
    }

    /** Load metadata for a freshly verified and published model without re-hashing its core files. */
    static Map<String, Object> archivePublished(Path directory) {
        return archive(directory, false);
    }

    private static Map<String, Object> archive(Path directory, boolean verifyDigests) {
        String label = directory.getFileName().toString();
        if ("model".equals(label) && directory.getParent() != null && directory.getParent().getFileName() != null)
            label = directory.getParent().getFileName().toString();
        try {
            ModelArchive archive = ModelArchive.open(directory, verifyDigests);
            if (archive.manifest().containsKey("speciesId")) label = archive.speciesId();
            List<ModelArchive.Member> members = archive.members();
            boolean multiple = members.size() > 1;
            Set<String> variables = new LinkedHashSet<String>();
            boolean cumulative = true;
            for (ModelArchive.Member member : members) {
                variables.addAll(member.variables());
                cumulative &= member.omission() != null;
            }
            Map<String, List<String>> thresholds = new LinkedHashMap<String, List<String>>();
            String scope = multiple ? "species-average" : "member";
            String member = multiple ? null : members.get(0).id();
            for (String scale : SCALES) {
                List<String> aliases = new ArrayList<String>();
                for (Map.Entry<String, String> rule : RULES.entrySet())
                    if (archive.threshold(rule.getValue(), scope, scale, member) != null) aliases.add(rule.getKey());
                if (!aliases.isEmpty()) thresholds.put(scale, aliases);
            }
            return row(label, directory, "archive", members.size(), cumulative, variables, thresholds, null);
        } catch (IOException | RuntimeException error) {
            return row(label, directory, "archive", 0, false, Collections.emptySet(), Collections.emptyMap(), error.getMessage());
        }
    }

    private static Map<String, Object> raw(Path source, String label, List<Path> members, boolean archive,
            Map<String, List<String>> thresholds) {
        String kind = archive ? "legacy" : "lambdas";
        Set<String> variables = new LinkedHashSet<String>();
        boolean cumulative = true;
        try {
            for (Path file : members) {
                for (Object variable : DesktopJobs.items(ModelInspector.inspect(file).get("variables")))
                    variables.add((String) variable);
                cumulative &= Files.isRegularFile(file.resolveSibling(lambdaName(file) + "_omission.csv"));
            }
            return row(label, source, kind, members.size(), cumulative, variables, thresholds, null);
        } catch (IOException | RuntimeException error) {
            return row(label, source, kind, members.size(), false, variables, Collections.emptyMap(), error.getMessage());
        }
    }

    private static Map<String, Object> row(String label, Path source, String kind, int members, boolean cumulative,
            Set<String> variables, Map<String, List<String>> thresholds, String error) {
        return DesktopJobs.map("id", safeId(label, "species"), "label", label, "path", source.toString(),
                "sourceKind", kind, "ready", error == null && members > 0, "hasThresholds", !thresholds.isEmpty(),
                "thresholds", thresholds, "memberCount", members, "hasCumulative", cumulative,
                "variables", new ArrayList<String>(variables), "error", error);
    }

    private static Map<String, Map<String, List<String>>> readLegacyRules(Path results) {
        Map<String, Map<String, List<String>>> rows = new LinkedHashMap<String, Map<String, List<String>>>();
        if (!Files.isRegularFile(results)) return rows;
        try {
            Csv csv = new Csv(results.toString());
            try {
                String[] headers = csv.headers();
                Map<Integer, String[]> columns = new LinkedHashMap<Integer, String[]>();
                for (int i = 1; i < headers.length; i++) {
                    String column = headers[i].toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_");
                    for (Map.Entry<String, String> rule : RULES.entrySet())
                        for (String scale : SCALES)
                            if (column.equals(rule.getValue() + "_" + scale + "_threshold"))
                                columns.put(i, new String[] {scale, rule.getKey()});
                }
                String[] record;
                while ((record = csv.getRecord()) != null) {
                    Map<String, List<String>> rules = new LinkedHashMap<String, List<String>>();
                    for (Map.Entry<Integer, String[]> column : columns.entrySet()) {
                        String value = record[column.getKey()];
                        try {
                            double number = Double.parseDouble(value);
                            String[] field = column.getValue();
                            if (Double.isFinite(number) && number >= 0)
                                rules.computeIfAbsent(field[0], key -> new ArrayList<String>()).add(field[1]);
                        } catch (NumberFormatException ignored) { /* A missing threshold leaves this rule unavailable. */ }
                    }
                    rows.putIfAbsent(record[0], rules);
                }
            } finally {
                csv.close();
            }
        } catch (IOException | RuntimeException ignored) {
            // Weights are still usable. The engine validates the actual source when it imports the archive.
        }
        return rows;
    }

    static Path publish(Path archive, Path outputs, String species, String packageId) throws IOException {
        String id = safeId(species, "species");
        Path directory = outputs.resolve(id);
        Path target = directory.resolve("model");
        Path lockDirectory = outputs.resolve(".maxent-jobs").resolve("model-locks");
        ensureDirectory(directory);
        ensureDirectory(lockDirectory);
        Path lockFile = lockDirectory.resolve(id.toLowerCase(Locale.ROOT) + ".lock");
        if (Files.isSymbolicLink(lockFile))
            throw new IOException(text("The model lock must be a regular file: ", "模型锁文件必须是常规文件：") + lockFile);
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock lock = channel.lock()) {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (packageId.equals(ModelArchive.open(target).packageId())) return target;
                throw new IOException(text("The destination contains a different model. Choose a new output folder: ",
                        "目标目录中已有其他模型。请选择新的输出目录：") + target);
            }
            if (!ModelArchive.verifyManifestId(archive, packageId))
                throw new IOException(text("The trained model archive ID differs from the expected ID: ",
                        "训练后的模型存档 ID 与预期不符：") + archive);
            Path stage = Files.createTempDirectory(directory, ".model-publish-");
            try {
                boolean copied = linkArchive(archive, stage);
                boolean ok = copied ? packageId.equals(ModelArchive.open(stage).packageId())
                        : ModelArchive.verifyManifestId(stage, packageId);
                if (!ok)
                    throw new IOException(text("The staged model archive ID differs from the expected ID: ",
                            "待发布的模型存档 ID 与预期不符：") + stage);
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException(text("The destination became occupied during model publication: ",
                            "模型发布期间目标目录已被占用：") + target);
                Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                if (Files.exists(stage, LinkOption.NOFOLLOW_LINKS)) deleteStaging(stage);
            }
            return target;
        }
    }

    private static boolean linkArchive(Path source, Path target) throws IOException {
        final boolean[] copied = {false};
        Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attrs) throws IOException {
                if (!path.equals(source)) Files.createDirectory(target.resolve(source.relativize(path)));
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile())
                    throw new IOException(text("The model archive contains a non-regular file: ", "模型存档中包含非常规文件：") + path);
                Path destination = target.resolve(source.relativize(path));
                try {
                    Files.createLink(destination, path);
                } catch (UnsupportedOperationException | IOException unlinked) {
                    Files.copy(path, destination);
                    copied[0] = true;
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return copied[0];
    }

    static void deleteStaging(Path directory) throws IOException {
        Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path path, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(path);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static void ensureDirectory(Path directory) throws IOException {
        for (Path current = directory; current != null; current = current.getParent())
            if (Files.isSymbolicLink(current))
                throw new IOException(text("Choose an output path without symbolic links: ", "请选择不含符号链接的输出路径：") + current);
        Files.createDirectories(directory);
    }

    static String safeId(String name, String type) {
        if (name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}") && !name.endsWith(".")
                && !name.toUpperCase(Locale.ROOT).matches("(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?")) return name;
        String prefix = name.replaceAll("[^A-Za-z0-9_-]+", "-").replaceAll("^[^A-Za-z0-9]+|[-_]+$", "");
        if (prefix.isEmpty()) prefix = type;
        if (prefix.length() > 90) prefix = prefix.substring(0, 90);
        return prefix + "-" + FilesEx.sha256(name.getBytes(StandardCharsets.UTF_8)).substring(0, 12);
    }

    private static String lambdaName(Path file) {
        String name = file.getFileName().toString();
        return name.substring(0, name.length() - ".lambdas".length());
    }

    private static Map<String, String> rules() {
        Map<String, String> names = new LinkedHashMap<String, String>();
        names.put("p10", "10_percentile_training_presence");
        names.put("maxss", "maximum_training_sensitivity_plus_specificity");
        names.put("mtp", "minimum_training_presence");
        names.put("eqss", "equal_training_sensitivity_and_specificity");
        names.put("balance", "balance_training_omission_predicted_area_and_threshold_value");
        return Collections.unmodifiableMap(names);
    }
}
