package density.backend;

import density.ModelInspector;
import density.Utils;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Immutable, portable training assets and the verified inputs for matrix projection. */
public final class ModelArchive {
    private static final String MANIFEST = "model.json";
    private static final String DIAGNOSTICS = "diagnostics/";
    private static final String RESULTS = DIAGNOSTICS + "maxentResults.csv";
    private static final LinkOption NO_LINKS = LinkOption.NOFOLLOW_LINKS;
    private static final Pattern HTML_LINK = Pattern.compile("(?i)\\b(?:href|src)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");
    private final Path directory;
    private final Map<String,Object> manifest;
    private final List<Member> members;
    private final boolean legacy;

    public static final class Member {
        private final String id;
        private final Path lambdas, omission;
        private final List<String> variables;

        private Member(String id, Path lambdas, Path omission, List<?> variables) {
            this.id = id;
            this.lambdas = lambdas;
            this.omission = omission;
            List<String> names = new ArrayList<String>(variables.size());
            for (Object variable : variables) names.add((String) variable);
            this.variables = Collections.unmodifiableList(names);
        }

        public String id() { return id; }
        public Path lambdas() { return lambdas; }
        public Path omission() { return omission; }
        public List<String> variables() { return variables; }
    }

    private ModelArchive(Path directory, Map<String,Object> manifest, List<Member> members, boolean legacy) {
        this.directory = directory;
        this.manifest = manifest;
        this.members = Collections.unmodifiableList(members);
        this.legacy = legacy;
    }

    public String packageId() { return (String) manifest.get(legacy ? "modelId" : "packageId"); }
    public String speciesId() { return legacy ? directory.getFileName().toString() : (String) manifest.get("speciesId"); }
    public Map<String,Object> manifest() { return copy(manifest); }
    public Map<String,Object> predictionDefaults() { return copy(Json.object(manifest.get("predictionDefaults"))); }
    public List<Member> members() { return members; }

    public Member member(String id) {
        for (Member member : members) if (member.id.equals(id)) return member;
        throw new IllegalArgumentException("Unknown member " + id + " in model " + speciesId());
    }

    public Double threshold(String rule, String scope, String scale, String memberId) {
        if (legacy) return null;
        String averageRow = "species-average".equals(scope) && members.size() > 1 ? speciesId() + " (average)" : null;
        return ThresholdArchive.find(list(manifest.get("thresholds")), rule, scope, scale, memberId, averageRow);
    }

    /** Verify only the immutable manifest and the files needed to predict. */
    public static ModelArchive open(Path directory) throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        if (!Files.isDirectory(root, NO_LINKS)) throw new IOException("Missing or symlinked model directory: " + root);
        try {
            Map<String,Object> manifest = Json.read(regular(root, MANIFEST));
            if ("1".equals(Json.stringify(manifest.get("schemaVersion")))) {
                ModelBundle bundle = ModelBundle.open(root);
                manifest = bundle.manifest();
                Path omission = Json.object(manifest.get("files")).containsKey("model_omission.csv") ? root.resolve("model_omission.csv") : null;
                return new ModelArchive(root, manifest, Collections.singletonList(new Member("rep-0", bundle.lambdas(), omission,
                    list(manifest.get("variables")))), true);
            }
            if (!"2".equals(Json.stringify(manifest.get("schemaVersion")))) throw new IOException("Unsupported model schemaVersion");
            if (!identity(manifest).equals(manifest.get("packageId"))) throw new IOException("Archive identity mismatch: " + root);
            if (!Json.stringify(engine()).equals(Json.stringify(manifest.get("engine")))) throw new IOException("Unsupported archive engine");
            component(required(manifest, "speciesId"));
            ModelBundle.validateDefaults(Json.object(manifest.get("predictionDefaults")));
            List<Member> members = new ArrayList<Member>();
            Set<String> ids = new HashSet<String>();
            Map<String,Object> files = Json.object(manifest.get("files"));
            for (Object item : list(manifest.get("members"))) {
                Map<String,Object> record = Json.object(item);
                String id = component(required(record, "id"));
                if (!ids.add(id)) throw new IOException("Duplicate archive member: " + id);
                String prefix = "kernels/" + id + "/";
                String lambdaPath = prefix + "model.lambdas";
                String omissionPath = prefix + "model_omission.csv";
                if (!lambdaPath.equals(record.get("lambdas"))) throw new IOException("Unexpected lambdas path for " + id);
                Path lambdas = verifyFile(root, lambdaPath, files);
                if (!fileHash(files, lambdaPath).equals(record.get("lambdasSha256"))) throw new IOException("Member weight identity mismatch: " + id);
                Path omission = null;
                if (record.get("omission") != null) {
                    if (!omissionPath.equals(record.get("omission"))) throw new IOException("Unexpected omission path for " + id);
                    omission = verifyFile(root, omissionPath, files);
                    if (!fileHash(files, omissionPath).equals(record.get("omissionSha256"))) throw new IOException("Member omission identity mismatch: " + id);
                } else if (Files.exists(root.resolve(omissionPath), NO_LINKS)) throw new IOException("Undeclared omission table: " + id);
                members.add(new Member(id, lambdas, omission, list(record.get("variables"))));
            }
            if (members.isEmpty()) throw new IOException("No weights in archive: " + root);
            list(manifest.get("thresholds"));
            return new ModelArchive(root, manifest, members, false);
        } catch (IllegalArgumentException | ClassCastException invalid) {
            throw new IOException("Malformed archive: " + root, invalid);
        }
    }

    /** Verify the full archival inventory, including report links and raw training artifacts. */
    public static Map<String,Object> verify(Path directory) throws IOException {
        ModelArchive archive = open(directory);
        if (!archive.legacy) archive.verifyContents();
        Map<String,Object> diagnostics = archive.legacy ? JobStore.map("mode", "projection-only", "missing", Collections.singletonList("archival-diagnostics"))
            : copy(Json.object(archive.manifest.get("diagnostics")));
        return JobStore.map("packageId", archive.packageId(), "speciesId", archive.speciesId(), "directory", archive.directory.toString(),
            "status", "verified", "diagnostics", diagnostics, "fileCount", Json.object(archive.manifest.get("files")).size());
    }

    private void verifyContents() throws IOException {
        Map<String,Object> files = Json.object(manifest.get("files"));
        Set<String> undeclared = new TreeSet<String>(inventory(directory));
        undeclared.remove(MANIFEST);
        undeclared.removeAll(files.keySet());
        if (!undeclared.isEmpty()) throw new IOException("Undeclared archive files: " + undeclared);
        if (!files.containsKey("training.json")) throw new IOException("Missing training provenance");
        for (String name : files.keySet()) verifyFile(directory, name, files);
        Map<String,Object> diagnostics = Json.object(manifest.get("diagnostics"));
        Map<String,Object> resources = Json.object(diagnostics.get("resources"));
        Set<String> missing = new HashSet<String>();
        for (Object problem : list(diagnostics.get("missing"))) missing.add((String) problem);
        for (Map.Entry<String,Object> report : resources.entrySet()) {
            String name = report.getKey();
            if (!name.startsWith(DIAGNOSTICS) || !files.containsKey(name)) throw new IOException("Undeclared report: " + name);
            Set<String> links = links(directory, name);
            if (!links.equals(new TreeSet<Object>(list(report.getValue())))) throw new IOException("Report link inventory mismatch: " + name);
            for (String link : links)
                if (!files.containsKey(link) && !missing.contains(link)) throw new IOException("Missing report resource: " + link);
        }
        for (Object report : list(diagnostics.get("reports")))
            if (!resources.containsKey(report)) throw new IOException("Undeclared report entry: " + report);
        if ("complete".equals(diagnostics.get("mode")) && (!missing.isEmpty() || resources.isEmpty()))
            throw new IOException("Inconsistent diagnostics completeness");
    }

    /** Import existing unmodified MaxEnt assets using the prefix of one species and its replicates. */
    public static Map<String,Object> importArchive(Map<String,Object> request) throws IOException {
        Path source = JobStore.path(request, "sourceDirectory");
        Path target = JobStore.path(request, "outputDirectory");
        String species = component(required(request, "speciesId"));
        Map<String,Object> defaults = request.containsKey("defaults") ? Json.object(request.get("defaults")) : Collections.emptyMap();
        Object includeDiagnostics = request.getOrDefault("includeDiagnostics", true);
        if (!(includeDiagnostics instanceof Boolean)) throw new IllegalArgumentException("includeDiagnostics must be a boolean");
        List<String> members = new ArrayList<String>();
        String single = species + ".lambdas";
        for (String filename : inventory(source, 1)) {
            if (filename.equals(single)) {
                members.clear();
                members.add(species);
                break;
            }
            if (filename.matches(Pattern.quote(species) + "_[0-9]+\\.lambdas"))
                members.add(filename.substring(0, filename.length() - ".lambdas".length()));
        }
        ModelArchive archive = seal(source, target, species, members, Collections.singleton(species), defaults,
            JobStore.map("origin", "existing-maxent-outputs", "speciesId", species), Collections.emptyMap(), (Boolean) includeDiagnostics);
        return archive.description();
    }

    static ModelArchive seal(Path source, Path destination, String species, List<String> sourceMembers, Set<String> sourceSpecies,
                             Map<String,Object> defaults, Map<String,Object> training, Map<String,Object> observations) throws IOException {
        return seal(source, destination, species, sourceMembers, sourceSpecies, defaults, training, observations, true);
    }

    private static ModelArchive seal(Path source, Path destination, String species, List<String> sourceMembers, Set<String> sourceSpecies,
                                     Map<String,Object> defaults, Map<String,Object> training, Map<String,Object> observations,
                                     boolean includeDiagnostics) throws IOException {
        Path raw = source.toAbsolutePath().normalize();
        Path target = destination.toAbsolutePath().normalize();
        // Projection-only imports read the original weights and results directly, so a child job directory is safe.
        if (raw.startsWith(target) || (includeDiagnostics && target.startsWith(raw)))
            throw new IllegalArgumentException("Archive target and training source must be separate");
        if (Files.exists(target, NO_LINKS)) throw new FileAlreadyExistsException(target.toString());
        if (sourceMembers.isEmpty()) throw new IOException("No weights for " + species + " in " + raw);
        Map<String,Object> prediction = ModelBundle.validateDefaults(defaults);
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempDirectory(target.getParent(), ".model-archive-");
        boolean published = false;
        try {
            Map<String,Object> files = new TreeMap<String,Object>();
            Map<String,Object> trainingIdentity = copy(training);
            Path trainingPath = temporary.resolve("training.json");
            FilesEx.writeJson(trainingPath, trainingIdentity);
            files.put("training.json", fileIdentity(trainingPath));
            List<String> names = new ArrayList<String>(sourceMembers);
            Collections.sort(names);
            List<Object> records = new ArrayList<Object>();
            Map<String,String> memberIds = new LinkedHashMap<String,String>();
            for (String name : names) {
                component(name);
                String id = name.equals(species) ? "rep-0" : "rep-" + name.substring(species.length()+1);
                memberIds.put(name, id);
                String prefix = "kernels/" + id + "/";
                String lambdas = prefix + "model.lambdas";
                Path weights = copyFile(raw, name + ".lambdas", temporary, lambdas, files);
                Map<String,Object> record = ModelInspector.inspect(weights);
                record.putAll(JobStore.map("id", id, "sourceName", name, "lambdas", lambdas, "lambdasSha256", fileHash(files, lambdas),
                    "omission", null, "omissionSha256", null));
                String sourceTable = name + "_omission.csv";
                if (Files.exists(raw.resolve(sourceTable), NO_LINKS)) {
                    String table = prefix + "model_omission.csv";
                    ModelBundle.validateOmission(copyFile(raw, sourceTable, temporary, table, files));
                    record.put("omission", table);
                    record.put("omissionSha256", fileHash(files, table));
                } else if ("cumulative".equals(prediction.get("outputformat"))) throw new IOException("Cumulative output requires " + sourceTable);
                records.add(record);
            }

            if (includeDiagnostics) {
                for (String relative : inventory(raw)) {
                    String name = Paths.get(relative).getFileName().toString();
                    if (relative.equals("maxentResults.csv") || relative.equals("maxent.log") || speciesOwns(species, sourceSpecies, name))
                        copyFile(raw, relative, temporary, DIAGNOSTICS + relative, files);
                }
            } else if (Files.exists(raw.resolve("maxentResults.csv"), NO_LINKS)) {
                copyFile(raw, "maxentResults.csv", temporary, RESULTS, files);
            }
            Map<String,Object> diagnostics = diagnostics(raw, temporary, species, names, records, files, observations);
            if (!observations.isEmpty() && !"complete".equals(diagnostics.get("mode")))
                throw new IOException("Original diagnostics missing for " + species + ": " + diagnostics.get("missing"));
            Map<String,Object> nativeThresholds = observations.isEmpty() ? Collections.emptyMap() : Json.object(observations.get("members"));
            List<Object> thresholds = ThresholdArchive.capture(temporary.resolve(RESULTS), files.containsKey(RESULTS) ? fileHash(files, RESULTS) : null,
                species, memberIds, nativeThresholds);
            Map<String,Object> manifest = JobStore.map("schemaVersion", 2, "speciesId", species, "engine", engine(),
                "trainingIdentity", FilesEx.sha256(Json.stringify(trainingIdentity).getBytes(StandardCharsets.UTF_8)), "members", records,
                "predictionDefaults", prediction, "thresholds", thresholds, "diagnostics", diagnostics, "files", files);
            manifest.put("packageId", identity(manifest));
            FilesEx.writeJson(temporary.resolve(MANIFEST), manifest);
            open(temporary).verifyContents();
            if (Files.exists(target, NO_LINKS)) throw new FileAlreadyExistsException(target.toString());
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            published = true;
            return open(target);
        } finally {
            if (!published) removeTemporaryDirectory(temporary);
        }
    }

    Map<String,Object> description() {
        return JobStore.map("id", speciesId(), "directory", directory.toString(), "packageId", packageId(),
            "diagnostics", copy(Json.object(manifest.get("diagnostics"))));
    }

    List<Object> artifacts() throws IOException {
        List<Object> artifacts = new ArrayList<Object>();
        for (Map.Entry<String,Object> file : Json.object(manifest.get("files")).entrySet()) {
            Map<String,Object> identity = copy(Json.object(file.getValue()));
            identity.put("path", directory.resolve(file.getKey()).toString());
            artifacts.add(identity);
        }
        artifacts.add(JobStore.artifact(directory.resolve(MANIFEST)));
        return artifacts;
    }

    private static Map<String,Object> diagnostics(Path raw, Path directory, String species, List<String> names, List<Object> members,
                                                   Map<String,Object> files, Map<String,Object> observations) throws IOException {
        Set<String> missing = new TreeSet<String>();
        Set<String> unavailable = new TreeSet<String>();
        Set<String> reports = new TreeSet<String>();
        Map<String,Object> resources = new TreeMap<String,Object>();
        boolean jackknife = !Boolean.FALSE.equals(observations.get("jackknifeApplicable"));
        boolean singleResponse = !Boolean.FALSE.equals(observations.get("singleVariableResponseApplicable"));
        Map<String,Object> memberObservations = observations.isEmpty() ? Collections.emptyMap() : Json.object(observations.get("members"));
        Set<String> variables = new TreeSet<String>();
        if (!files.containsKey(RESULTS)) missing.add(RESULTS);
        boolean hasTestSamples = false;
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            List<?> dependencies = list(Json.object(members.get(i)).get("variables"));
            for (Object variable : dependencies) variables.add((String) variable);
            expect(files, missing, name + "_sampleAverages.csv", name + "_samplePredictions.csv", name + "_omission.csv");
            expectPlots(files, missing, name, dependencies, singleResponse, jackknife && dependencies.size() > 1);
            reports.add(DIAGNOSTICS + name + ".html");
            Object observed = memberObservations.get(name);
            if (observed != null && ((Number) Json.object(observed).get("testSamples")).intValue() > 0) hasTestSamples = true;
            else if (observed != null) unavailable.add(name + ": test diagnostics (no test samples)");
            if (jackknife && dependencies.size() > 1 && observed != null && ((Number) Json.object(observed).get("testSamples")).intValue() > 0)
                expect(files, missing, "plots/" + name + "_jacknife_test.png", "plots/" + name + "_jacknife_auc.png");
            if (!jackknife || dependencies.size() <= 1) unavailable.add(name + ": jackknife (fewer than two variables)");
            if (!singleResponse) unavailable.add(name + ": single-variable response (product-only settings)");
        }
        if (names.size() > 1 || !names.contains(species)) {
            reports.add(DIAGNOSTICS + species + ".html");
            expectPlots(files, missing, species, variables, singleResponse, jackknife && variables.size() > 1);
            if (jackknife && variables.size() > 1 && hasTestSamples)
                expect(files, missing, "plots/" + species + "_jacknife_test.png", "plots/" + species + "_jacknife_auc.png");
        }
        Deque<String> upcoming = new ArrayDeque<String>(reports);
        while (!upcoming.isEmpty()) {
            String report = upcoming.removeFirst();
            if (!files.containsKey(report)) { missing.add(report); continue; }
            if (resources.containsKey(report)) continue;
            Set<String> links = links(directory, report);
            resources.put(report, links);
            for (String link : links) {
                if (!files.containsKey(link)) {
                    String relative = link.substring(DIAGNOSTICS.length());
                    if (Files.exists(FilesEx.resolveInside(raw, relative), NO_LINKS)) copyFile(raw, relative, directory, link, files);
                    else missing.add(link);
                }
                if (link.toLowerCase(Locale.ROOT).endsWith(".html") && files.containsKey(link)) upcoming.addLast(link);
            }
        }
        reports.retainAll(files.keySet());
        return JobStore.map("mode", missing.isEmpty() ? "complete" : "projection-only", "reports", reports, "resources", resources,
            "missing", missing, "unavailable", unavailable);
    }

    private static void expectPlots(Map<String,Object> files, Set<String> missing, String name, Iterable<?> variables,
                                    boolean singleResponse, boolean jackknife) {
        String prefix = "plots/" + name;
        expect(files, missing, prefix + "_roc.png", prefix + "_omission.png");
        if (jackknife) expect(files, missing, prefix + "_jacknife.png");
        for (Object variable : variables) {
            expect(files, missing, prefix + "_" + variable + ".png", prefix + "_" + variable + ".dat");
            if (singleResponse) expect(files, missing, prefix + "_" + variable + "_only.png", prefix + "_" + variable + "_only.dat");
        }
    }

    private static void expect(Map<String,Object> files, Set<String> missing, String... paths) {
        for (String path : paths) if (!files.containsKey(DIAGNOSTICS + path)) missing.add(DIAGNOSTICS + path);
    }

    private static Set<String> links(Path directory, String report) throws IOException {
        Path file = regular(directory, report);
        String html = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        Matcher matcher = HTML_LINK.matcher(html);
        Set<String> links = new TreeSet<String>();
        int anchor = report.lastIndexOf('/');
        while (matcher.find()) {
            String attribute = matcher.group(1) != null ? matcher.group(1) : matcher.group(2) != null ? matcher.group(2) : matcher.group(3);
            String path = attribute.trim().replace('\\', '/');
            if (path.startsWith("//") || path.matches("^[a-zA-Z][a-zA-Z0-9+.\\-]*:.*")) continue;
            path = path.split("[?#]", 2)[0];
            if (path.isEmpty()) continue;
            path = URLDecoder.decode(path.replace("+", "%2B"), "UTF-8").replace("&amp;", "&");
            Path parent = directory.resolve(report.substring(0, anchor));
            Path resolved = FilesEx.resolveInside(parent, path);
            links.add(portable(directory.relativize(resolved)));
        }
        return links;
    }

    private static boolean speciesOwns(String species, Set<String> sourceSpecies, String filename) {
        String owner = "";
        for (String candidate : sourceSpecies) {
            if (candidate.length() > owner.length() && (filename.startsWith(candidate + ".") || filename.startsWith(candidate + "_")))
                owner = candidate;
        }
        return species.equals(owner);
    }

    private static Path copyFile(Path source, String relative, Path target, String destination, Map<String,Object> files) throws IOException {
        Path copy = FilesEx.resolveInside(target, destination);
        Files.createDirectories(copy.getParent());
        Files.copy(regular(source, relative), copy);
        files.put(destination, fileIdentity(copy));
        return copy;
    }

    private static Map<String,Object> fileIdentity(Path file) throws IOException {
        return JobStore.map("bytes", Files.size(file), "sha256", FilesEx.sha256(file));
    }

    private static String fileHash(Map<String,Object> files, String filename) {
        return required(Json.object(files.get(filename)), "sha256");
    }

    private static Path verifyFile(Path root, String name, Map<String,Object> files) throws IOException {
        if (!files.containsKey(name)) throw new IOException("Missing archive inventory entry: " + name);
        Map<String,Object> identity = Json.object(files.get(name));
        Path file = regular(root, name);
        if (!Json.stringify(Files.size(file)).equals(Json.stringify(identity.get("bytes"))) || !FilesEx.sha256(file).equals(identity.get("sha256")))
            throw new IOException("Archive file checksum or length mismatch: " + name);
        return file;
    }

    private static Path regular(Path root, String relative) throws IOException {
        Path file = FilesEx.resolveInside(root, relative);
        for (Path component = file; !component.equals(root); component = component.getParent())
            if (Files.isSymbolicLink(component)) throw new IOException("Symlinked archive file: " + component);
        if (!Files.isRegularFile(file, NO_LINKS)) throw new IOException("Missing archive file: " + file);
        return file;
    }

    private static List<String> inventory(Path root) throws IOException {
        return inventory(root, Integer.MAX_VALUE);
    }

    private static List<String> inventory(Path root, int depth) throws IOException {
        if (!Files.isDirectory(root, NO_LINKS)) throw new IOException("Missing or symlinked directory: " + root);
        List<String> names = new ArrayList<String>();
        try (Stream<Path> paths = Files.walk(root, depth)) {
            Iterator<Path> files = paths.iterator();
            while (files.hasNext()) {
                Path file = files.next();
                if (Files.isDirectory(file, NO_LINKS)) continue;
                if (!Files.isRegularFile(file, NO_LINKS)) throw new IOException("Non-regular archive artifact: " + file);
                names.add(portable(root.relativize(file)));
            }
        }
        Collections.sort(names);
        return names;
    }

    static void removeTemporaryDirectory(Path directory) throws IOException {
        if (!directory.getFileName().toString().startsWith(".model-archive-")) throw new IOException("Unexpected temporary archive path: " + directory);
        Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static String portable(Path path) { return path.toString().replace(java.io.File.separatorChar, '/'); }

    private static String component(String name) {
        if (name.trim().isEmpty() || name.equals(".") || name.equals("..") || name.matches(".*[\\\\/:\\p{Cntrl}].*"))
            throw new IllegalArgumentException("Expected model name without path separators: " + name);
        return name;
    }

    private static String required(Map<String,Object> map, String name) {
        Object value = map.get(name);
        if (!(value instanceof String) || ((String) value).trim().isEmpty()) throw new IllegalArgumentException("Missing " + name);
        return (String) value;
    }

    private static List<?> list(Object value) {
        if (!(value instanceof List)) throw new IllegalArgumentException("Expected archive list");
        return (List<?>) value;
    }

    private static Map<String,Object> copy(Map<String,Object> map) { return Json.object(Json.parse(Json.stringify(map))); }
    private static Map<String,Object> engine() { return JobStore.map("name", "Maxent", "version", Utils.getVersion()); }

    private static String identity(Map<String,Object> manifest) {
        Map<String,Object> input = new LinkedHashMap<String,Object>(manifest);
        input.remove("packageId");
        return FilesEx.sha256(Json.stringify(input).getBytes(StandardCharsets.UTF_8));
    }
}
