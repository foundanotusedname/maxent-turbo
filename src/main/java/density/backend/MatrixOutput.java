package density.backend;

import java.io.IOException;
import java.nio.file.*;
import java.util.Locale;
import java.util.Map;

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
        this.product = request.products.get(productIndex);
        this.scenario = scene.id;
        this.threshold = model.thresholds[productIndex];
        layout = scene.layouts[productIndex];
        String name = model.id + "_" + scenario + "_" + product.id + "_"
                + layout.sampleType.name().toLowerCase(Locale.ROOT) + ".tif";
        path = FilesEx.resolveInside(request.output, scene.folder + "/species/" + model.id + "/" + name);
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
