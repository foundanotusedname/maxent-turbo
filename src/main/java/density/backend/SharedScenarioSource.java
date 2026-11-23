package density.backend;

import density.MatrixMxeSource;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.Callable;

/** One reader per physical layer, shared among every model in a scenario. */
final class SharedScenarioSource implements AutoCloseable {
    static final class Layer {
        final Path path;
        final GridGeometry geometry;
        final boolean mxe;
        final long readerBytes, nativeBlocks;
        final String noData;
        final List<Path> files;

        Layer(Path path, int epsg, boolean projected) throws IOException {
            this.path = path.toRealPath();
            String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
            mxe = name.endsWith(".mxe");
            if (mxe) {
                int code = epsg;
                Path prj = path.resolveSibling(path.getFileName().toString().replaceFirst("(?i)\\.mxe$", ".prj"));
                files = new ArrayList<Path>();
                files.add(this.path);
                if (Files.isRegularFile(prj)) {
                    if (Files.size(prj) > 1048576) throw new IOException("Oversized CRS sidecar: " + prj);
                    String wkt = new String(Files.readAllBytes(prj), StandardCharsets.UTF_8);
                    java.util.regex.Matcher authority = java.util.regex.Pattern.compile(
                            "(?i)EPSG(?::|[\"']?\\s*,\\s*[\"']?)\\s*(\\d+)").matcher(wkt);
                    int detected = 0;
                    while (authority.find()) detected = Integer.parseInt(authority.group(1));
                    if (detected != 0) {
                        if (code != 0 && code != detected) throw new IOException("MXE CRS conflicts with request: " + path);
                        code = detected;
                        projected = wkt.trim().toUpperCase(Locale.ROOT).startsWith("PROJ");
                    }
                    files.add(prj.toRealPath());
                }
                try (MatrixMxeSource reader = new MatrixMxeSource(this.path, code, projected, null)) {
                    geometry = reader.geometry();
                    noData = reader.noData();
                }
                readerBytes = 256L * 1024;
                nativeBlocks = 0;
            } else {
                if (!name.endsWith(".tif") && !name.endsWith(".tiff"))
                    throw new IllegalArgumentException("Expected a GeoTIFF or MXE raster: " + this.path);
                try (GeoTiffWindowSource reader = new GeoTiffWindowSource(this.path, Long.MAX_VALUE, null, epsg, projected)) {
                    geometry = reader.geometry();
                    noData = reader.noData() == null ? null : reader.noData().toString();
                    int bandRows = (int) Math.min(geometry.height, (long) reader.blockHeight() + 15);
                    readerBytes = Math.addExact(reader.minimumReadBytes(), reader.nativeBandBytes(0, bandRows));
                    nativeBlocks = reader.nativeBlocks();
                    Set<Path> related = new LinkedHashSet<Path>();
                    related.add(this.path);
                    related.addAll(reader.relatedFiles());
                    files = new ArrayList<Path>(related);
                }
            }
        }

        Map<String,Object> metadata() {
            return JobStore.map("path", path.toString(), "grid", geometry(geometry), "noData", noData,
                    "nativeBlocks", Long.toString(nativeBlocks));
        }

        List<Object> stamps() throws IOException {
            List<Object> result = new ArrayList<Object>(files.size());
            for (Path file : files) {
                BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
                result.add(JobStore.map("path", file.toString(), "bytes", attrs.size(),
                        "modified", attrs.lastModifiedTime().toString(), "fileKey", String.valueOf(attrs.fileKey())));
            }
            return result;
        }
    }

    static Map<String,Object> geometry(GridGeometry grid) {
        return JobStore.map("width", grid.width, "height", grid.height, "epsg", grid.epsg,
                "projected", grid.projected, "pixelIsPoint", grid.pixelIsPoint, "transform",
                Arrays.asList(grid.xScale, grid.xShear, grid.originX, grid.yShear, grid.yScale, grid.originY));
    }

    static final class Seal {
        final Layer layer;
        final String identity;
        final Path index;
        private final String stamps;
        final long auditBytes;
        final boolean reused;

        private Seal(Layer layer, String identity, Path index, String stamps, long auditBytes, boolean reused) {
            this.layer = layer;
            this.identity = identity;
            this.index = index;
            this.stamps = stamps;
            this.auditBytes = auditBytes;
            this.reused = reused;
        }

        static Seal open(Layer layer, Path directory, Path shared, boolean fullFiles, boolean verifyAll) throws IOException {
            String metadata = Json.stringify(layer.metadata());
            String name = sha(metadata);
            if (!Files.exists(directory.resolve(name + ".json")) && shared != null && Files.isRegularFile(shared.resolve(name + ".json")))
                directory = shared;
            Path index = directory.resolve(name + ".blocks");
            Path manifest = directory.resolve(name + ".json");
            if (Files.isSymbolicLink(index) || Files.isSymbolicLink(manifest)) throw new IOException("Symlinked source seal");
            String stamps = Json.stringify(layer.stamps());
            if (Files.isRegularFile(manifest)) {
                Map<String,Object> old = FilesEx.readJson(manifest);
                if (!metadata.equals(old.get("metadata")) || !stamps.equals(old.get("stamps"))
                        || !Boolean.valueOf(fullFiles || layer.mxe).equals(old.get("fullFiles")))
                    throw new IOException("Sealed matrix input changed: " + layer.path);
                String indexHash = layer.mxe ? "" : validatedIndex(layer, index);
                if (!indexHash.equals(old.get("indexSha256"))) throw new IOException("Source block seal changed: " + index);
                String identity = identity(metadata, indexHash, old.get("fileDigests"));
                if (!identity.equals(old.get("identity"))) throw new IOException("Source seal identity mismatch: " + manifest);
                long bytes = 0;
                if (verifyAll || fullFiles || layer.mxe) {
                    if (fullFiles || layer.mxe) {
                        Map<String,Object> digests = new LinkedHashMap<String,Object>();
                        bytes = hashFiles(layer.files, digests);
                        if (!Json.stringify(digests).equals(Json.stringify(old.get("fileDigests"))))
                            throw new IOException("Sealed file content changed: " + layer.path);
                    } else {
                        try (HashIndex verifier = new HashIndex(index);
                             GeoTiffWindowSource reader = reader(layer, null)) {
                            reader.scanCompressedBlocks(verifier);
                            bytes = verifier.bytes;
                        }
                    }
                }
                return new Seal(layer, identity, index, stamps, bytes, true);
            }

            long bytes = 0;
            Map<String,Object> digests = new LinkedHashMap<String,Object>();
            if (fullFiles || layer.mxe) bytes = hashFiles(layer.files, digests);
            String indexHash = "";
            if (!layer.mxe) {
                Path part = Files.createTempFile(directory, ".blocks-", ".part");
                MessageDigest digest = digest();
                final long[] counted = new long[2];
                try {
                    try (GeoTiffWindowSource reader = reader(layer, null);
                         OutputStream hashes = new BufferedOutputStream(Files.newOutputStream(part), 65536)) {
                        reader.scanCompressedBlocks((block, payload) -> {
                            if (block != counted[0]++) throw new IOException("Non-sequential GeoTIFF block enumeration");
                            counted[1] += payload.length;
                            hashes.write(digest.digest(payload));
                        });
                    }
                    if (counted[0] != layer.nativeBlocks) throw new IOException("GeoTIFF block inventory changed: " + layer.path);
                    indexHash = validatedIndex(layer, part);
                    try (FileChannel file = FileChannel.open(part, StandardOpenOption.WRITE)) { file.force(true); }
                    FilesEx.atomicMove(part, index);
                } finally { Files.deleteIfExists(part); }
                bytes += counted[1];
            }
            if (!stamps.equals(Json.stringify(layer.stamps()))) throw new IOException("Matrix input changed while sealing: " + layer.path);
            String identity = identity(metadata, indexHash, digests);
            FilesEx.writeJson(manifest, JobStore.map("metadata", metadata, "stamps", stamps,
                    "fullFiles", fullFiles || layer.mxe, "fileDigests", digests, "indexSha256", indexHash, "identity", identity));
            return new Seal(layer, identity, index, stamps, bytes, false);
        }

        private static String validatedIndex(Layer layer, Path path) throws IOException {
            if (!Files.isRegularFile(path) || Files.size(path) != Math.multiplyExact(layer.nativeBlocks, 32L))
                throw new IOException("Incomplete GeoTIFF block seal: " + path);
            return FilesEx.sha256(path);
        }

        private static long hashFiles(List<Path> files, Map<String,Object> result) throws IOException {
            long bytes = 0;
            for (Path path : files) {
                bytes += Files.size(path);
                result.put(path.toString(), FilesEx.sha256(path));
            }
            return bytes;
        }

        private static String identity(String metadata, String indexHash, Object fileDigests) {
            return sha(Json.stringify(JobStore.map("metadata", metadata, "blocks", indexHash, "files", fileDigests)));
        }

        void unchanged() throws IOException {
            if (!stamps.equals(Json.stringify(layer.stamps()))) throw new IOException("Matrix input changed during projection: " + layer.path);
        }
    }

    private static final class HashIndex implements GeoTiffWindowSource.BlockVerifier, Closeable {
        private final FileChannel file;
        private final MessageDigest hash = digest();
        private final ByteBuffer page = ByteBuffer.allocate(16384);
        private long pageStart = -1;
        private long bytes;

        HashIndex(Path file) throws IOException { this.file = FileChannel.open(file, StandardOpenOption.READ); }

        @Override public void verify(long block, byte[] payload) throws IOException {
            long offset = Math.multiplyExact(block, 32L);
            if (pageStart < 0 || offset < pageStart || offset - pageStart + 32 > page.limit()) {
                pageStart = offset - offset % page.capacity();
                page.clear();
                for (long pos = pageStart; page.hasRemaining(); ) {
                    int got = file.read(page, pos);
                    if (got <= 0) break;
                    pos += got;
                }
                page.flip();
            }
            int slot = Math.toIntExact(offset - pageStart);
            if (slot + 32 > page.limit()) throw new EOFException("Missing source block digest: " + block);
            byte[] digest = hash.digest(payload);
            for (int i = 0; i < digest.length; i++)
                if (digest[i] != page.get(slot + i)) throw new IOException("Environment block SHA-256 mismatch: " + block);
            bytes += payload.length;
        }

        @Override public void close() throws IOException { file.close(); }
    }

    private static GeoTiffWindowSource reader(Layer layer, HashIndex hashes) throws IOException {
        return new GeoTiffWindowSource(layer.path, layer.readerBytes, hashes, layer.geometry.epsg, layer.geometry.projected);
    }

    private static final class OpenLayer implements Closeable {
        final RasterWindowSource reader;
        final HashIndex hashes;
        final float[] values;
        final boolean[] valid;

        OpenLayer(Seal seal, int cells, boolean useTiles, Path directory) throws IOException {
            Layer layer = seal.layer;
            values = new float[cells];
            valid = new boolean[cells];
            if (layer.mxe) {
                hashes = null;
                Path spill = useTiles ? directory.resolve(seal.identity + ".mxe-f32") : null;
                reader = new MatrixMxeSource(layer.path, layer.geometry.epsg, layer.geometry.projected, spill);
            } else {
                hashes = new HashIndex(seal.index);
                try { reader = reader(layer, hashes); }
                catch (IOException | RuntimeException failure) { hashes.close(); throw failure; }
            }
            if (!layer.geometry.alignedWith(reader.geometry())) {
                close();
                throw new IOException("Grid changed after preflight: " + layer.path);
            }
        }

        @Override public void close() throws IOException {
            try { reader.close(); }
            finally { if (hashes != null) hashes.close(); }
        }
    }

    private final Map<Path,OpenLayer> readers = new LinkedHashMap<Path,OpenLayer>();
    private final Map<String,OpenLayer> named = new LinkedHashMap<String,OpenLayer>();
    private final PipelineProductProfile profile;

    SharedScenarioSource(Map<String,Layer> layers, Map<Path,Seal> seals, StripPlanner plan,
                         PipelineProductProfile profile, Path spill) throws IOException {
        this.profile = profile;
        int cells = Math.multiplyExact(plan.width, plan.height);
        try {
            for (Map.Entry<String,Layer> entry : layers.entrySet()) {
                Layer layer = entry.getValue();
                OpenLayer source = readers.get(layer.path);
                if (source == null) {
                    source = new OpenLayer(seals.get(layer.path), cells, plan.width < layer.geometry.width, spill);
                    readers.put(layer.path, source);
                }
                named.put(entry.getKey(), source);
            }
        } catch (IOException | RuntimeException failure) {
            try { close(); } catch (IOException closing) { failure.addSuppressed(closing); }
            throw failure;
        }
    }

    void read(long row, long column, int rows, int columns, MatrixScheduler scheduler) throws IOException, InterruptedException {
        int cells = rows * columns;
        List<Callable<Void>> reads = new ArrayList<Callable<Void>>(readers.size());
        for (OpenLayer layer : readers.values()) {
            reads.add(() -> {
                layer.reader.read(row, column, rows, columns, layer.values, layer.valid);
                if (profile == PipelineProductProfile.LEGACY) {
                    for (int i = 0; i < cells; i++) layer.valid[i] &= Float.isFinite(layer.values[i]) && layer.values[i] != -9999f;
                }
                return null;
            });
        }
        scheduler.inputs(reads);
    }

    float[] values(String layer) { return named.get(layer).values; }
    boolean[] valid(String layer) { return named.get(layer).valid; }

    long decodedBlocks() {
        long count = 0;
        for (OpenLayer layer : readers.values())
            if (layer.reader instanceof GeoTiffWindowSource) count += ((GeoTiffWindowSource) layer.reader).decodedBlocks();
        return count;
    }

    long compressedBytesRead() {
        long count = 0;
        for (OpenLayer layer : readers.values())
            if (layer.reader instanceof GeoTiffWindowSource) count += ((GeoTiffWindowSource) layer.reader).compressedBytesRead();
        return count;
    }

    @Override public void close() throws IOException {
        IOException failure = null;
        for (OpenLayer layer : readers.values()) try { layer.close(); }
        catch (IOException error) {
            if (failure == null) failure = error;
            else failure.addSuppressed(error);
        }
        if (failure != null) throw failure;
    }

    private static String sha(String text) { return FilesEx.sha256(text.getBytes(StandardCharsets.UTF_8)); }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
