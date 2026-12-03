package density.backend;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** A product's partial TIFF, block index, and durable publication record. */
final class MatrixOutput {
    final GeoTiffWriter.Layout layout;
    private final Path path, part, index, record;
    private final MatrixRequest.Model model;
    private final MatrixRequest.Product product;
    private final String scenario;
    private final double threshold;
    private GeoTiffWriter writer;
    private Map<String,Object> artifact;

    MatrixOutput(MatrixRequest request, MatrixRequest.Scenario scene, MatrixRequest.Model model, int productIndex,
                 long committed, Path work) throws IOException {
        this.model = model;
        int globalIndex = scene.productIndices[productIndex];
        this.product = request.products.get(globalIndex);
        this.scenario = scene.id;
        this.threshold = model.thresholds[globalIndex];
        layout = scene.layouts[productIndex];
        String name = filename(model.id, scenario, product.id, layout.sampleType);
        path = request.speciesFirst
                ? FilesEx.resolveInside(speciesFolder(request.productDirectory, model.id, scenario), name)
                : FilesEx.resolveInside(request.output, scene.folder + "/species/" + model.id + "/" + name);
        Files.createDirectories(path.getParent());
        part = path.resolveSibling(name + ".part");
        Path modelWork = FilesEx.resolveInside(work, model.id + "/" + product.id + ".idx");
        Files.createDirectories(modelWork.getParent());
        index = modelWork;
        record = index.resolveSibling(product.id + ".json");
        for (Path file : new Path[] {path, part, index, record})
            if (Files.isSymbolicLink(file)) throw new IOException("Symlinked matrix product: " + file);

        if (Files.isRegularFile(record)) {
            if (committed != layout.blockCount) throw new IOException("Published matrix output precedes its checkpoint: " + path);
            artifact = Json.read(record);
            Path visible = Files.isRegularFile(path) ? path : part;
            if (!path.toString().equals(artifact.get("path")) || !Files.isRegularFile(visible)
                    || Files.size(visible) != ((Number) artifact.get("bytes")).longValue()
                    || !FilesEx.sha256(visible).equals(artifact.get("sha256")))
                throw new IOException("Published matrix product checksum mismatch: " + path);
            if (visible.equals(part)) FilesEx.atomicMove(part, path);
        } else {
            if (Files.exists(path)) throw new IOException("Unowned GeoTIFF destination: " + path);
            if (committed == 0) {
                // There is no durable prefix. A killed process may have left a short initial header.
                Files.deleteIfExists(part);
                Files.deleteIfExists(index);
            }
            writer = new GeoTiffWriter(part, index, layout, committed);
            if (committed > 0) writer.verifyPrefix();
        }
    }

    private static String filename(String model, String scenario, String product, GeoTiffWriter.SampleType sampleType) {
        return model + "_" + scenario + "_" + product + "_" + sampleType.name().toLowerCase(Locale.ROOT) + ".tif";
    }

    static Path speciesFolder(Path root, String model, String scenario) throws IOException {
        return new JobStore(FilesEx.resolveInside(root, model + "/projections/" + scenario)).directory;
    }

    static void validateSpeciesFolders(MatrixRequest request, String owner) throws IOException {
        for (Path folder : request.speciesProductFolders) validateFolder(folder, owner);
    }

    private static Path marker(Path folder, String owner) { return folder.resolve(".matrix-owner-" + owner); }

    private static void validateFolder(Path folder, String owner) throws IOException {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) {
            writableAncestor(folder);
            return;
        }
        if (Files.isRegularFile(marker(folder, owner), LinkOption.NOFOLLOW_LINKS) && Files.isWritable(folder)) return;
        if (Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS) && Files.isWritable(folder)) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
                if (!entries.iterator().hasNext()) return;
            }
        }
        throw new IOException("Projection destination is not writable or belongs to another job: " + folder);
    }

    static Path writableAncestor(Path directory) throws IOException {
        Path parent = directory;
        while (parent != null && Files.notExists(parent)) parent = parent.getParent();
        if (parent == null || !Files.isDirectory(parent) || !Files.isWritable(parent))
            throw new IOException("Output directory or nearest existing parent is not writable: " + directory);
        return parent;
    }

    static void claimSpeciesFolders(MatrixRequest request, String owner) throws IOException {
        if (!request.speciesFirst) return;
        Files.createDirectories(request.productDirectory);
        Path lock = FilesEx.resolveInside(request.productDirectory, ".matrix-products.lock");
        if (Files.isSymbolicLink(lock)) throw new IOException("Symlinked projection destination lock: " + lock);
        try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = MatrixProjection.acquire(channel)) {
            validateSpeciesFolders(request, owner);
            for (Path folder : request.speciesProductFolders) {
                Files.createDirectories(folder);
                Path marker = marker(folder, owner);
                if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) Files.createFile(marker);
            }
        }
    }

    /** Verify external products against the immutable job request without needing any input files. */
    static Set<Path> speciesArtifacts(Path job, Map<String,Object> request) throws IOException {
        Path root = MatrixRequest.productDirectory(request, job, true);
        String owner = MatrixProjection.fingerprint(request);
        String scale = (String) request.getOrDefault("outputScale", "cloglog");
        PipelineProductProfile profile = PipelineProductProfile.parse(request.get("productProfile"), scale);
        Set<Path> expected = new HashSet<Path>();
        Map<String,Map<String,Object>> productById = new java.util.LinkedHashMap<String,Map<String,Object>>();
        for (Object productEntry : MatrixRequest.list(request, "products")) {
            Map<String,Object> product = Json.object(productEntry);
            String id = MatrixRequest.safeId(product.get("id"), "product id");
            productById.put(id, product);
        }
        for (Object modelEntry : MatrixRequest.list(request, "models")) {
            String model = MatrixRequest.safeId(Json.object(modelEntry).get("id"), "model id");
            for (Object scenarioEntry : MatrixRequest.list(request, "scenarios")) {
                Map<String,Object> scenarioMap = Json.object(scenarioEntry);
                String scenario = MatrixRequest.safeId(scenarioMap.get("id"), "scenario id");
                Path folder = speciesFolder(root, model, scenario);
                if (!Files.isRegularFile(marker(folder, owner), LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Missing projection destination ownership record: " + folder);
                Iterable<Map<String,Object>> chosenProducts;
                if (scenarioMap.containsKey("productIds")) {
                    java.util.List<Map<String,Object>> subset = new java.util.ArrayList<Map<String,Object>>();
                    for (Object pidObj : MatrixRequest.list(scenarioMap, "productIds")) {
                        String pid = MatrixRequest.string(pidObj, "scenario productId");
                        Map<String,Object> found = productById.get(pid);
                        if (found == null) throw new IOException("Unknown productId in scenario " + scenario + ": " + pid);
                        subset.add(found);
                    }
                    chosenProducts = subset;
                } else {
                    chosenProducts = productById.values();
                }
                for (Map<String,Object> product : chosenProducts) {
                    String id = MatrixRequest.safeId(product.get("id"), "product id");
                    MatrixRequest.Kind kind = MatrixRequest.Kind.valueOf(((String) product.get("kind")).toUpperCase(Locale.ROOT));
                    String name = filename(model, scenario, id, MatrixRequest.Product.type(kind, profile));
                    expected.add(FilesEx.resolveInside(folder, name));
                }
            }
        }
        return expected;
    }

    void append(long block, byte[] bytes) throws IOException { writer.append(block, bytes); }
    void force() throws IOException { if (writer != null) writer.force(); }

    Map<String,Object> publish() throws IOException {
        if (artifact != null) return artifact;
        writer.finish();
        try (GeoTiffWindowSource source = new GeoTiffWindowSource(part, Long.MAX_VALUE)) {
            if (!layout.geometry.alignedWith(source.geometry()) || source.nativeBlocks() != layout.blockCount)
                throw new IOException("Final GeoTIFF structure mismatch: " + part);
        }
        artifact = JobStore.map("path", path.toString(), "bytes", Files.size(part), "sha256", FilesEx.sha256(part),
                "format", "geotiff", "scenarioId", scenario, "modelId", model.id, "productId", product.id,
                "kind", product.kind.name().toLowerCase(Locale.ROOT),
                "statistic", product.statistic.name().toLowerCase(Locale.ROOT),
                "threshold", Double.isFinite(threshold) ? threshold : null, "noData", layout.noData,
                "sampleType", layout.sampleType.name(), "codec", layout.compression.name());
        FilesEx.writeJson(record, artifact);
        FilesEx.atomicMove(part, path);
        return artifact;
    }
}
