package density.backend;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static density.backend.TiffDirectory.*;

/** Bounded, single-band TIFF window reader. One caller owns its seek/cache state. */
public final class GeoTiffWindowSource implements RasterWindowSource {
    private static final int MAX_ARRAY_BYTES = Integer.MAX_VALUE - 8;
    private static final long DEFAULT_BUDGET = 16L * 1024 * 1024;
    private static final long CODEC_RESERVE = 128L * 1024;
    private static final Pattern SIMPLE_EPSG = Pattern.compile("(?i)^\\s*EPSG\\s*:\\s*([0-9]+)\\s*$");
    private static final Pattern AUTHORITY = Pattern.compile("(?i)(?:AUTHORITY|ID)\\s*\\[\\s*\"EPSG\"\\s*,\\s*\"?([0-9]+)\"?");

    @FunctionalInterface public interface BlockVerifier {
        /** Data blocks precede mask blocks. Sparse blocks have no compressed bytes. */
        void verify(long block, byte[] compressed) throws IOException;
    }

    private final Path path;
    private final long memoryBudget;
    private final BlockVerifier verifier;
    private final List<FileChannel> channels = new ArrayList<FileChannel>();
    private final List<Path> related = new ArrayList<Path>();
    private final LinkedHashMap<Long,byte[]> cache = new LinkedHashMap<Long,byte[]>(16, .75f, true);
    private final GridGeometry grid;
    private final Plane data, mask;
    private long cachedBytes, decodedBlocks, compressedBytesRead;
    private boolean closed;

    public GeoTiffWindowSource(Path path) throws IOException {
        this(path, DEFAULT_BUDGET);
    }

    public GeoTiffWindowSource(Path path, long maxNativeBytes) throws IOException {
        this(path, maxNativeBytes, null);
    }

    public GeoTiffWindowSource(Path path, long maxNativeBytes, BlockVerifier verifier) throws IOException {
        this(path, maxNativeBytes, verifier, 0, false);
    }

    public GeoTiffWindowSource(Path path, long maxNativeBytes, BlockVerifier verifier,
                              int fallbackEpsg, boolean fallbackProjected) throws IOException {
        if (maxNativeBytes <= 0) throw new IllegalArgumentException("GeoTIFF native block budget must be positive");
        this.path = path.toAbsolutePath().normalize();
        this.memoryBudget = maxNativeBytes;
        this.verifier = verifier;
        Plane primary = null, transparency = null;
        try {
            FileChannel file = open(this.path);
            TiffDirectory directory = TiffDirectory.read(file);
            primary = new Plane(this.path, file, directory, false);
            grid = geometry(directory, primary.width, primary.height, fallbackEpsg, fallbackProjected);
            Path externalMask = this.path.resolveSibling(this.path.getFileName() + ".msk");
            if (Files.isRegularFile(externalMask)) {
                FileChannel external = open(externalMask);
                transparency = new Plane(externalMask, external, TiffDirectory.read(external), true);
                if (transparency.width != primary.width || transparency.height != primary.height)
                    throw new IOException("External TIFF mask grid dimensions differ");
                related.add(externalMask);
            } else {
                TiffDirectory maskDirectory = embeddedMask(directory, primary.width, primary.height);
                if (maskDirectory != null) transparency = new Plane(this.path, file, maskDirectory, true);
            }
            data = primary;
            mask = transparency;
            if (minimumReadBytes() > memoryBudget)
                throw new IOException("Native TIFF block requires " + minimumReadBytes() +
                        " bytes of workspace; budget is " + memoryBudget);
        } catch (IOException | RuntimeException error) {
            if (primary != null) primary.decoder.close();
            if (transparency != null) transparency.decoder.close();
            try {
                closeChannels();
            } catch (IOException closeError) {
                error.addSuppressed(closeError);
            }
            throw new IOException("Could not open GeoTIFF " + this.path + ": " + error.getMessage(), error);
        }
    }

    private FileChannel open(Path file) throws IOException {
        FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
        channels.add(channel);
        return channel;
    }

    @Override public GridGeometry geometry() { return grid; }
    public long blockWidth() { return data.blockWidth; }
    public long blockHeight() { return data.blockHeight; }
    public long nativeBlocks() { return data.count + (mask == null ? 0 : mask.count); }
    public long decodedBlocks() { return decodedBlocks; }
    public long compressedBytesRead() { return compressedBytesRead; }
    public String noData() { return data.noData; }

    /** Auxiliary files whose contents also participate in this raster's identity. */
    public List<Path> relatedFiles() { return Collections.unmodifiableList(related); }

    public long maxRawBlockBytes() {
        return Math.max(data.maxRaw, mask == null ? 0 : mask.maxRaw);
    }

    public long maxCompressedBlockBytes() {
        return Math.max(data.maxCompressed, mask == null ? 0 : mask.maxCompressed);
    }

    public long minimumReadBytes() {
        return cacheReserve() + Math.max(data.maxRaw, mask == null ? 0 : mask.maxRaw);
    }

    /** Bytes available to retain decoded blocks, after reserving codec and compressed-input storage. */
    public long cacheBudgetBytes() { return memoryBudget - cacheReserve(); }

    private long cacheReserve() {
        long codec = (1 + (mask == null ? 0 : 1)) * CODEC_RESERVE;
        long scratch = Math.max(data.predictorScratch, mask == null ? 0 : mask.predictorScratch);
        return Math.addExact(codec, Math.addExact(maxCompressedBlockBytes(), scratch));
    }

    /** Decoded bytes of the native blocks covering this full-width logical row band. */
    public long nativeBandBytes(long row, int rows) {
        checkWindow(row, 0, rows, 1);
        return Math.addExact(data.bandBytes(row, rows), mask == null ? 0 : mask.bandBytes(row, rows));
    }

    public long compressedOffset(long block) throws IOException {
        Plane plane = plane(block);
        return plane.offsets.unsigned(localBlock(plane, block));
    }

    public long compressedSize(long block) throws IOException {
        Plane plane = plane(block);
        return plane.sizes.unsigned(localBlock(plane, block));
    }

    public Path compressedPath(long block) {
        return plane(block).path;
    }

    private volatile CancellationMonitor cancel = CancellationMonitor.none();

    public void setCancellationMonitor(CancellationMonitor cancel) {
        this.cancel = cancel != null ? cancel : CancellationMonitor.none();
    }

    public void scanCompressedBlocks(BlockVerifier consumer) throws IOException {
        scanCompressedBlocks(consumer, cancel);
    }

    public void scanCompressedBlocks(BlockVerifier consumer, CancellationMonitor monitor) throws IOException {
        if (consumer == null) throw new IllegalArgumentException("Missing compressed TIFF consumer");
        CancellationMonitor active = monitor != null ? monitor : cancel;
        for (long block = 0; block < nativeBlocks(); block++) {
            active.check("Source raster audit");
            Plane plane = plane(block);
            consumer.verify(block, readCompressed(plane, localBlock(plane, block)));
        }
    }

    @Override public void read(long row, long column, int rows, int columns, float[] values, boolean[] valid) throws IOException {
        if (closed) throw new IOException("GeoTIFF source is closed");
        cancel.check("Raster read");
        checkWindow(row, column, rows, columns);
        int cells = Math.multiplyExact(rows, columns);
        if (valid == null || valid.length < cells || (values != null && values.length < cells))
            throw new IllegalArgumentException("GeoTIFF window buffers are too small");
        if (mask == null) {
            readWindow(data, 0, row, column, rows, columns, values, valid, 0);
            return;
        }
        // Keep the active data and mask strip bands together, even when their tile heights differ.
        for (int first = 0; first < rows; ) {
            cancel.check("Raster read");
            long current = row + first;
            int count = (int) Math.min(rows - first, Math.min(data.blockHeight - current % data.blockHeight,
                    mask.blockHeight - current % mask.blockHeight));
            int offset = first * columns;
            readWindow(data, 0, current, column, count, columns, values, valid, offset);
            readWindow(mask, data.count, current, column, count, columns, null, valid, offset);
            first += count;
        }
    }

    private void checkWindow(long row, long column, int rows, int columns) {
        if (row < 0 || column < 0 || rows <= 0 || columns <= 0 || row > grid.height - rows || column > grid.width - columns)
            throw new IllegalArgumentException("Window lies outside GeoTIFF grid");
    }

    private void readWindow(Plane plane, long blockBase, long row, long column, int rows, int columns,
                            float[] values, boolean[] valid, int offset) throws IOException {
        long toRow = row + rows, toColumn = column + columns;
        for (long by = row / plane.blockHeight; by <= (toRow - 1) / plane.blockHeight; by++) {
            long blockRow = by * plane.blockHeight;
            long firstRow = Math.max(row, blockRow), lastRow = Math.min(toRow, blockRow + plane.blockHeight);
            for (long bx = column / plane.blockWidth; bx <= (toColumn - 1) / plane.blockWidth; bx++) {
                cancel.check("Raster read");
                long blockCol = bx * plane.blockWidth;
                long firstCol = Math.max(column, blockCol), lastCol = Math.min(toColumn, blockCol + plane.blockWidth);
                long id = by * plane.blocksAcross + bx;
                byte[] raw = decodeBlock(plane, id, blockBase + id);
                ByteBuffer decoded = ByteBuffer.wrap(raw).order(plane.order);
                for (long gridRow = firstRow; gridRow < lastRow; gridRow++) {
                    int sourceRow = (int) ((gridRow - blockRow) * plane.rowBytes);
                    int destination = offset + (int) ((gridRow - row) * columns + firstCol - column);
                    int localColumn = (int) (firstCol - blockCol);
                    int length = (int) (lastCol - firstCol);
                    if (plane.mask) plane.applyMask(raw, sourceRow, localColumn, length, valid, destination);
                    else plane.copySamples(decoded, sourceRow, localColumn, length, values, valid, destination);
                }
            }
        }
    }

    private byte[] decodeBlock(Plane plane, long local, long global) throws IOException {
        byte[] existing = cache.get(global);
        if (existing != null) return existing;
        int length = plane.rawLength(local);
        long allowed = cacheBudgetBytes();
        // Count a small overhead per cached Java array and hash entry.
        long entryBytes = length + 96L;
        Iterator<Map.Entry<Long,byte[]>> entries = cache.entrySet().iterator();
        while (cachedBytes + entryBytes > allowed && entries.hasNext()) {
            cachedBytes -= entries.next().getValue().length + 96L;
            entries.remove();
        }
        try {
            byte[] packed = readCompressed(plane, local);
            if (verifier != null) verifier.verify(global, packed);
            byte[] result;
            if (packed.length == 0) {
                result = plane.sparse(length);
            } else {
                result = plane.decoder.decode(packed, length);
                if (plane.predictor != 1)
                    TiffCompressor.predictorDecode(result, plane.predictor, Math.toIntExact(plane.blockWidth),
                            plane.bits / 8, plane.order);
            }
            decodedBlocks++;
            if (entryBytes <= allowed) {
                cache.put(global, result);
                cachedBytes += entryBytes;
            }
            return result;
        } catch (IOException error) {
            throw new IOException("Invalid TIFF block " + global + " in " + plane.path + ": " + error.getMessage(), error);
        }
    }

    private byte[] readCompressed(Plane plane, long local) throws IOException {
        long position = plane.offsets.unsigned(local), length = plane.sizes.unsigned(local);
        if ((position == 0) != (length == 0))
            throw new IOException("Inconsistent sparse TIFF block offset and byte count");
        if (length > plane.maxCompressed) throw new IOException("TIFF block size changed during read");
        checkRange(position, length, plane.fileLength);
        if (length == 0) return new byte[0];
        byte[] bytes = new byte[(int) length];
        readFully(plane.file, ByteBuffer.wrap(bytes), position);
        compressedBytesRead = Math.addExact(compressedBytesRead, length);
        return bytes;
    }

    private Plane plane(long block) {
        if (block < 0 || block >= nativeBlocks()) throw new IllegalArgumentException("Invalid native TIFF block " + block);
        return block < data.count ? data : mask;
    }

    private long localBlock(Plane plane, long global) { return plane == data ? global : global - data.count; }

    private GridGeometry geometry(TiffDirectory directory, long width, long height, int fallbackEpsg,
                                  boolean fallbackProjected) throws IOException {
        int rasterType = 1;
        int modelType = 0;
        Authority authority = null;
        if (directory.has(34735)) {
            TiffDirectory.Field keys = directory.require(34735);
            if (keys.type != SHORT || keys.count < 4 || keys.unsigned(0) != 1 || keys.unsigned(1) != 1)
                throw new IOException("Invalid GeoTIFF key directory");
            long count = keys.unsigned(3);
            if (count * 4 + 4 > keys.count) throw new IOException("Truncated GeoTIFF key directory");
            int geographic = 0, projected = 0;
            for (long i = 4; i < count * 4 + 4; i += 4) {
                int id = (int) keys.unsigned(i);
                if (id != 1024 && id != 1025 && id != 2048 && id != 3072) continue;
                long location = keys.unsigned(i + 1), size = keys.unsigned(i + 2), value = keys.unsigned(i + 3);
                if (size != 1 || (location != 0 && location != 34735))
                    throw new IOException("Unsupported GeoTIFF authority/raster key " + id);
                int number = (int) (location == 0 ? value : keys.unsigned(value));
                if (id == 1024) modelType = number;
                else if (id == 1025) rasterType = number;
                else if (id == 2048) geographic = number;
                else projected = number;
            }
            if (modelType != 0 && modelType != 1 && modelType != 2 && modelType != 32767)
                throw new IOException("Unsupported GeoTIFF model type " + modelType);
            boolean isProjected = modelType == 1 || (modelType != 2 && projected != 0);
            int code = isProjected ? projected : geographic;
            if (code != 0 && code != 32767) authority = new Authority(code, isProjected);
        }
        Authority sidecar = prjAuthority();
        if (sidecar != null) {
            if (authority != null && !authority.same(sidecar)) throw new IOException("GeoTIFF and .prj CRS disagree");
            authority = sidecar;
        }
        if (fallbackEpsg != 0) {
            Authority supplied = new Authority(fallbackEpsg, fallbackProjected);
            if (authority != null && !authority.same(supplied)) throw new IOException("Supplied CRS disagrees with TIFF CRS");
            authority = supplied;
        }
        if (authority == null) throw new IOException("TIFF has no authoritative EPSG CRS; supply a CRS with its model type");
        if (modelType == 1 && !authority.projected || modelType == 2 && authority.projected)
            throw new IOException("GeoTIFF model type disagrees with CRS authority");
        if (rasterType != 1 && rasterType != 2) throw new IOException("Unsupported GeoTIFF raster type " + rasterType);
        double x, y, xScale, yScale, xShear = 0, yShear = 0;
        double[] tiepoints = null;
        if (directory.has(34264)) {
            if (directory.has(33550) || directory.has(33922))
                throw new IOException("GeoTIFF transformation and scale/tie point are both declared");
            double[] matrix = directory.require(34264).doubles(16);
            if (matrix.length != 16 || matrix[12] != 0 || matrix[13] != 0 || matrix[15] != 1)
                throw new IOException("Unsupported GeoTIFF transformation matrix");
            xScale = matrix[0];
            xShear = matrix[1];
            x = matrix[3];
            yShear = matrix[4];
            yScale = matrix[5];
            y = matrix[7];
        } else {
            double[] scale = directory.require(33550).doubles(3);
            tiepoints = directory.require(33922).doubles(6 * 1024);
            if (scale.length != 3 || tiepoints.length < 6 || tiepoints.length % 6 != 0)
                throw new IOException("Invalid GeoTIFF pixel scale or tie points");
            xScale = scale[0];
            yScale = -scale[1];
            x = tiepoints[3] - tiepoints[0] * xScale;
            y = tiepoints[4] - tiepoints[1] * yScale;
        }
        if (tiepoints != null) {
            for (int i = 6; i < tiepoints.length; i += 6) {
                double dx = (tiepoints[i + 3] - x - tiepoints[i] * xScale) / xScale;
                double dy = (tiepoints[i + 4] - y - tiepoints[i + 1] * yScale) / yScale;
                if (!(Math.abs(dx) <= 1e-8 && Math.abs(dy) <= 1e-8))
                    throw new IOException("GeoTIFF tie points disagree with its pixel scale");
            }
        }
        if (rasterType == 2) {
            x -= (xScale + xShear) / 2;
            y -= (yShear + yScale) / 2;
        }
        return new GridGeometry(width, height, x, xScale, xShear, y, yShear, yScale,
                authority.epsg, authority.projected, rasterType == 2);
    }

    private Authority prjAuthority() throws IOException {
        String name = path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        Path prj = path.resolveSibling((dot > 0 ? name.substring(0, dot) : name) + ".prj");
        if (!Files.isRegularFile(prj)) return null;
        related.add(prj);
        if (Files.size(prj) > 1024 * 1024) throw new IOException("Oversize TIFF .prj sidecar " + prj);
        String wkt = new String(Files.readAllBytes(prj), StandardCharsets.UTF_8).trim();
        Matcher simple = SIMPLE_EPSG.matcher(wkt);
        if (simple.matches()) {
            // A bare authority code does not convey whether the CRS is projected.
            return null;
        }
        String upper = wkt.toUpperCase(java.util.Locale.ROOT);
        boolean projected = upper.startsWith("PROJCS[") || upper.startsWith("PROJCRS[") || upper.startsWith("PROJECTEDCRS[");
        if (!projected && !upper.startsWith("GEOGCS[") && !upper.startsWith("GEOGCRS[") &&
                !upper.startsWith("GEODCRS[") && !upper.startsWith("GEOGRAPHICCRS[")) return null;
        Matcher matcher = AUTHORITY.matcher(wkt);
        int depth = 0, scanned = 0;
        boolean quoted = false;
        while (matcher.find()) {
            while (scanned < matcher.start()) {
                char c = wkt.charAt(scanned++);
                if (c == '"') quoted = !quoted;
                else if (!quoted && c == '[') depth++;
                else if (!quoted && c == ']') depth--;
            }
            if (!quoted && depth == 1) return new Authority(Integer.parseInt(matcher.group(1)), projected);
        }
        return null;
    }

    private static final class Authority {
        final int epsg;
        final boolean projected;
        Authority(int epsg, boolean projected) { this.epsg = epsg; this.projected = projected; }
        boolean same(Authority other) { return epsg == other.epsg && projected == other.projected; }
    }

    private static TiffDirectory embeddedMask(TiffDirectory base, long width, long height) throws IOException {
        Set<Long> seen = new HashSet<Long>();
        for (long address = base.next; address != 0;) {
            if (!seen.add(address) || seen.size() > 1024) throw new IOException("Invalid TIFF directory chain");
            TiffDirectory directory = base.readAt(address);
            if (isMask(directory, width, height)) return directory;
            address = directory.next;
        }
        if (base.has(330)) {
            TiffDirectory.Field directories = base.require(330);
            if (directories.count > 1024) throw new IOException("Too many TIFF subdirectories");
            for (long i = 0; i < directories.count; i++) {
                TiffDirectory directory = base.readAt(directories.unsigned(i));
                if (isMask(directory, width, height)) return directory;
            }
        }
        return null;
    }

    private static boolean isMask(TiffDirectory directory, long width, long height) throws IOException {
        return (directory.scalar(254, 0) & 4) != 0 && directory.scalar(256) == width && directory.scalar(257) == height;
    }

    @Override public void close() throws IOException {
        if (closed) return;
        closed = true;
        cache.clear();
        data.decoder.close();
        if (mask != null) mask.decoder.close();
        closeChannels();
    }

    private void closeChannels() throws IOException {
        IOException failure = null;
        for (FileChannel file : channels) {
            try {
                file.close();
            } catch (IOException error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        if (failure != null) throw failure;
    }

    private static final class Plane {
        final Path path;
        final FileChannel file;
        final long fileLength;
        final boolean mask, tiled;
        final long width, height, blockWidth, blockHeight, blocksAcross, count, rowBytes;
        final TiffDirectory.Field offsets, sizes;
        final int bits, format, predictor, fillOrder;
        final ByteOrder order;
        final String noData;
        final double noDataValue;
        final long maxRaw, maxCompressed, predictorScratch;
        final TiffCompressor.Decoder decoder;

        Plane(Path path, FileChannel file, TiffDirectory directory, boolean mask) throws IOException {
            this.path = path;
            this.file = file;
            this.fileLength = file.size();
            this.mask = mask;
            this.width = directory.scalar(256);
            this.height = directory.scalar(257);
            this.order = directory.order;
            if (width <= 0 || height <= 0 || width > UINT32_MAX || height > UINT32_MAX)
                throw new IOException("Unsupported TIFF image dimensions");
            if (directory.scalar(277, 1) != 1 || directory.scalar(274, 1) != 1)
                throw new IOException("Only single-band TIFF with Orientation=1 is supported");
            // Both planar configurations have the same block layout with one sample per pixel.
            long planarConfiguration = directory.scalar(284, 1);
            if (planarConfiguration != 1 && planarConfiguration != 2)
                throw new IOException("Unsupported TIFF PlanarConfiguration " + planarConfiguration);
            this.bits = Math.toIntExact(directory.scalar(258, 1));
            this.format = Math.toIntExact(directory.scalar(339, 1));
            this.predictor = Math.toIntExact(directory.scalar(317, 1));
            this.fillOrder = Math.toIntExact(directory.scalar(266, 1));
            if (mask) {
                if ((bits != 1 && bits != 8) || format != 1 || predictor != 1 || (fillOrder != 1 && fillOrder != 2))
                    throw new IOException("Unsupported TIFF mask encoding");
            } else {
                if ((bits != 8 && bits != 16 && bits != 32) || (format != 1 && format != 2 && (format != 3 || bits != 32)))
                    throw new IOException("Unsupported TIFF BitsPerSample/SampleFormat " + bits + "/" + format);
                if (predictor < 1 || predictor > 3 || (predictor == 3 && format != 3) || fillOrder != 1)
                    throw new IOException("Unsupported TIFF predictor or fill order " + predictor + "/" + fillOrder);
            }
            this.noData = directory.has(42113) && !mask ? directory.require(42113).ascii(128).trim() : null;
            this.noDataValue = parseNoData(noData);
            this.tiled = directory.has(324);
            blockWidth = tiled ? directory.scalar(322) : width;
            blockHeight = tiled ? directory.scalar(323) : Math.min(height, directory.scalar(278, height));
            if (blockWidth <= 0 || blockHeight <= 0 || blockWidth > UINT32_MAX || blockHeight > UINT32_MAX)
                throw new IOException("Invalid TIFF native block dimensions");
            blocksAcross = (width - 1) / blockWidth + 1;
            count = Math.multiplyExact(blocksAcross, (height - 1) / blockHeight + 1);
            offsets = directory.require(tiled ? 324 : 273);
            sizes = directory.require(tiled ? 325 : 279);
            if (offsets.count != count || sizes.count != count)
                throw new IOException("TIFF offsets and byte counts do not match geometry");
            offsets.validateRange();
            sizes.validateRange();
            rowBytes = (blockWidth * bits + 7) / 8;
            maxRaw = Math.multiplyExact(rowBytes, blockHeight);
            predictorScratch = predictor == 3 ? rowBytes : 0;
            long largest = 0;
            for (long block = 0; block < count; block++)
                largest = Math.max(largest, sizes.unsigned(block));
            maxCompressed = largest;
            if (maxRaw > MAX_ARRAY_BYTES || maxCompressed > MAX_ARRAY_BYTES)
                throw new IOException("A native TIFF block exceeds the maximum Java array length");
            int compression = Math.toIntExact(directory.scalar(259, 1));
            decoder = new TiffCompressor.Decoder(compression);
        }

        private static double parseNoData(String text) throws IOException {
            if (text == null || text.equalsIgnoreCase("nan")) return Double.NaN;
            if (text.equalsIgnoreCase("inf") || text.equalsIgnoreCase("+inf")) return Double.POSITIVE_INFINITY;
            if (text.equalsIgnoreCase("-inf")) return Double.NEGATIVE_INFINITY;
            try {
                return Double.parseDouble(text);
            } catch (NumberFormatException error) {
                throw new IOException("Invalid TIFF NoData value " + text, error);
            }
        }

        int rawLength(long block) {
            long rows = tiled ? blockHeight : Math.min(blockHeight, height - block * blockHeight);
            return Math.toIntExact(rowBytes * rows);
        }

        long bandBytes(long row, int rows) {
            long start = row / blockHeight, last = (row + rows - 1) / blockHeight;
            long span = (last - start + 1) * blockHeight;
            if (!tiled) span = Math.min(span, height - start * blockHeight);
            long cells = Math.multiplyExact(Math.multiplyExact(span, rowBytes), blocksAcross);
            long blocks = Math.multiplyExact(last - start + 1, blocksAcross);
            return Math.addExact(cells, Math.multiplyExact(blocks, 96));
        }

        byte[] sparse(int bytes) {
            byte[] raw = new byte[bytes];
            if (noData == null || noDataValue == 0) return raw;
            ByteBuffer out = ByteBuffer.wrap(raw).order(order);
            while (out.hasRemaining()) {
                if (format == 3) out.putFloat((float) noDataValue);
                else if (bits == 8) out.put((byte) (long) noDataValue);
                else if (bits == 16) out.putShort((short) (long) noDataValue);
                else out.putInt((int) (long) noDataValue);
            }
            return raw;
        }

        void applyMask(byte[] raw, int row, int column, int length, boolean[] valid, int offset) {
            for (int i = 0; i < length; i++, column++) {
                if (bits == 8) valid[offset + i] &= raw[row + column] != 0;
                else {
                    int flag = fillOrder == 1 ? (128 >>> (column & 7)) : (1 << (column & 7));
                    valid[offset + i] &= (raw[row + (column >>> 3)] & flag) != 0;
                }
            }
        }

        void copySamples(ByteBuffer decoded, int row, int column, int length,
                         float[] values, boolean[] valid, int offset) {
            int bytes = bits / 8;
            decoded.position(row + column * bytes);
            if (format == 3) {
                float missing = (float) noDataValue;
                if (values != null) {
                    decoded.asFloatBuffer().get(values, offset, length);
                    for (int i = offset; i < offset + length; i++)
                        valid[i] = Float.isFinite(values[i]) && values[i] != missing;
                } else {
                    for (int i = offset; i < offset + length; i++) {
                        float value = decoded.getFloat();
                        valid[i] = Float.isFinite(value) && value != missing;
                    }
                }
            } else {
                for (int i = offset; i < offset + length; i++) {
                    long number;
                    if (bits == 8) {
                        byte value = decoded.get();
                        number = format == 1 ? value & 255 : value;
                    } else if (bits == 16) {
                        short value = decoded.getShort();
                        number = format == 1 ? unsignedShort(value) : value;
                    } else {
                        int value = decoded.getInt();
                        number = format == 1 ? unsignedInt(value) : value;
                    }
                    valid[i] = number != noDataValue;
                    if (values != null) values[i] = number;
                }
            }
        }
    }
}

