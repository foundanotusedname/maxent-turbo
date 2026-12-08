package density.backend;

import density.ModelInspector;
import density.Utils;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
        return open(directory, true);
    }

    /**
     * Open a model archive. When {@code verifyDigests} is {@code true}, verifies SHA-256 digests of the
     * core inference files; when {@code false}, validates manifest identity, paths, and exact byte lengths
     * without re-hashing files already verified in the current run.
     */
    public static ModelArchive open(Path directory, boolean verifyDigests) throws IOException {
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
                Path lambdas = verifyFile(root, lambdaPath, files, verifyDigests);
                if (!fileHash(files, lambdaPath).equals(record.get("lambdasSha256"))) throw new IOException("Member weight identity mismatch: " + id);
                Path omission = null;
                if (record.get("omission") != null) {
                    if (!omissionPath.equals(record.get("omission"))) throw new IOException("Unexpected omission path for " + id);
                    omission = verifyFile(root, omissionPath, files, verifyDigests);
                    if (!fileHash(files, omissionPath).equals(record.get("omissionSha256"))) throw new IOException("Member omission identity mismatch: " + id);
                } else if (Files.exists(root.resolve(omissionPath), NO_LINKS)) throw new IOException("Undeclared omission table: " + id);
                members.add(new Member(id, lambdas, omission, list(record.get("variables"))));
            }
            if (members.isEmpty()) throw new IOException("No weights in archive: " + root);
            if (files.containsKey(RESULTS)) verifyFile(root, RESULTS, files, verifyDigests);
            list(manifest.get("thresholds"));
            return new ModelArchive(root, manifest, members, false);
        } catch (IllegalArgumentException | ClassCastException invalid) {
            throw new IOException("Malformed archive: " + root, invalid);
        }
    }

    /** Fast manifest-only identity check for same-volume hard-linked publications. */
    public static boolean verifyManifestId(Path directory, String expectedPackageId) throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        if (!Files.isDirectory(root, NO_LINKS)) return false;
        Map<String,Object> manifest = Json.read(regular(root, MANIFEST));
        if ("1".equals(Json.stringify(manifest.get("schemaVersion")))) {
            return expectedPackageId != null && expectedPackageId.equals(manifest.get("modelId"));
        }
        return expectedPackageId != null && expectedPackageId.equals(manifest.get("packageId"))
                && expectedPackageId.equals(identity(manifest));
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
            JobStore.map("origin", "existing-maxent-outputs", "speciesId", species), Collections.emptyMap(), (Boolean) includeDiagnostics, null, null);
        return archive.description();
    }

    static Map<String,List<String>> partitionDiagnostics(Path source, Set<String> sourceSpecies) throws IOException {
        return partitionDiagnostics(source, sourceSpecies, null);
    }

    static Map<String,List<String>> partitionDiagnostics(Path source, Set<String> sourceSpecies,
                                                         CancellationMonitor cancel) throws IOException {
        if (cancel != null) cancel.check("Model archiving");
        Path raw = source.toAbsolutePath().normalize();
        List<String> all = inventory(raw, Integer.MAX_VALUE, cancel);
        boolean hasResults = false;
        Map<String,List<String>> owned = new HashMap<String,List<String>>();
        for (String species : sourceSpecies) owned.put(species, new ArrayList<String>());
        int seen = 0;
        for (String relative : all) {
            if (cancel != null && (++seen & 255) == 0) cancel.check("Model archiving");
            if (relative.equals("maxentResults.csv")) {
                hasResults = true;
                continue;
            }
            String filename = Paths.get(relative).getFileName().toString();
            String owner = ownerOf(sourceSpecies, filename);
            if (!owner.isEmpty()) {
                List<String> list = owned.get(owner);
                if (list != null) list.add(relative);
            }
        }
        if (hasResults) {
            for (List<String> list : owned.values()) {
                list.add("maxentResults.csv");
                Collections.sort(list);
            }
        }
        return owned;
    }

    static ModelArchive seal(Path source, Path destination, String species, List<String> sourceMembers, Set<String> sourceSpecies,
                             Map<String,Object> defaults, Map<String,Object> training, Map<String,Object> observations) throws IOException {
        return seal(source, destination, species, sourceMembers, sourceSpecies, defaults, training, observations, true, null, null);
    }

    static ModelArchive seal(Path source, Path destination, String species, List<String> sourceMembers, Set<String> sourceSpecies,
                             Map<String,Object> defaults, Map<String,Object> training, Map<String,Object> observations,
                             List<String> precomputedDiagnostics) throws IOException {
        return seal(source, destination, species, sourceMembers, sourceSpecies, defaults, training, observations, true, precomputedDiagnostics, null);
    }

    static ModelArchive seal(Path source, Path destination, String species, List<String> sourceMembers, Set<String> sourceSpecies,
                             Map<String,Object> defaults, Map<String,Object> training, Map<String,Object> observations,
                             List<String> precomputedDiagnostics, CancellationMonitor cancel) throws IOException {
        return seal(source, destination, species, sourceMembers, sourceSpecies, defaults, training, observations, true, precomputedDiagnostics, cancel);
    }

    private static ModelArchive seal(Path source, Path destination, String species, List<String> sourceMembers, Set<String> sourceSpecies,
                                     Map<String,Object> defaults, Map<String,Object> training, Map<String,Object> observations,
                                     boolean includeDiagnostics, List<String> precomputedDiagnostics,
                                     CancellationMonitor cancel) throws IOException {
        if (cancel != null) cancel.check("Model archiving");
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
                if (cancel != null) cancel.check("Model archiving");
                component(name);
                String id = name.equals(species) ? "rep-0" : "rep-" + name.substring(species.length()+1);
                memberIds.put(name, id);
                String prefix = "kernels/" + id + "/";
                String lambdas = prefix + "model.lambdas";
                Path weights = copyFile(raw, name + ".lambdas", temporary, lambdas, files, cancel);
                Map<String,Object> record = ModelInspector.inspect(weights);
                record.putAll(JobStore.map("id", id, "sourceName", name, "lambdas", lambdas, "lambdasSha256", fileHash(files, lambdas),
                    "omission", null, "omissionSha256", null));
                String sourceTable = name + "_omission.csv";
                if (Files.exists(raw.resolve(sourceTable), NO_LINKS)) {
                    String table = prefix + "model_omission.csv";
                    ModelBundle.validateOmission(copyFile(raw, sourceTable, temporary, table, files, cancel));
                    record.put("omission", table);
                    record.put("omissionSha256", fileHash(files, table));
                } else if ("cumulative".equals(prediction.get("outputformat"))) throw new IOException("Cumulative output requires " + sourceTable);
                records.add(record);
            }

            if (includeDiagnostics) {
                if (precomputedDiagnostics != null) {
                    for (String relative : precomputedDiagnostics) {
                        if (cancel != null) cancel.check("Model archiving");
                        copyFile(raw, relative, temporary, DIAGNOSTICS + relative, files, cancel);
                    }
                } else {
                    for (String relative : inventory(raw, Integer.MAX_VALUE, cancel)) {
                        if (cancel != null) cancel.check("Model archiving");
                        String name = Paths.get(relative).getFileName().toString();
                        if (relative.equals("maxentResults.csv") || speciesOwns(species, sourceSpecies, name))
                            copyFile(raw, relative, temporary, DIAGNOSTICS + relative, files, cancel);
                    }
                }
            } else if (Files.exists(raw.resolve("maxentResults.csv"), NO_LINKS)) {
                copyFile(raw, "maxentResults.csv", temporary, RESULTS, files, cancel);
            }
            if (cancel != null) cancel.check("Model archiving");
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
            if (Files.exists(target, NO_LINKS)) throw new FileAlreadyExistsException(target.toString());
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            published = true;
            List<Member> sealedMembers = new ArrayList<Member>(records.size());
            for (Object item : records) {
                Map<String,Object> record = Json.object(item);
                String id = (String) record.get("id");
                Path lambdas = target.resolve((String) record.get("lambdas"));
                Path omission = record.get("omission") == null ? null : target.resolve((String) record.get("omission"));
                sealedMembers.add(new Member(id, lambdas, omission, list(record.get("variables"))));
            }
            return new ModelArchive(target, manifest, sealedMembers, false);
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

    /** Returns only the core inference files (.lambdas, _omission.csv, maxentResults.csv, model.json). */
    List<Object> coreArtifacts() throws IOException {
        List<Object> artifacts = new ArrayList<Object>();
        Map<String,Object> files = Json.object(manifest.get("files"));
        if (legacy) {
            for (String key : Arrays.asList("model.lambdas", "model_omission.csv")) {
                if (files.containsKey(key)) artifacts.add(fileArtifact(key, files));
            }
        } else {
            for (Member member : members) {
                String prefix = "kernels/" + member.id() + "/";
                String lambdas = prefix + "model.lambdas";
                if (files.containsKey(lambdas)) artifacts.add(fileArtifact(lambdas, files));
                String omission = prefix + "model_omission.csv";
                if (files.containsKey(omission)) artifacts.add(fileArtifact(omission, files));
            }
            if (files.containsKey(RESULTS)) artifacts.add(fileArtifact(RESULTS, files));
        }
        artifacts.add(JobStore.artifact(directory.resolve(MANIFEST)));
        return artifacts;
    }

    private Map<String,Object> fileArtifact(String key, Map<String,Object> files) throws IOException {
        Object entry = files.get(key);
        Path file = directory.resolve(key);
        if (entry instanceof String) {
            return JobStore.map("path", file.toString(), "bytes", Files.size(file), "sha256", entry);
        }
        Map<String,Object> identity = copy(Json.object(entry));
        identity.put("path", file.toString());
        return identity;
    }

    private static Map<String,Object> diagnostics(Path raw, Path directory, String species, List<String> names, List<Object> members,
                                                   Map<String,Object> files, Map<String,Object> observations) throws IOException {
        Set<String> missing = new TreeSet<String>();
        Set<String> unavailable = new TreeSet<String>();
        Set<String> reports = new TreeSet<String>();
        Map<String,Object> resources = new TreeMap<String,Object>();
        boolean jackknife = !Boolean.FALSE.equals(observations.get("jackknifeApplicable"));
        boolean responseCurves = !Boolean.FALSE.equals(observations.get("responseCurvesApplicable"));
        boolean plots = !Boolean.FALSE.equals(observations.get("plotsApplicable"));
        boolean writePlotData = !Boolean.FALSE.equals(observations.get("writePlotDataApplicable"));
        boolean singleResponse = responseCurves && !Boolean.FALSE.equals(observations.get("singleVariableResponseApplicable"));
        Map<String,Object> memberObservations = observations.isEmpty() ? Collections.emptyMap() : Json.object(observations.get("members"));
        Set<String> variables = new TreeSet<String>();
        if (!files.containsKey(RESULTS)) missing.add(RESULTS);
        boolean hasTestSamples = false;
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            List<?> dependencies = list(Json.object(members.get(i)).get("variables"));
            for (Object variable : dependencies) variables.add((String) variable);
            expect(files, missing, name + "_sampleAverages.csv", name + "_samplePredictions.csv", name + "_omission.csv");
            expectPlots(files, missing, name, dependencies, plots, responseCurves, writePlotData, singleResponse, jackknife && dependencies.size() > 1);
            reports.add(DIAGNOSTICS + name + ".html");
            Object observed = memberObservations.get(name);
            if (observed != null && ((Number) Json.object(observed).get("testSamples")).intValue() > 0) hasTestSamples = true;
            else if (observed != null) unavailable.add(name + ": test diagnostics (no test samples)");
            if (plots && jackknife && dependencies.size() > 1 && observed != null && ((Number) Json.object(observed).get("testSamples")).intValue() > 0)
                expect(files, missing, "plots/" + name + "_jacknife_test.png", "plots/" + name + "_jacknife_auc.png");
            if (!jackknife || dependencies.size() <= 1) unavailable.add(name + ": jackknife (disabled or fewer than two variables)");
            if (!responseCurves) unavailable.add(name + ": response curves (disabled)");
            else if (!singleResponse) unavailable.add(name + ": single-variable response (product-only settings)");
        }
        if (names.size() > 1 || !names.contains(species)) {
            reports.add(DIAGNOSTICS + species + ".html");
            expectPlots(files, missing, species, variables, plots, responseCurves, writePlotData, singleResponse, jackknife && variables.size() > 1);
            if (plots && jackknife && variables.size() > 1 && hasTestSamples)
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
                                    boolean plots, boolean responseCurves, boolean writePlotData,
                                    boolean singleResponse, boolean jackknife) {
        String prefix = "plots/" + name;
        if (plots) expect(files, missing, prefix + "_roc.png", prefix + "_omission.png");
        if (plots && jackknife) expect(files, missing, prefix + "_jacknife.png");
        if (responseCurves) {
            for (Object variable : variables) {
                expect(files, missing, prefix + "_" + variable + ".png");
                if (writePlotData) expect(files, missing, prefix + "_" + variable + ".dat");
                if (singleResponse) {
                    expect(files, missing, prefix + "_" + variable + "_only.png");
                    if (writePlotData) expect(files, missing, prefix + "_" + variable + "_only.dat");
                }
            }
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

    private static String ownerOf(Set<String> sourceSpecies, String filename) {
        for (int i = filename.length() - 1; i >= 1; i--) {
            char c = filename.charAt(i);
            if (c == '.' || c == '_') {
                String prefix = filename.substring(0, i);
                if (sourceSpecies.contains(prefix)) return prefix;
            }
        }
        return "";
    }

    private static boolean speciesOwns(String species, Set<String> sourceSpecies, String filename) {
        return species.equals(ownerOf(sourceSpecies, filename));
    }

    private static Path copyFile(Path source, String relative, Path target, String destination, Map<String,Object> files) throws IOException {
        return copyFile(source, relative, target, destination, files, null);
    }

    private static Path copyFile(Path source, String relative, Path target, String destination, Map<String,Object> files,
                                 CancellationMonitor cancel) throws IOException {
        if (cancel != null) cancel.check("Model archiving");
        Path from = regular(source, relative);
        Path copy = FilesEx.resolveInside(target, destination);
        Files.createDirectories(copy.getParent());
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        long bytes = 0L;
        int chunks = 0;
        byte[] buffer = new byte[65536];
        try (InputStream in = Files.newInputStream(from);
             OutputStream out = Files.newOutputStream(copy, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                digest.update(buffer, 0, read);
                bytes += read;
                if (cancel != null && (++chunks & 15) == 0) cancel.check("Model archiving");
            }
        }
        files.put(destination, JobStore.map("bytes", bytes, "sha256", hex(digest.digest())));
        return copy;
    }

    private static String hex(byte[] hash) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[hash.length * 2];
        for (int i = 0; i < hash.length; i++) {
            int b = hash[i] & 0xff;
            out[i * 2] = digits[b >>> 4];
            out[i * 2 + 1] = digits[b & 0x0f];
        }
        return new String(out);
    }

    private static Map<String,Object> fileIdentity(Path file) throws IOException {
        return JobStore.map("bytes", Files.size(file), "sha256", FilesEx.sha256(file));
    }

    private static String fileHash(Map<String,Object> files, String filename) {
        return required(Json.object(files.get(filename)), "sha256");
    }

    private static Path verifyFile(Path root, String name, Map<String,Object> files) throws IOException {
        return verifyFile(root, name, files, true);
    }

    private static Path verifyFile(Path root, String name, Map<String,Object> files, boolean verifyDigest) throws IOException {
        if (!files.containsKey(name)) throw new IOException("Missing archive inventory entry: " + name);
        Map<String,Object> identity = Json.object(files.get(name));
        Path file = regular(root, name);
        if (!Json.stringify(Files.size(file)).equals(Json.stringify(identity.get("bytes"))))
            throw new IOException("Archive file checksum or length mismatch: " + name);
        if (verifyDigest && !FilesEx.sha256(file).equals(identity.get("sha256")))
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
        return inventory(root, Integer.MAX_VALUE, null);
    }

    private static List<String> inventory(Path root, int depth) throws IOException {
        return inventory(root, depth, null);
    }

    private static List<String> inventory(Path root, int depth, CancellationMonitor cancel) throws IOException {
        if (!Files.isDirectory(root, NO_LINKS)) throw new IOException("Missing or symlinked directory: " + root);
        List<String> names = new ArrayList<String>();
        int seen = 0;
        try (Stream<Path> paths = Files.walk(root, depth)) {
            Iterator<Path> files = paths.iterator();
            while (files.hasNext()) {
                if (cancel != null && (++seen & 255) == 0) cancel.check("Model archiving");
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
