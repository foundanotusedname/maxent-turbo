package density;

import density.backend.FilesEx;
import density.backend.Json;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;

/** A shared native raster inventory and its complete joint NODATA mask. */
public final class PreparedInputs {
    private static final String INVENTORY = "inputs.json";
    private static final String MASK = "valid.bits";
    private static final String DECODER = "maxent-native-nodata-v1";

    final Path directory;
    final Map<String,ProjectionRaster> rasters;
    final GridDimension dimension;
    final String crs, cacheId, verification;
    private final Map<String,Object> files;
    private final Map<String,Object> maskStamp;

    public static Map<String,Object> prepare(Map<String,Object> request) throws IOException {
        long started = System.nanoTime();
        requireKeys(request, "schemaVersion", "outputDirectory", "layers", "crs");
        if (!"1".equals(Json.stringify(request.get("schemaVersion"))))
            throw new IllegalArgumentException("Unsupported input preparation schemaVersion");
        Path directory = absolute(request.get("outputDirectory"), "outputDirectory");
        Map<String,Object> paths = Json.object(request.get("layers"));
        Map<String,ProjectionRaster> rasters = rasterHeaders(paths);
        GridDimension dimension = rasters.values().iterator().next().dimension;
        String crs = validateLayout(rasters, optionalCrs(request.get("crs")));
        Map<String,Object> files = new TreeMap<String,Object>();
        for (ProjectionRaster raster : rasters.values()) for (Path file : raster.files) {
            if (file.startsWith(directory)) throw new IOException("Prepared output must be separate from source rasters");
            if (!files.containsKey(file.toString())) files.put(file.toString(), map("stamp", stamp(file)));
        }
        Files.createDirectories(directory.getParent());
        Files.createDirectory(directory);
        Map<String,Object> inventory;
        Path temporary = Files.createTempFile(directory, "mask-", ".tmp");
        try {
            Map<String,Object> audit = audit(rasters, dimension, temporary, files);
            for (Map.Entry<String,Object> entry : files.entrySet()) {
                Path path = Paths.get(entry.getKey());
                Map<String,Object> identity = Json.object(entry.getValue());
                if (!identity.containsKey("sha256")) identity.put("sha256", FilesEx.sha256(path));
                requireSameStamp(path, identity.get("stamp"));
            }
            checkFileInventory(rasterHeaders(paths), files);
            inventory = map("schemaVersion", 1, "decoder", DECODER, "layers", paths, "files", files,
                    "geometry", geometry(dimension), "crs", crs, "audit", audit);
            inventory.put("cacheId", identity(inventory));
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            FilesEx.atomicMove(temporary, directory.resolve(MASK));
            FilesEx.writeJson(directory.resolve(INVENTORY), inventory);
        } finally { Files.deleteIfExists(temporary); }
        return map("directory", directory.toString(), "cacheId", inventory.get("cacheId"),
                "geometry", inventory.get("geometry"), "audit", inventory.get("audit"),
                "copiedInputBytes", 0, "prepareMillis", (System.nanoTime() - started) / 1000000L);
    }

    static PreparedInputs open(Path directory, String verification, Set<String> required) throws IOException {
        return new PreparedInputs(directory, verification, required);
    }

    private PreparedInputs(Path root, String mode, Set<String> required) throws IOException {
        if (!"sha256".equals(mode) && !"metadata".equals(mode))
            throw new IllegalArgumentException("inputVerification must be sha256 or metadata");
        verification = mode;
        directory = root.toRealPath();
        Path manifest = directory.resolve(INVENTORY), mask = directory.resolve(MASK);
        requireRegular(manifest);
        requireRegular(mask);
        Map<String,Object> inventory = Json.read(manifest);
        if (!"1".equals(Json.stringify(inventory.get("schemaVersion"))) || !DECODER.equals(inventory.get("decoder")))
            throw new IOException("Unsupported prepared input version");
        cacheId = identity(inventory);
        if (!cacheId.equals(inventory.get("cacheId"))) throw new IOException("Prepared input manifest checksum mismatch");
        Map<String,Object> paths = Json.object(inventory.get("layers"));
        if (!paths.keySet().equals(required)) throw new IOException("Prepared layers must match the model's complete dependency set: " + required);
        rasters = rasterHeaders(paths);
        dimension = rasters.values().iterator().next().dimension;
        crs = validateLayout(rasters, optionalCrs(inventory.get("crs")));
        if (!same(geometry(dimension), inventory.get("geometry")) || !Objects.equals(crs, inventory.get("crs")))
            throw new IOException("Prepared input geometry or CRS has changed");
        files = Json.object(inventory.get("files"));
        checkFileInventory(rasters, files);
        for (Map.Entry<String,Object> entry : files.entrySet()) {
            Path path = Paths.get(entry.getKey());
            Map<String,Object> metadata = Json.object(entry.getValue());
            requireSameStamp(path, metadata.get("stamp"));
            Object hash = metadata.get("sha256");
            if (!(hash instanceof String) || !((String) hash).matches("[0-9a-f]{64}"))
                throw new IOException("Invalid prepared source SHA-256: " + path);
            if ("sha256".equals(mode) && !hash.equals(FilesEx.sha256(path)))
                throw new IOException("Prepared source content has changed: " + path);
            requireSameStamp(path, metadata.get("stamp"));
        }
        for (ProjectionRaster raster : rasters.values()) for (Path path : raster.files)
            raster.hashes.put(path.toString(), Json.object(files.get(path.toString())).get("sha256"));
        Map<String,Object> audit = Json.object(inventory.get("audit"));
        maskStamp = stamp(mask);
        if (Files.size(mask) != (long) rowBytes(dimension.ncols) * dimension.nrows ||
                !FilesEx.sha256(mask).equals(audit.get("packedMaskSha256")))
            throw new IOException("Prepared validity mask checksum or length mismatch");
        requireSameStamp(mask, maskStamp);
    }

    void verifyCurrent() throws IOException {
        checkFileInventory(rasterHeaders(layerPaths()), files);
        for (Map.Entry<String,Object> entry : files.entrySet())
            requireSameStamp(Paths.get(entry.getKey()), Json.object(entry.getValue()).get("stamp"));
        requireSameStamp(directory.resolve(MASK), maskStamp);
        Map<String,Object> inventory = Json.read(directory.resolve(INVENTORY));
        if (!cacheId.equals(inventory.get("cacheId")) || !cacheId.equals(identity(inventory)))
            throw new IOException("Prepared manifest changed during projection");
    }

    private Map<String,Object> layerPaths() {
        Map<String,Object> paths = new TreeMap<String,Object>();
        for (Map.Entry<String,ProjectionRaster> layer : rasters.entrySet())
            paths.put(layer.getKey(), layer.getValue().path.toString());
        return paths;
    }

    MaskReader maskReader() throws IOException { return new MaskReader(directory.resolve(MASK), dimension); }

    static final class MaskReader implements Closeable {
        private final RandomAccessFile file;
        private final byte[] row;
        private final int columns;
        private int loadedRow = -1;

        MaskReader(Path mask, GridDimension dimension) throws IOException {
            columns = dimension.ncols;
            row = new byte[rowBytes(columns)];
            file = new RandomAccessFile(mask.toFile(), "r");
        }

        private void load(int index) throws IOException {
            if (index == loadedRow) return;
            if (index != loadedRow + 1) file.seek((long) index * row.length);
            file.readFully(row);
            loadedRow = index;
        }

        boolean present(int index, int column) throws IOException {
            load(index);
            return (row[column >>> 3] & (1 << (column & 7))) != 0;
        }

        void readBlock(int begin, int rows, boolean[] target) throws IOException {
            int start = 0;
            for (int index = begin; index < begin + rows; index++, start += columns) {
                load(index);
                for (int col = 0; col < columns; col++) target[start + col] = (row[col >>> 3] & (1 << (col & 7))) != 0;
            }
        }

        public void close() throws IOException { file.close(); }
    }

    private static Map<String,Object> audit(Map<String,ProjectionRaster> rasters, GridDimension dim, Path mask,
            Map<String,Object> files) throws IOException {
        long rowMemory = (long) dim.ncols * (4L * rasters.size() + 2);
        if (rowMemory > Runtime.getRuntime().maxMemory() / 3)
            throw new IOException("Raster rows exceed the heap budget for input preparation");
        MessageDigest packedHash = sha256(), logicalHash = sha256();
        Map<String,Object> stats = new LinkedHashMap<String,Object>();
        long validCells = 0;
        try (AuditReaders readers = new AuditReaders();
                OutputStream output = new BufferedOutputStream(new DigestOutputStream(Files.newOutputStream(mask), packedHash), 65536)) {
            for (Map.Entry<String,ProjectionRaster> layer : rasters.entrySet()) readers.open(layer.getKey(), layer.getValue());
            byte[] present = new byte[dim.ncols], packed = new byte[rowBytes(dim.ncols)];
            for (int row = 0; row < dim.nrows; row++) {
                Arrays.fill(present, (byte) 1);
                for (AuditLayer layer : readers.layers) layer.scan(row, present);
                Arrays.fill(packed, (byte) 0);
                for (int col = 0; col < present.length; col++) if (present[col] != 0) {
                    packed[col >>> 3] |= 1 << (col & 7);
                    validCells++;
                }
                logicalHash.update(present);
                output.write(packed);
            }
            byte[] buffer = new byte[65536];
            for (AuditLayer layer : readers.layers) {
                layer.reader.verifyPayloadEnd();
                if (layer.compressed != null) {
                    // Include any raw tail the decompressor did not request.
                    while (layer.compressed.read(buffer) != -1) { }
                    Json.object(files.get(layer.path.toString())).put("sha256", hex(layer.compressed.getMessageDigest().digest()));
                }
                stats.put(layer.name, map("validCells", layer.valid, "nonfiniteCells", layer.nonfinite,
                        "nodata", layer.reader.NODATA_value, "min", layer.valid == layer.nonfinite ? null : (double) layer.min,
                        "max", layer.valid == layer.nonfinite ? null : (double) layer.max));
            }
        }
        return map("cells", (long) dim.ncols * dim.nrows, "validCells", validCells, "layers", stats,
                "packedMaskBytes", Files.size(mask), "packedMaskSha256", hex(packedHash.digest()),
                "logicalMaskSha256", hex(logicalHash.digest()));
    }

    private static final class AuditLayer {
        final String name;
        final Path path;
        final LazyGrid reader;
        final DigestInputStream compressed;
        long valid, nonfinite;
        float min = Float.POSITIVE_INFINITY, max = Float.NEGATIVE_INFINITY;

        AuditLayer(String name, ProjectionRaster raster) throws IOException {
            this.name = name;
            path = raster.path;
            compressed = path.toString().toLowerCase(Locale.ROOT).endsWith(".mxe")
                    ? new DigestInputStream(new FileInputStream(path.toFile()), sha256()) : null;
            reader = new LazyGrid(path.toString(), compressed);
        }

        void scan(int row, byte[] present) throws IOException {
            float[] values = reader.rowValues(row);
            float nodata = (float) reader.NODATA_value;
            for (int col = 0; col < values.length; col++) {
                float value = values[col];
                if (value == nodata) present[col] = 0;
                else {
                    valid++;
                    if (Float.isFinite(value)) { min = Math.min(min, value); max = Math.max(max, value); }
                    else nonfinite++;
                }
            }
        }
    }

    private static final class AuditReaders implements Closeable {
        final List<AuditLayer> layers = new ArrayList<AuditLayer>();
        void open(String name, ProjectionRaster raster) throws IOException {
            AuditLayer layer = new AuditLayer(name, raster);
            layers.add(layer);
            if (!raster.dimension.equals(layer.reader.getDimension())) throw new IOException("Raster geometry changed while opening " + raster.path);
        }
        public void close() throws IOException {
            IOException failure = null;
            for (AuditLayer layer : layers) try { layer.reader.close(); }
            catch (IOException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
            if (failure != null) throw failure;
        }
    }

    private static Map<String,ProjectionRaster> rasterHeaders(Map<String,Object> paths) throws IOException {
        if (paths.isEmpty()) throw new IllegalArgumentException("No environmental layers supplied");
        Map<String,ProjectionRaster> result = new TreeMap<String,ProjectionRaster>();
        for (Map.Entry<String,Object> entry : paths.entrySet()) {
            if (entry.getKey().trim().isEmpty()) throw new IllegalArgumentException("Empty variable name");
            result.put(entry.getKey(), new ProjectionRaster(absolute(entry.getValue(), entry.getKey()), false));
        }
        return result;
    }

    private static String validateLayout(Map<String,ProjectionRaster> rasters, String crs) throws IOException {
        GridDimension expected = rasters.values().iterator().next().dimension;
        for (ProjectionRaster raster : rasters.values()) {
            if (!expected.equals(raster.dimension)) throw new IOException("Raster dimensions or bounds differ: " + raster.path);
            if (raster.crs != null) {
                if (crs != null && !crs.equals(raster.crs)) throw new IOException("Raster CRS differs: " + raster.path);
                crs = raster.crs;
            }
        }
        return crs;
    }

    private static void checkFileInventory(Map<String,ProjectionRaster> rasters, Map<String,Object> files) throws IOException {
        Set<String> actual = new HashSet<String>();
        for (ProjectionRaster raster : rasters.values()) for (Path file : raster.files) actual.add(file.toString());
        if (!actual.equals(files.keySet())) throw new IOException("Prepared raster data or sidecar inventory has changed");
    }

    private static Map<String,Object> geometry(GridDimension dim) {
        return map("rows", dim.nrows, "columns", dim.ncols, "xllcorner", dim.xllcorner, "yllcorner", dim.yllcorner, "cellsize", dim.cellsize);
    }

    private static int rowBytes(int cols) { return (int) ((cols + 7L) / 8); }
    private static Map<String,Object> stamp(Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
        if (!attrs.isRegularFile()) throw new IOException("Not a raster file: " + path);
        return map("realPath", path.toRealPath().toString(), "bytes", attrs.size(),
                "modified", attrs.lastModifiedTime().toString(), "created", attrs.creationTime().toString(),
                "fileKey", attrs.fileKey() == null ? null : attrs.fileKey().toString());
    }

    private static void requireSameStamp(Path path, Object expected) throws IOException {
        if (!same(stamp(path), expected)) throw new IOException("Prepared source or mask metadata has changed: " + path);
    }

    private static void requireRegular(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing or invalid prepared file: " + path);
    }

    private static String optionalCrs(Object value) {
        if (value == null) return null;
        if (!(value instanceof String) || ((String) value).trim().isEmpty()) throw new IllegalArgumentException("Invalid CRS");
        return ProjectionRaster.normalizeCrs((String) value);
    }

    private static Path absolute(Object value, String label) {
        if (!(value instanceof String) || !Paths.get((String) value).isAbsolute())
            throw new IllegalArgumentException("Expected absolute path: " + label);
        return Paths.get((String) value).normalize();
    }

    private static void requireKeys(Map<String,Object> request, String... keys) {
        for (String key : request.keySet()) if (!Arrays.asList(keys).contains(key))
            throw new IllegalArgumentException("Unknown input preparation field: " + key);
    }

    private static Map<String,Object> map(Object... values) {
        Map<String,Object> result = new LinkedHashMap<String,Object>();
        for (int i = 0; i < values.length; i += 2) result.put((String) values[i], values[i+1]);
        return result;
    }

    private static boolean same(Object left, Object right) { return Json.stringify(left).equals(Json.stringify(right)); }
    private static String identity(Map<String,Object> manifest) {
        Map<String,Object> content = new LinkedHashMap<String,Object>(manifest);
        content.remove("cacheId");
        return FilesEx.sha256(Json.stringify(content).getBytes(StandardCharsets.UTF_8));
    }
    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static String hex(byte[] digest) {
        StringBuilder out = new StringBuilder(digest.length * 2);
        for (byte value : digest) out.append(String.format(Locale.ROOT, "%02x", value & 255));
        return out.toString();
    }

    public static void main(String[] args) throws Exception {
        if (args.length==2 && "prepare".equals(args[0])) System.out.println(Json.stringify(prepare(Json.read(Paths.get(args[1])))));
        else if (args.length>=5 && "project".equals(args[0])) PreparedProject.cli(args);
        else throw new IllegalArgumentException("PreparedInputs prepare request.json | project model.lambdas preparedDir output.asc sha256|metadata [Maxent options]");
    }
}
