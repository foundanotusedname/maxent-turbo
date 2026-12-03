package density.backend;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Resolved matrix inputs, model members and output geometry. Has no write side effects. */
final class MatrixRequest {
    enum Statistic { MEAN, STD, MEMBER }
    enum Kind { CONTINUOUS, CLAMPING, BINARY }
    static final String PRIOR = "\u0000prior";

    final Map<String,Object> request;
    final Path output, productDirectory, inputSeals;
    final List<Model> models = new ArrayList<Model>();
    final List<Scenario> scenarios = new ArrayList<Scenario>();
    final List<Product> products = new ArrayList<Product>();
    final List<Path> speciesProductFolders = new ArrayList<Path>();
    final PipelineProductProfile profile;
    final String outputScale, verification;
    final int memoryMiB, parallelism, workerHeapMiB;
    final int summaryProduct;
    final boolean clamp, speciesFirst;
    final long modelBytes;

    MatrixRequest(Map<String,Object> raw, int heapMiB) throws IOException {
        request = JobStore.copy(raw);
        keys(request, "schemaVersion", "outputDirectory", "outputLayout", "productDirectory", "scenarios", "models", "products",
                "memoryBudgetMiB", "parallelism", "outputScale", "productProfile", "inputVerification", "sourceSealDirectory");
        if (!"1".equals(Json.stringify(request.get("schemaVersion")))) throw new IllegalArgumentException("Expected matrix schemaVersion 1");
        output = new JobStore(JobStore.path(request, "outputDirectory")).directory;
        speciesFirst = speciesFirst(request);
        productDirectory = productDirectory(request, output, speciesFirst);
        inputSeals = request.containsKey("sourceSealDirectory")
                ? new JobStore(JobStore.path(request, "sourceSealDirectory")).directory : null;
        if (inputSeals != null && !Files.isDirectory(inputSeals))
            throw new IllegalArgumentException("Missing sourceSealDirectory: " + inputSeals);
        memoryMiB = budget(request);
        workerHeapMiB = Math.min(heapMiB, maxHeap(memoryMiB));
        parallelism = JobService.integer(request.getOrDefault("parallelism", 1), "parallelism", 1, 128);
        outputScale = choice(request.getOrDefault("outputScale", "cloglog"), "outputScale", "raw", "logistic", "cloglog", "cumulative");
        profile = PipelineProductProfile.parse(request.get("productProfile"), outputScale);
        verification = choice(request.getOrDefault("inputVerification", "blocks"), "inputVerification", "none", "blocks", "sha256");

        Set<String> productIds = new HashSet<String>();
        for (Object value : list(request, "products")) products.add(new Product(Json.object(value), this, productIds));
        int summary = -1;
        if (profile == PipelineProductProfile.LEGACY) {
            for (int i = 0; i < products.size(); i++) {
                Product product = products.get(i);
                if (product.kind == Kind.BINARY && product.statistic == Statistic.MEAN) { summary = i; break; }
            }
        }
        summaryProduct = summary;
        clamp = summaryProduct >= 0 || products.stream().anyMatch(p -> p.kind == Kind.CLAMPING);

        Set<String> modelIds = new HashSet<String>();
        Map<Path,ModelArchive> archives = new HashMap<Path,ModelArchive>();
        Set<String> variables = new TreeSet<String>();
        List<Path> inputs = new ArrayList<Path>();
        if (inputSeals != null) inputs.add(inputSeals);
        long parsedBytes = 0;
        int maxMembers = 1;
        for (Object value : list(request, "models")) {
            Model model = new Model(Json.object(value), this, modelIds, archives);
            models.add(model);
            inputs.add(model.path);
            for (ModelArchive.Member member : model.members) {
                variables.addAll(member.variables());
                // Parsed features, lambda/feature arrays, cumulative table and JVM objects.
                parsedBytes += 8L * Files.size(member.lambdas()) + 16384 + (summaryProduct >= 0 ? 80008 : 0);
                if (member.omission() != null && "cumulative".equals(outputScale)) parsedBytes += 4L * Files.size(member.omission());
            }
            maxMembers = Math.max(maxMembers, model.members.size());
        }
        modelBytes = parsedBytes;
        Set<String> scenarioIds = new HashSet<String>(), paths = new HashSet<String>();
        for (Object value : list(request, "scenarios")) {
            Scenario scenario = new Scenario(Json.object(value), this, scenarioIds, variables, inputs, maxMembers);
            if (!paths.add(scenario.folder.toLowerCase(Locale.ROOT))) throw new IllegalArgumentException("Conflicting scenario output folder: " + scenario.folder);
            scenarios.add(scenario);
        }
        JobStore.separate(output, inputs);
        if (speciesFirst) {
            inputs.addAll(JobStore.inputs("matrix-project", request));
            for (Scenario scenario : scenarios) for (Model model : models) {
                Path folder = MatrixOutput.speciesFolder(productDirectory, model.id, scenario.id);
                JobStore.separate(folder, inputs);
                if (!productDirectory.equals(output) && (folder.startsWith(output) || output.startsWith(folder)))
                    throw new IllegalArgumentException("Projection destination overlaps the job directory: " + folder);
                speciesProductFolders.add(folder);
            }
        }
    }

    static boolean speciesFirst(Map<String,Object> request) {
        return "species-first".equals(choice(request.getOrDefault("outputLayout", "scenario-first"), "outputLayout",
                "scenario-first", "species-first"));
    }

    static Path productDirectory(Map<String,Object> request, Path output, boolean speciesFirst) throws IOException {
        if (!request.containsKey("productDirectory")) return output;
        if (!speciesFirst) throw new IllegalArgumentException("productDirectory requires outputLayout species-first");
        Path root = new JobStore(JobStore.path(request, "productDirectory")).directory;
        if (!root.equals(output) && root.startsWith(output))
            throw new IllegalArgumentException("productDirectory must be outside the job directory or equal to it: " + root);
        return root;
    }

    static int budget(Map<String,Object> request) {
        return JobService.integer(request.getOrDefault("memoryBudgetMiB", 768), "memoryBudgetMiB", 32, 65536);
    }

    static int maxHeap(int memoryMiB) {
        // The worker heap shares the budget with the launcher, code cache, thread stacks,
        // native codecs and allocator overhead measured on the full-width global grid.
        int headroom = Math.max(112, Math.min(256, (int) Math.ceil(memoryMiB * .28)));
        return Math.max(32, memoryMiB - headroom);
    }

    Map<String,Object> description() {
        List<Object> items = new ArrayList<Object>();
        List<Object> modelItems = new ArrayList<Object>();
        long totalProducts = 0;
        for (Scenario scenario : scenarios) {
            items.add(scenario.description());
            totalProducts += (long) models.size() * scenario.products.size();
        }
        for (Model model : models) modelItems.add(JobStore.map("id", model.id, "packageId", model.archive.packageId(),
                "members", model.memberIds(), "variables", model.dependencies(), "effectiveOptions", model.options));
        Map<String,Object> result = JobStore.map("schemaVersion", 1, "outputDirectory", output.toString(), "outputScale", outputScale,
                "productProfile", profile == PipelineProductProfile.LEGACY ? "legacy-uint16" : "native-float32",
                "memoryBudgetMiB", memoryMiB, "workerHeapMiB", workerHeapMiB, "parallelism", parallelism,
                "modelBytes", modelBytes, "productCount", totalProducts,
                "scenarios", items, "models", modelItems, "inputVerification", verification);
        if (speciesFirst) {
            result.put("outputLayout", "species-first");
            result.put("productDirectory", productDirectory.toString());
        }
        return result;
    }

    final class Scenario {
        final String id, folder;
        final Map<String,SharedScenarioSource.Layer> layers = new LinkedHashMap<String,SharedScenarioSource.Layer>();
        final Map<Path,SharedScenarioSource.Layer> distinct = new LinkedHashMap<Path,SharedScenarioSource.Layer>();
        final List<Product> products;
        final int[] productIndices;
        final int summaryProduct;
        final boolean clamp;
        final GridGeometry grid;
        final StripPlanner strips;
        final GeoTiffWriter.Layout[] layouts;
        final double maximumAlignmentOffset;
        final long nativeBlocks;

        Scenario(Map<String,Object> value, MatrixRequest request, Set<String> ids, Set<String> required,
                 List<Path> inputs, int maxMembers) throws IOException {
            keys(value, "id", "layers", "prior", "epsg", "projectedCrs", "legacyPath", "productIds");
            id = uniqueId(value.get("id"), "scenario id", ids);
            Map<String,Object> named = Json.object(value.get("layers"));
            if (!named.keySet().containsAll(required)) {
                Set<String> absent = new TreeSet<String>(required);
                absent.removeAll(named.keySet());
                throw new IllegalArgumentException("Scenario " + id + " lacks variables " + absent);
            }
            if (value.containsKey("productIds")) {
                Map<String,Integer> byId = new LinkedHashMap<String,Integer>();
                for (int i = 0; i < request.products.size(); i++) byId.put(request.products.get(i).id, i);
                List<?> selected = list(value, "productIds");
                List<Product> chosen = new ArrayList<Product>(selected.size());
                int[] indices = new int[selected.size()];
                Set<String> seen = new HashSet<String>();
                for (int i = 0; i < selected.size(); i++) {
                    String pid = string(selected.get(i), "scenario productId");
                    Integer globalIdx = byId.get(pid);
                    if (globalIdx == null) throw new IllegalArgumentException("Scenario " + id + " references unknown productId: " + pid);
                    if (!seen.add(pid)) throw new IllegalArgumentException("Scenario " + id + " duplicates productId: " + pid);
                    chosen.add(request.products.get(globalIdx.intValue()));
                    indices[i] = globalIdx.intValue();
                }
                this.products = Collections.unmodifiableList(chosen);
                this.productIndices = indices;
            } else {
                this.products = Collections.unmodifiableList(new ArrayList<Product>(request.products));
                int[] indices = new int[request.products.size()];
                for (int i = 0; i < indices.length; i++) indices[i] = i;
                this.productIndices = indices;
            }
            int localSummary = -1;
            if (profile == PipelineProductProfile.LEGACY) {
                for (int i = 0; i < this.products.size(); i++) {
                    Product product = this.products.get(i);
                    if (product.kind == Kind.BINARY && product.statistic == Statistic.MEAN) { localSummary = i; break; }
                }
            }
            summaryProduct = localSummary;
            clamp = summaryProduct >= 0 || this.products.stream().anyMatch(p -> p.kind == Kind.CLAMPING);
            int scenarioProductBytes = 0;
            for (Product product : this.products) scenarioProductBytes = Math.addExact(scenarioProductBytes, product.bytes(profile));

            int epsg = value.containsKey("epsg") ? JobService.integer(value.get("epsg"), "epsg", 1024, 32766) : 0;
            boolean projected = bool(value, "projectedCrs", false);
            if (request.speciesFirst && value.containsKey("legacyPath"))
                throw new IllegalArgumentException("legacyPath requires the scenario-first output layout");
            folder = value.containsKey("legacyPath") ? folder(value.get("legacyPath")) : "scenarios/" + id;
            if (required.isEmpty()) throw new IllegalArgumentException("Model requires at least one environmental variable");
            for (String name : required) add(name, JobStore.path(named, name), epsg, projected);
            if (value.containsKey("prior")) add(PRIOR, JobStore.path(value, "prior"), epsg, projected);
            grid = layers.values().iterator().next().geometry;
            double maxOffset = 0;
            long readerBytes = 0;
            long blocks = 0;
            for (SharedScenarioSource.Layer layer : distinct.values()) {
                double offset = grid.maxPixelOffset(layer.geometry);
                if (!(offset <= 1e-8)) throw new IOException("Misaligned climate layer in " + id + ": " + layer.path + " (offset " + offset + " pixels)");
                maxOffset = Math.max(maxOffset, offset);
                readerBytes = Math.addExact(readerBytes, layer.readerBytes + 32768);
                blocks = Math.addExact(blocks, layer.nativeBlocks);
                inputs.addAll(layer.files);
            }
            nativeBlocks = blocks;
            maximumAlignmentOffset = maxOffset;
            // The planned worker heap is lower than the whole-process budget on every supported JVM.
            int effective = Math.min(memoryMiB, (int) (workerHeapMiB * 0.85) + 112);
            strips = StripPlanner.plan(grid, effective, parallelism, models.size(), distinct.size(),
                    maxMembers, this.products.size(), scenarioProductBytes, readerBytes, modelBytes);
            GridGeometry productGrid = profile.outputGrid(grid);
            layouts = new GeoTiffWriter.Layout[this.products.size()];
            for (int i = 0; i < layouts.length; i++) {
                Product p = this.products.get(i);
                layouts[i] = new GeoTiffWriter.Layout(productGrid, p.type(profile), p.codec, p.level,
                        strips.width, strips.height, p.noData(profile, distinct.values()), p.forceBigTiff, profile.tags(), p.predictor);
            }
        }

        private void add(String name, Path path, int epsg, boolean projected) throws IOException {
            Path real = path.toRealPath();
            SharedScenarioSource.Layer layer = distinct.get(real);
            if (layer == null) {
                layer = new SharedScenarioSource.Layer(real, epsg, projected);
                distinct.put(real, layer);
            }
            layers.put(name, layer);
        }

        Map<String,Object> description() {
            Map<String,Object> bound = new LinkedHashMap<String,Object>();
            for (Map.Entry<String,SharedScenarioSource.Layer> entry : layers.entrySet())
                bound.put(PRIOR.equals(entry.getKey()) ? "prior" : entry.getKey(), entry.getValue().metadata());
            List<Object> outputs = new ArrayList<Object>();
            for (int i = 0; i < layouts.length; i++) {
                GeoTiffWriter.Layout layout = layouts[i];
                outputs.add(JobStore.map("id", this.products.get(i).id, "type", layout.sampleType.name(),
                        "codec", layout.compression.name(), "noData", layout.noData, "bigTiff", layout.bigTiff,
                        "predictor", layout.predictor));
            }
            return JobStore.map("id", id, "folder", folder, "grid", SharedScenarioSource.geometry(layouts[0].geometry),
                    "sourceGrid", SharedScenarioSource.geometry(grid), "inputs", bound,
                    "maximumAlignmentOffsetPixels", maximumAlignmentOffset, "nativeBlocks", nativeBlocks,
                    "uniquePhysicalInputs", distinct.size(), "blockRows", strips.height, "blockColumns", strips.width,
                    "blockCount", layouts[0].blockCount, "modelBatchSize", strips.batchSize,
                    "estimatedPeakBytes", strips.estimatedPeakBytes, "nativeReaderBytes", strips.sourceBytes,
                    "windowBufferBytes", strips.bufferBytes, "products", outputs);
        }
    }

    static final class Model {
        final String id;
        final Path path;
        final ModelArchive archive;
        final List<ModelArchive.Member> members = new ArrayList<ModelArchive.Member>();
        final Map<String,Object> options;
        final int[] productMembers;
        final double[] thresholds;

        Model(Map<String,Object> value, MatrixRequest parent, Set<String> ids, Map<Path,ModelArchive> archives) throws IOException {
            keys(value, "id", "package", "members", "reducer", "predictionOptions");
            id = uniqueId(value.get("id"), "model id", ids);
            path = JobStore.path(value, "package").toRealPath();
            ModelArchive prior = archives.get(path);
            if (prior == null) {
                prior = ModelArchive.open(path);
                archives.put(path, prior);
            }
            archive = prior;
            if (value.containsKey("members")) {
                Set<String> seen = new HashSet<String>();
                for (Object memberId : list(value, "members")) {
                    String member = string(memberId, "selected member");
                    if (!seen.add(member)) throw new IllegalArgumentException("Duplicate selected member: " + member);
                    archive.member(member);
                }
                for (ModelArchive.Member member : archive.members()) if (seen.contains(member.id())) members.add(member);
            } else members.addAll(archive.members());
            if (members.isEmpty()) throw new IllegalArgumentException("No model members for " + id);
            choice(value.getOrDefault("reducer", "pipeline-float32-v1"), "reducer", "pipeline-float32-v1");
            Map<String,Object> overrides = new LinkedHashMap<String,Object>(archive.predictionDefaults());
            if (value.containsKey("predictionOptions")) overrides.putAll(Json.object(value.get("predictionOptions")));
            overrides.put("outputformat", parent.outputScale);
            options = ModelBundle.validateDefaults(overrides);
            if ("cumulative".equals(parent.outputScale)) for (ModelArchive.Member member : members)
                if (member.omission() == null) throw new IllegalArgumentException("Missing cumulative table: " + id + "/" + member.id());

            productMembers = new int[parent.products.size()];
            thresholds = new double[parent.products.size()];
            Arrays.fill(productMembers, -1);
            Arrays.fill(thresholds, Double.NaN);
            for (int i = 0; i < parent.products.size(); i++) {
                Product product = parent.products.get(i);
                if (product.statistic == Statistic.MEMBER) {
                    productMembers[i] = memberIds().indexOf(product.member);
                    if (productMembers[i] < 0) throw new IllegalArgumentException("Product " + product.id + " requires selected member " + product.member + " for " + id);
                }
                if (product.kind == Kind.BINARY) thresholds[i] = product.threshold(this);
            }
        }

        List<String> memberIds() {
            List<String> names = new ArrayList<String>();
            for (ModelArchive.Member member : members) names.add(member.id());
            return names;
        }

        Set<String> dependencies() {
            Set<String> vars = new TreeSet<String>();
            for (ModelArchive.Member member : members) vars.addAll(member.variables());
            return vars;
        }
    }

    static final class Product {
        final String id, member, thresholdRule;
        final Kind kind;
        final Statistic statistic;
        final GeoTiffWriter.Compression codec;
        final int level, predictor;
        final boolean forceBigTiff;
        final Float noData;
        private final String thresholdScale;
        private final Double absoluteThreshold;

        Product(Map<String,Object> value, MatrixRequest request, Set<String> ids) {
            keys(value, "id", "kind", "statistic", "member", "format", "codec", "level", "threshold", "noData", "predictor", "forceBigTiff");
            id = uniqueId(value.get("id"), "product id", ids);
            kind = Kind.valueOf(choice(value.get("kind"), "kind", "continuous", "clamping", "binary").toUpperCase(Locale.ROOT));
            String defaultStatistic = value.containsKey("member") ? "member" : "mean";
            statistic = Statistic.valueOf(choice(value.getOrDefault("statistic", defaultStatistic), "statistic", "mean", "std", "member").toUpperCase(Locale.ROOT));
            member = statistic == Statistic.MEMBER ? string(value.get("member"), "member") : null;
            if (member == null && value.containsKey("member")) throw new IllegalArgumentException("member requires statistic=member");
            choice(value.getOrDefault("format", "geotiff"), "format", "geotiff");
            codec = GeoTiffWriter.Compression.valueOf(choice(value.getOrDefault("codec", "deflate"), "codec", "deflate", "lzw", "none").toUpperCase(Locale.ROOT));
            level = JobService.integer(value.getOrDefault("level", 1), "level", 0, 9);
            predictor = JobService.integer(value.getOrDefault("predictor", 1), "predictor", 1, 3);
            forceBigTiff = bool(value, "forceBigTiff", false);
            if (value.containsKey("noData")) {
                if (kind == Kind.BINARY || request.profile == PipelineProductProfile.LEGACY)
                    throw new IllegalArgumentException("This product has a fixed NoData marker");
                noData = (float) number(value.get("noData"), "noData");
                if (!Float.isFinite(noData)) throw new IllegalArgumentException("NoData exceeds Float32 range");
            } else noData = null;
            Object threshold = value.get("threshold");
            thresholdScale = request.outputScale;
            if (kind != Kind.BINARY) {
                if (value.containsKey("threshold")) throw new IllegalArgumentException("Only binary products use a threshold");
                thresholdRule = null;
                absoluteThreshold = null;
            } else if (threshold instanceof Map) {
                Map<String,Object> options = Json.object(threshold);
                if (options.containsKey("value")) {
                    keys(options, "value", "scale");
                    absoluteThreshold = parseAbsoluteThreshold(options.get("value"));
                    if (absoluteThreshold == null) throw new IllegalArgumentException("Expected numeric threshold value");
                    thresholdRule = "absolute";
                } else {
                    keys(options, "rule", "scope", "scale");
                    thresholdRule = ThresholdArchive.normalizedRule(string(options.get("rule"), "threshold rule"));
                    absoluteThreshold = null;
                    if (options.containsKey("scope"))
                        choice(options.get("scope"), "threshold scope", statistic == Statistic.MEMBER ? "member" : "species-average");
                }
                if (options.containsKey("scale")) choice(options.get("scale"), "threshold scale", thresholdScale);
            } else {
                absoluteThreshold = parseAbsoluteThreshold(threshold);
                thresholdRule = absoluteThreshold == null
                        ? ThresholdArchive.normalizedRule(string(threshold, "threshold rule or numeric threshold")) : "absolute";
            }
        }

        double threshold(Model model) {
            if (absoluteThreshold != null) return absoluteThreshold;
            String thresholdMember = member;
            if (statistic == Statistic.MEAN && model.members.size() == 1) thresholdMember = model.members.get(0).id();
            String scope = thresholdMember == null ? "species-average" : "member";
            Double value = model.archive.threshold(thresholdRule, scope, thresholdScale, thresholdMember);
            if (value == null) {
                String row = thresholdMember == null ? model.archive.speciesId() + " (average)" : thresholdMember;
                throw new IllegalArgumentException("Threshold unavailable for " + model.id + " in maxentResults.csv (" + row
                        + "): " + thresholdRule + "/" + thresholdScale);
            }
            return value;
        }

        private static Double parseAbsoluteThreshold(Object value) {
            double parsed;
            if (value instanceof Number) parsed = ((Number) value).doubleValue();
            else if (value instanceof String) {
                try { parsed = Double.parseDouble((String) value); }
                catch (NumberFormatException rule) { return null; }
            } else return null;
            if (!(Double.isFinite(parsed) && parsed >= 0))
                throw new IllegalArgumentException("Expected finite nonnegative threshold value: " + value);
            return parsed == 0 ? 0d : parsed;
        }

        GeoTiffWriter.SampleType type(PipelineProductProfile profile) {
            return type(kind, profile);
        }

        static GeoTiffWriter.SampleType type(Kind kind, PipelineProductProfile profile) {
            if (profile == PipelineProductProfile.LEGACY) return GeoTiffWriter.SampleType.UINT16;
            return kind == Kind.BINARY ? GeoTiffWriter.SampleType.UINT8 : GeoTiffWriter.SampleType.FLOAT32;
        }

        int bytes(PipelineProductProfile profile) { return type(profile).bytes; }

        String noData(PipelineProductProfile profile, Collection<SharedScenarioSource.Layer> sources) {
            if (profile == PipelineProductProfile.LEGACY) return "65535";
            if (kind == Kind.BINARY) return "255";
            if (noData != null) return Float.toString(noData);
            String common = null;
            for (SharedScenarioSource.Layer layer : sources) {
                if (layer.noData == null || (common != null && !common.equals(layer.noData))) return "-9999";
                common = layer.noData;
            }
            if (common != null) {
                try {
                    float v = Float.parseFloat(common);
                    if (Float.isFinite(v) && v < 0) return Float.toString(v);
                } catch (NumberFormatException ignored) { }
            }
            return "-9999";
        }
    }

    private static String folder(Object value) {
        String name = string(value, "legacyPath");
        String[] parts = name.split("/", -1);
        if (parts.length != 3) throw new IllegalArgumentException("legacyPath requires period/scenario/model");
        for (String part : parts) safeId(part, "legacyPath component");
        return name;
    }

    static String safeId(Object value, String label) {
        String name = string(value, label);
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}") || name.endsWith(".") ||
                name.toUpperCase(Locale.ROOT).matches("(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?"))
            throw new IllegalArgumentException("Invalid " + label + ": " + name);
        return name;
    }

    static String uniqueId(Object value, String label, Set<String> seen) {
        String name = safeId(value, label);
        if (!seen.add(name.toLowerCase(Locale.ROOT))) throw new IllegalArgumentException("Duplicate " + label + ": " + name);
        return name;
    }

    static List<?> list(Map<String,Object> values, String key) {
        Object value = values.get(key);
        if (!(value instanceof List) || ((List<?>) value).isEmpty()) throw new IllegalArgumentException("Expected nonempty " + key + " array");
        return (List<?>) value;
    }

    static boolean bool(Map<String,Object> values, String key, boolean defaultValue) {
        Object value = values.getOrDefault(key, defaultValue);
        if (!(value instanceof Boolean)) throw new IllegalArgumentException("Expected boolean: " + key);
        return (Boolean) value;
    }

    private static double number(Object value, String label) {
        if (!(value instanceof Number) || !Double.isFinite(((Number) value).doubleValue())) throw new IllegalArgumentException("Expected finite " + label);
        return ((Number) value).doubleValue();
    }

    static String string(Object value, String label) {
        if (!(value instanceof String) || ((String) value).trim().isEmpty()) throw new IllegalArgumentException("Expected " + label);
        return (String) value;
    }

    private static String choice(Object value, String label, String... choices) {
        if (!Arrays.asList(choices).contains(value)) throw new IllegalArgumentException(label + " must be one of " + Arrays.toString(choices) + ": " + value);
        return (String) value;
    }

    private static void keys(Map<String,Object> values, String... allowed) {
        Set<String> extra = new TreeSet<String>(values.keySet());
        extra.removeAll(Arrays.asList(allowed));
        if (!extra.isEmpty()) throw new IllegalArgumentException("Unknown matrix fields: " + extra);
    }
}
