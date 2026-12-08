package density.backend;

import density.BackendTraining;
import density.MatrixLegacyGridSource;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One reader per physical layer, shared among every model in a scenario. */
final class SharedScenarioSource implements AutoCloseable {
    static final class Layer {
        enum Format { GEOTIFF, MXE, LEGACY_GRID }

        private static final Pattern EPSG_PATTERN = Pattern.compile("(?i)EPSG(?::|[\"']?\\s*,\\s*[\"']?)\\s*(\\d+)");
        final Path path;
        final GridGeometry geometry;
        final Format format;
        final long readerBytes, nativeBlocks;
        final String noData;
        final List<Path> files;

        boolean isSequential() { return format != Format.GEOTIFF; }

        Layer(Path path, int epsg, boolean projected) throws IOException {
            this.path = path.toRealPath();
            String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
            if (name.endsWith(".mxe")) {
                format = Format.MXE;
                Set<Path> related = new LinkedHashSet<Path>();
                related.add(this.path);
                CrsHint crs = resolvePrjCrs(this.path, epsg, projected, related);
                try (MatrixMxeSource reader = new MatrixMxeSource(this.path, crs.epsg, crs.projected, null)) {
                    geometry = reader.geometry();
                    noData = reader.noData();
                }
                files = new ArrayList<Path>(related);
                readerBytes = 256L * 1024;
                nativeBlocks = 0;
            } else if (MatrixLegacyGridSource.isLegacyRaster(name)) {
                format = Format.LEGACY_GRID;
                Set<Path> related = new LinkedHashSet<Path>();
                for (Path sidecar : BackendTraining.inputFiles(this.path)) {
                    if (Files.isRegularFile(sidecar)) related.add(sidecar.toRealPath());
                }
                if (related.isEmpty()) related.add(this.path);
                CrsHint crs = resolvePrjCrs(this.path, epsg, projected, related);
                MatrixLegacyGridSource.Header header = MatrixLegacyGridSource.inspect(this.path, crs.epsg, crs.projected);
                geometry = header.geometry;
                noData = header.noData;
                files = new ArrayList<Path>(related);
                readerBytes = Math.max(256L * 1024, Math.multiplyExact(geometry.width, 8L));
                nativeBlocks = 0;
            } else {
                if (!name.endsWith(".tif") && !name.endsWith(".tiff"))
                    throw new IllegalArgumentException("Expected a GeoTIFF, ASC, GRD, BIL, or MXE raster: " + this.path);
                format = Format.GEOTIFF;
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

        private static final class CrsHint {
            final int epsg;
            final boolean projected;

            CrsHint(int epsg, boolean projected) {
                this.epsg = epsg;
                this.projected = projected;
            }
        }

        private static CrsHint resolvePrjCrs(Path raster, int epsg, boolean projected, Set<Path> related) throws IOException {
            int code = epsg;
            boolean isProj = projected;
            String fileName = raster.getFileName().toString();
            int dot = fileName.lastIndexOf('.');
            Path prj = dot > 0 ? raster.resolveSibling(fileName.substring(0, dot) + ".prj") : null;
            if (prj == null || !Files.isRegularFile(prj)) {
                Path alt = raster.resolveSibling(fileName + ".prj");
                if (Files.isRegularFile(alt)) prj = alt;
            }
            if (prj != null && Files.isRegularFile(prj)) {
                if (Files.size(prj) > 1048576) throw new IOException("Oversized CRS sidecar: " + prj);
                String wkt = new String(Files.readAllBytes(prj), StandardCharsets.UTF_8);
                Matcher authority = EPSG_PATTERN.matcher(wkt);
                int detected = 0;
                boolean detectedProj = wkt.trim().toUpperCase(Locale.ROOT).startsWith("PROJ");
                while (authority.find()) detected = Integer.parseInt(authority.group(1));
                if (detected == 0) {
                    String upper = wkt.toUpperCase(Locale.ROOT);
                    boolean isProjectedText = upper.contains("PROJCS[") || upper.contains("PROJCRS[")
                            || (upper.contains("PROJECTION") && !upper.matches("(?s).*PROJECTION\\s+GEOGRAPHIC.*"));
                    if (!isProjectedText) {
                        if (upper.contains("WGS_1984") || upper.contains("WGS84") || upper.contains("WGS 84")) {
                            detected = 4326;
                            detectedProj = false;
                        } else if (upper.contains("NORTH_AMERICAN_1983") || upper.contains("NAD83") || upper.contains("NAD_1983")) {
                            detected = 4269;
                            detectedProj = false;
                        } else if (upper.contains("CGCS2000") || upper.contains("CGCS_2000")) {
                            detected = 4490;
                            detectedProj = false;
                        }
                    }
                }
                if (detected != 0) {
                    if (code != 0 && code != detected) throw new IOException("Raster CRS conflicts with request: " + raster);
                    code = detected;
                    isProj = detectedProj;
                }
                related.add(prj.toRealPath());
            }
            return new CrsHint(code, isProj);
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
            return open(layer, directory, shared, fullFiles ? "sha256" : "blocks", verifyAll, CancellationMonitor.none());
        }

        static Seal open(Layer layer, Path directory, Path shared, String verificationMode, boolean verifyAll) throws IOException {
            return open(layer, directory, shared, verificationMode, verifyAll, CancellationMonitor.none());
        }

        static Seal open(Layer layer, Path directory, Path shared, String verificationMode, boolean verifyAll,
                         CancellationMonitor cancel) throws IOException {
            CancellationMonitor monitor = cancel != null ? cancel : CancellationMonitor.none();
            monitor.check("Source raster audit");
            boolean skipAudit = "none".equals(verificationMode);
            boolean fullFiles = "sha256".equals(verificationMode);
            String metadata = Json.stringify(layer.metadata());
            String name = sha(metadata);
            if (!Files.exists(directory.resolve(name + ".json")) && shared != null && Files.isRegularFile(shared.resolve(name + ".json")))
                directory = shared;
            Path index = directory.resolve(name + ".blocks");
            Path manifest = directory.resolve(name + ".json");
            if (Files.isSymbolicLink(index) || Files.isSymbolicLink(manifest)) throw new IOException("Symlinked source seal");
            String stamps = Json.stringify(layer.stamps());
            if (skipAudit) {
                String identity = sha(Json.stringify(JobStore.map("mode", "none", "metadata", metadata, "stamps", stamps)));
                if (Files.isRegularFile(manifest)) {
                    Map<String,Object> old = FilesEx.readJson(manifest);
                    if (!"none".equals(old.get("mode")) || !metadata.equals(old.get("metadata"))
                            || !stamps.equals(old.get("stamps")) || !identity.equals(old.get("identity")))
                        throw new IOException("Sealed matrix input changed: " + layer.path);
                    return new Seal(layer, identity, null, stamps, 0L, true);
                }
                if (!stamps.equals(Json.stringify(layer.stamps())))
                    throw new IOException("Matrix input changed while preparing metadata seal: " + layer.path);
                FilesEx.writeJson(manifest, JobStore.map("mode", "none", "metadata", metadata, "stamps", stamps,
                        "fullFiles", false, "fileDigests", Collections.<String,Object>emptyMap(),
                        "indexSha256", "", "identity", identity));
                return new Seal(layer, identity, null, stamps, 0L, false);
            }
            if (Files.isRegularFile(manifest)) {
                Map<String,Object> old = FilesEx.readJson(manifest);
                if ("none".equals(old.get("mode")) || !metadata.equals(old.get("metadata")) || !stamps.equals(old.get("stamps"))
                        || !Boolean.valueOf(fullFiles || layer.isSequential()).equals(old.get("fullFiles")))
                    throw new IOException("Sealed matrix input changed: " + layer.path);
                String indexHash = layer.isSequential() ? "" : validatedIndex(layer, index, monitor);
                if (!indexHash.equals(old.get("indexSha256"))) throw new IOException("Source block seal changed: " + index);
                String identity = identity(metadata, indexHash, old.get("fileDigests"));
                if (!identity.equals(old.get("identity"))) throw new IOException("Source seal identity mismatch: " + manifest);
                long bytes = 0;
                if (verifyAll || fullFiles || layer.isSequential()) {
                    if (fullFiles || layer.isSequential()) {
                        Map<String,Object> digests = new LinkedHashMap<String,Object>();
                        bytes = hashFiles(layer.files, digests, monitor);
                        if (!Json.stringify(digests).equals(Json.stringify(old.get("fileDigests"))))
                            throw new IOException("Sealed file content changed: " + layer.path);
                    } else {
                        try (HashIndex verifier = new HashIndex(index);
                             GeoTiffWindowSource reader = reader(layer, null, monitor)) {
                            reader.scanCompressedBlocks(verifier, monitor);
                            bytes = verifier.bytes;
                        }
                    }
                }
                return new Seal(layer, identity, index, stamps, bytes, true);
            }

            long bytes = 0;
            Map<String,Object> digests = new LinkedHashMap<String,Object>();
            if (fullFiles || layer.isSequential()) bytes = hashFiles(layer.files, digests, monitor);
            String indexHash = "";
            if (!layer.isSequential()) {
                Path part = Files.createTempFile(directory, ".blocks-", ".part");
                MessageDigest digest = digest();
                final long[] counted = new long[2];
                try {
                    try (GeoTiffWindowSource reader = reader(layer, null, monitor);
                         OutputStream hashes = new BufferedOutputStream(Files.newOutputStream(part), 65536)) {
                        reader.scanCompressedBlocks((block, payload) -> {
                            if (block != counted[0]++) throw new IOException("Non-sequential GeoTIFF block enumeration");
                            counted[1] += payload.length;
                            hashes.write(digest.digest(payload));
                        }, monitor);
                    }
                    monitor.check("Source raster audit");
                    if (counted[0] != layer.nativeBlocks) throw new IOException("GeoTIFF block inventory changed: " + layer.path);
                    indexHash = validatedIndex(layer, part, monitor);
                    try (FileChannel file = FileChannel.open(part, StandardOpenOption.WRITE)) { file.force(true); }
                    FilesEx.atomicMove(part, index);
                } finally { Files.deleteIfExists(part); }
                bytes += counted[1];
            }
            monitor.check("Source raster audit");
            if (!stamps.equals(Json.stringify(layer.stamps()))) throw new IOException("Matrix input changed while sealing: " + layer.path);
            String identity = identity(metadata, indexHash, digests);
            FilesEx.writeJson(manifest, JobStore.map("mode", verificationMode, "metadata", metadata, "stamps", stamps,
                    "fullFiles", fullFiles || layer.isSequential(), "fileDigests", digests, "indexSha256", indexHash, "identity", identity));
            return new Seal(layer, identity, index, stamps, bytes, false);
        }

        private static String validatedIndex(Layer layer, Path path, CancellationMonitor monitor) throws IOException {
            monitor.check("Source raster audit");
            if (!Files.isRegularFile(path) || Files.size(path) != Math.multiplyExact(layer.nativeBlocks, 32L))
                throw new IOException("Incomplete GeoTIFF block seal: " + path);
            return FilesEx.sha256(path, monitor);
        }

        private static long hashFiles(List<Path> files, Map<String,Object> result, CancellationMonitor monitor) throws IOException {
            long bytes = 0;
            for (Path path : files) {
                monitor.check("Source raster audit");
                bytes += Files.size(path);
                result.put(path.toString(), FilesEx.sha256(path, monitor));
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

    private static GeoTiffWindowSource reader(Layer layer, HashIndex hashes, CancellationMonitor cancel) throws IOException {
        GeoTiffWindowSource source = new GeoTiffWindowSource(layer.path, layer.readerBytes, hashes, layer.geometry.epsg, layer.geometry.projected);
        source.setCancellationMonitor(cancel);
        return source;
    }

    private static final class OpenLayer implements Closeable {
        final RasterWindowSource reader;
        final HashIndex hashes;
        final float[][] values;
        final boolean[][] valid;

        OpenLayer(Seal seal, int cells, int slots, boolean useTiles, Path directory, CancellationMonitor cancel) throws IOException {
            Layer layer = seal.layer;
            int count = Math.max(1, slots);
            values = new float[count][cells];
            valid = new boolean[count][cells];
            if (layer.format == Layer.Format.MXE) {
                hashes = null;
                Path spill = useTiles ? directory.resolve(seal.identity + ".mxe-f32") : null;
                reader = new MatrixMxeSource(layer.path, layer.geometry.epsg, layer.geometry.projected, spill, cancel);
            } else if (layer.format == Layer.Format.LEGACY_GRID) {
                hashes = null;
                Path spill = useTiles ? directory.resolve(seal.identity + ".grid-f32") : null;
                reader = new MatrixLegacyGridSource(layer.path, layer.geometry.epsg, layer.geometry.projected, spill, cancel);
            } else {
                hashes = seal.index == null ? null : new HashIndex(seal.index);
                try { reader = reader(layer, hashes, cancel); }
                catch (IOException | RuntimeException failure) {
                    if (hashes != null) hashes.close();
                    throw failure;
                }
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
    private final CancellationMonitor cancel;
    private final int bufferSlots;

    SharedScenarioSource(Map<String,Layer> layers, Map<Path,Seal> seals, StripPlanner plan,
                         PipelineProductProfile profile, Path spill) throws IOException {
        this(layers, seals, plan, profile, spill, null, CancellationMonitor.none());
    }

    SharedScenarioSource(Map<String,Layer> layers, Map<Path,Seal> seals, StripPlanner plan,
                         PipelineProductProfile profile, Path spill, MatrixScheduler scheduler) throws IOException {
        this(layers, seals, plan, profile, spill, scheduler, CancellationMonitor.none());
    }

    SharedScenarioSource(Map<String,Layer> layers, Map<Path,Seal> seals, StripPlanner plan,
                         PipelineProductProfile profile, Path spill, MatrixScheduler scheduler,
                         CancellationMonitor cancel) throws IOException {
        this.profile = profile;
        this.cancel = cancel != null ? cancel : CancellationMonitor.none();
        this.bufferSlots = Math.max(1, plan.sourceSlots);
        this.cancel.check("Scenario open");
        int cells = Math.multiplyExact(plan.width, plan.height);
        List<OpenLayer> opened = Collections.synchronizedList(new ArrayList<OpenLayer>());
        try {
            Map<Path,Layer> distinct = new LinkedHashMap<Path,Layer>();
            for (Layer layer : layers.values()) distinct.putIfAbsent(layer.path, layer);
            if (scheduler == null || distinct.size() <= 1) {
                for (Layer layer : distinct.values()) {
                    this.cancel.check("Scenario open");
                    OpenLayer source = new OpenLayer(seals.get(layer.path), cells, bufferSlots, plan.width < layer.geometry.width, spill, this.cancel);
                    opened.add(source);
                    readers.put(layer.path, source);
                }
            } else {
                List<Callable<Map.Entry<Path,OpenLayer>>> tasks = new ArrayList<Callable<Map.Entry<Path,OpenLayer>>>(distinct.size());
                for (final Layer layer : distinct.values()) {
                    final Seal seal = seals.get(layer.path);
                    final boolean tiled = plan.width < layer.geometry.width;
                    tasks.add(() -> {
                        this.cancel.check("Scenario open");
                        OpenLayer source = new OpenLayer(seal, cells, bufferSlots, tiled, spill, this.cancel);
                        opened.add(source);
                        return new AbstractMap.SimpleImmutableEntry<Path,OpenLayer>(layer.path, source);
                    });
                }
                try {
                    for (Map.Entry<Path,OpenLayer> entry : scheduler.inputs(tasks)) {
                        readers.put(entry.getKey(), entry.getValue());
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while opening scenario layers", interrupted);
                }
            }
            for (Map.Entry<String,Layer> entry : layers.entrySet()) {
                named.put(entry.getKey(), readers.get(entry.getValue().path));
            }
        } catch (IOException | RuntimeException | Error failure) {
            for (OpenLayer source : opened) {
                if (!readers.containsValue(source)) {
                    try { source.close(); } catch (IOException closing) { failure.addSuppressed(closing); }
                }
            }
            try { close(); } catch (IOException closing) { failure.addSuppressed(closing); }
            throw failure;
        }
    }

    int slots() { return bufferSlots; }

    void read(long row, long column, int rows, int columns, MatrixScheduler scheduler) throws IOException, InterruptedException {
        readInto(0, row, column, rows, columns, scheduler);
    }

    void readInto(int slot, long row, long column, int rows, int columns, MatrixScheduler scheduler) throws IOException, InterruptedException {
        cancel.check("Raster read");
        List<Callable<Void>> reads = readTasks(slot, row, column, rows, columns);
        scheduler.inputs(reads);
    }

    List<Callable<Void>> readTasks(int slot, long row, long column, int rows, int columns) {
        int cells = rows * columns;
        List<Callable<Void>> reads = new ArrayList<Callable<Void>>(readers.size());
        for (OpenLayer layer : readers.values()) {
            final float[] targetValues = layer.values[slot];
            final boolean[] targetValid = layer.valid[slot];
            reads.add(() -> {
                cancel.check("Raster read");
                layer.reader.read(row, column, rows, columns, targetValues, targetValid);
                if (profile == PipelineProductProfile.LEGACY) {
                    for (int i = 0; i < cells; i++) targetValid[i] &= Float.isFinite(targetValues[i]) && targetValues[i] != -9999f;
                }
                return null;
            });
        }
        return reads;
    }

    float[] values(String layer) { return values(layer, 0); }
    boolean[] valid(String layer) { return valid(layer, 0); }
    float[] values(String layer, int slot) { return named.get(layer).values[slot]; }
    boolean[] valid(String layer, int slot) { return named.get(layer).valid[slot]; }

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
