package density.backend;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static density.backend.TiffDirectory.*;

/** Writes independently compressed TIFF blocks and a disk-backed recovery index. */
public final class GeoTiffWriter {
    private static final ByteOrder ORDER = ByteOrder.LITTLE_ENDIAN;
    private static final int HASH_SIZE = 32, RECORD_SIZE = 16 + HASH_SIZE, INDEX_HEADER = 8 + HASH_SIZE;
    private static final int MAX_BLOCK_ARRAY = Integer.MAX_VALUE - 8;
    private static final long INDEX_MAGIC = 0x3144584946464954L;
    private static final long IFD_ALLOWANCE = 1024L;

    public enum SampleType {
        UINT8(1, 1), UINT16(2, 1), FLOAT32(4, 3);

        public final int bytes;
        private final int format;

        SampleType(int bytes, int format) {
            this.bytes = bytes;
            this.format = format;
        }
    }

    public enum Compression {
        NONE(TiffCompressor.NONE), DEFLATE(TiffCompressor.DEFLATE), LZW(TiffCompressor.LZW);

        private final int tag;

        Compression(int tag) { this.tag = tag; }
    }

    /** Output blocks are strips when blockWidth equals image width, otherwise TIFF tiles. */
    public static final class Layout {
        public final GridGeometry geometry;
        public final SampleType sampleType;
        public final Compression compression;
        public final int level, blockWidth, blockHeight, predictor;
        public final long blockCount, bytesPerBlockUpperBound;
        public final boolean tiled, bigTiff;
        public final String noData;

        private final long tilesAcross;
        private final int nominalBytes;
        private final byte[] metadataXml;
        private final byte[] signature;

        public Layout(GridGeometry geometry, SampleType sampleType, Compression compression, int level,
                      int blockWidth, int blockHeight, String noData, boolean forceBigTiff) {
            this(geometry, sampleType, compression, level, blockWidth, blockHeight, noData, forceBigTiff, null, 1);
        }

        public Layout(GridGeometry geometry, SampleType sampleType, Compression compression, int level,
                      int blockWidth, int blockHeight, String noData, boolean forceBigTiff, Map<String,String> metadata) {
            this(geometry, sampleType, compression, level, blockWidth, blockHeight, noData, forceBigTiff, metadata, 1);
        }

        public Layout(GridGeometry geometry, SampleType sampleType, Compression compression, int level,
                      int blockWidth, int blockHeight, String noData, boolean forceBigTiff,
                      Map<String,String> metadata, int predictor) {
            this.geometry = geometry;
            this.sampleType = sampleType;
            this.compression = compression;
            if (blockWidth <= 0 || blockWidth > geometry.width || blockHeight <= 0)
                throw new IllegalArgumentException("Invalid TIFF block dimensions");
            if (level < -1 || level > 9) throw new IllegalArgumentException("Deflate level must be between -1 and 9");
            if (predictor < 1 || predictor > 3 || (predictor == 2 && sampleType == SampleType.FLOAT32) ||
                    (predictor == 3 && sampleType != SampleType.FLOAT32) ||
                    (predictor != 1 && compression == Compression.NONE))
                throw new IllegalArgumentException("TIFF predictor is incompatible with its sample type or compression");
            this.blockWidth = blockWidth;
            this.blockHeight = blockHeight;
            this.level = level;
            this.noData = validateNoData(noData, sampleType);
            this.predictor = predictor;
            this.tiled = blockWidth < geometry.width;
            if (tiled && (blockWidth % 16 != 0 || blockHeight % 16 != 0))
                throw new IllegalArgumentException("TIFF tile dimensions must be multiples of 16");
            this.tilesAcross = divideRoundUp(geometry.width, blockWidth);
            this.blockCount = Math.multiplyExact(tilesAcross, divideRoundUp(geometry.height, blockHeight));
            long raw = Math.multiplyExact((long) blockWidth * (tiled ? blockHeight : Math.min(blockHeight, geometry.height)),
                    sampleType.bytes);
            if (raw > MAX_BLOCK_ARRAY)
                throw new IllegalArgumentException("TIFF block is too large for a Java array");
            this.nominalBytes = (int) raw;
            this.bytesPerBlockUpperBound = TiffCompressor.maxBytes(compression.tag, raw);
            if (bytesPerBlockUpperBound > MAX_BLOCK_ARRAY)
                throw new IllegalArgumentException("Compressed TIFF block can exceed Java array limits");
            this.metadataXml = metadata(metadata);
            long classicBound = Math.addExact(IFD_ALLOWANCE + metadataXml.length,
                    Math.multiplyExact(bytesPerBlockUpperBound + 8, blockCount));
            this.bigTiff = forceBigTiff || classicBound > UINT32_MAX;
            long largeMetadata = Math.multiplyExact(16L, blockCount);
            Math.addExact(IFD_ALLOWANCE + metadataXml.length,
                    Math.addExact(Math.multiplyExact(bytesPerBlockUpperBound, blockCount), largeMetadata));
            this.signature = layoutSignature();
        }

        public long blockCount() { return blockCount; }

        long maximumFileBytes() {
            return (bigTiff ? 16L : 8L) * blockCount + bytesPerBlockUpperBound * blockCount + IFD_ALLOWANCE + metadataXml.length;
        }

        long checkpointIndexBytes() {
            return Math.addExact(INDEX_HEADER, Math.multiplyExact(RECORD_SIZE, blockCount));
        }

        public long blockRow(long block) {
            checkBlock(block);
            return (block / tilesAcross) * blockHeight;
        }

        public long blockColumn(long block) {
            checkBlock(block);
            return (block % tilesAcross) * blockWidth;
        }

        public int blockRows(long block) {
            return (int) Math.min(blockHeight, geometry.height - blockRow(block));
        }

        public int blockColumns(long block) {
            return (int) Math.min(blockWidth, geometry.width - blockColumn(block));
        }

        /** Edge tiles include padding, while the last strip can be short. */
        public int rawBytes(long block) {
            checkBlock(block);
            return tiled ? nominalBytes : Math.toIntExact((long) blockWidth * blockRows(block) * sampleType.bytes);
        }

        public byte[] compress(byte[] littleEndianSamples) {
            try (BlockEncoder encoder = newEncoder()) {
                return encoder.compress(littleEndianSamples);
            }
        }

        public BlockEncoder newEncoder() { return new BlockEncoder(this); }

        private void checkBlock(long block) {
            if (block < 0 || block >= blockCount) throw new IllegalArgumentException("Invalid TIFF block index " + block);
        }

        private byte[] layoutSignature() {
            String fields = geometry.width + "|" + geometry.height + "|" + geometry.originX + "|" + geometry.xScale +
                    "|" + geometry.xShear + "|" + geometry.originY + "|" + geometry.yShear + "|" + geometry.yScale +
                    "|" + geometry.epsg + "|" + geometry.projected + "|" + geometry.pixelIsPoint + "|" +
                    sampleType + "|" + compression + "|" + level + "|" + predictor + "|" + blockWidth + "|" +
                    blockHeight + "|" + noData + "|" + bigTiff;
            MessageDigest digest = digest();
            digest.update(fields.getBytes(StandardCharsets.US_ASCII));
            return digest.digest(metadataXml);
        }
    }

    public static final class BlockEncoder implements Closeable {
        private final Layout layout;
        private final TiffCompressor.Encoder encoder;

        private BlockEncoder(Layout layout) {
            this.layout = layout;
            this.encoder = new TiffCompressor.Encoder(layout.compression.tag, layout.level);
        }

        public byte[] compress(byte[] littleEndianSamples) {
            int rowBytes = Math.multiplyExact(layout.blockWidth, layout.sampleType.bytes);
            if (littleEndianSamples.length == 0 || littleEndianSamples.length > layout.nominalBytes ||
                    littleEndianSamples.length % rowBytes != 0 ||
                    (layout.tiled && littleEndianSamples.length != layout.nominalBytes))
                throw new IllegalArgumentException("Incorrect raw TIFF block byte length");
            return encoder.encode(TiffCompressor.predictorEncode(littleEndianSamples, layout.predictor,
                    layout.blockWidth, layout.sampleType.bytes, ORDER));
        }

        @Override public void close() { encoder.close(); }
    }

    private final Path partial, index;
    private final Layout layout;
    private long nextBlock, dataEnd;
    private boolean finished;

    /**
     * Reopen an output at the last block count committed by the enclosing job.
     * The job keeps exclusive ownership and determines when all product appends are durable.
     */
    public GeoTiffWriter(Path partial, Path index, Layout layout, long committedBlocks) throws IOException {
        this.partial = partial;
        this.index = index;
        this.layout = layout;
        this.nextBlock = committedBlocks;
        if (partial.equals(index) || committedBlocks < 0 || committedBlocks > layout.blockCount)
            throw new IllegalArgumentException("Invalid TIFF recovery state");
        initialize();
    }

    public long blockCount() { return layout.blockCount; }

    public long writtenBlocks() { return nextBlock; }

    private void initialize() throws IOException {
        if (Files.isSymbolicLink(partial) || Files.isSymbolicLink(index))
            throw new IOException("TIFF output and index cannot be symbolic links");
        boolean hasPart = Files.exists(partial), hasIndex = Files.exists(index);
        if (nextBlock != 0 && (!hasPart || !hasIndex)) throw new IOException("Committed TIFF data or index missing");
        if (hasIndex) {
            try (FileChannel records = openRead(index)) {
                ByteBuffer header = read(records, 0, INDEX_HEADER, ORDER);
                byte[] signature = new byte[HASH_SIZE];
                long magic = header.getLong();
                header.get(signature);
                if (magic != INDEX_MAGIC || !Arrays.equals(signature, layout.signature))
                    throw new IOException("TIFF index belongs to a different output layout: " + index);
            }
        }
        if (hasPart) {
            try (FileChannel file = openRead(partial)) {
                int prefixBytes = layout.bigTiff ? 8 : 4;
                ByteBuffer prefix = read(file, 0, prefixBytes, ORDER);
                ByteBuffer expected = header(0);
                expected.limit(prefixBytes);
                if (!prefix.equals(expected)) throw new IOException("Invalid partial TIFF header: " + partial);
                if (!hasIndex && (file.size() > headerSize() ||
                        (layout.bigTiff ? read(file, 8, 8, ORDER).getLong() : unsignedInt(read(file, 4, 4, ORDER).getInt())) != 0))
                    throw new IOException("Existing TIFF has no recovery index: " + partial);
            }
        } else {
            try (FileChannel file = FileChannel.open(partial, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                writeFully(file, header(0), 0);
            }
        }
        if (!hasIndex) {
            try (FileChannel records = FileChannel.open(index, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer header = ByteBuffer.allocate(INDEX_HEADER).order(ORDER);
                header.putLong(INDEX_MAGIC).put(layout.signature);
                header.flip();
                writeFully(records, header, 0);
            }
        }
        try (FileChannel file = openWrite(partial); FileChannel records = openWrite(index)) {
            long indexLength = recordPosition(nextBlock);
            if (records.size() < indexLength) throw new IOException("Truncated committed TIFF index: " + index);
            dataEnd = headerSize();
            if (nextBlock > 0) {
                ByteBuffer record = read(records, recordPosition(nextBlock - 1), RECORD_SIZE, ORDER);
                long offset = record.getLong(), length = record.getLong();
                checkRecord(nextBlock - 1, offset, length, file.size());
                dataEnd = offset + length;
                verifyPayload(file, offset, length, record);
            }
            file.truncate(dataEnd);
            records.truncate(indexLength);
            writeFully(file, header(0), 0);
        }
    }

    /** Appends one compressed block; the caller can force a batch with force(). */
    public void append(long block, byte[] compressed) throws IOException {
        if (finished || block != nextBlock || block >= layout.blockCount)
            throw new IllegalArgumentException("Expected next TIFF block " + nextBlock + ", got " + block);
        if (compressed.length == 0 || compressed.length > TiffCompressor.maxBytes(layout.compression.tag, layout.rawBytes(block)) ||
                (layout.compression == Compression.NONE && compressed.length != layout.rawBytes(block)))
            throw new IllegalArgumentException("Compressed TIFF block exceeds its declared bound");
        long end = Math.addExact(dataEnd, compressed.length);
        if (!layout.bigTiff && end > UINT32_MAX) throw new IOException("Classic TIFF offset exceeds 32 bits");
        try (FileChannel file = openWrite(partial)) {
            writeFully(file, ByteBuffer.wrap(compressed), dataEnd);
        }
        ByteBuffer record = ByteBuffer.allocate(RECORD_SIZE).order(ORDER);
        record.putLong(dataEnd).putLong(compressed.length).put(digest().digest(compressed));
        record.flip();
        try (FileChannel records = openWrite(index)) {
            writeFully(records, record, recordPosition(block));
        }
        dataEnd = end;
        nextBlock++;
    }

    /** Forces payload before recording the durable index. */
    public void force() throws IOException {
        try (FileChannel file = openWrite(partial)) {
            file.force(true);
        }
        try (FileChannel records = openWrite(index)) {
            records.force(true);
        }
    }

    /** Byte-for-byte checksum verification of a committed compressed payload. */
    public void verifyBlock(long block) throws IOException {
        if (block < 0 || block >= nextBlock) throw new IllegalArgumentException("Unwritten TIFF block " + block);
        try (FileChannel file = openRead(partial); FileChannel records = openRead(index)) {
            ByteBuffer record = read(records, recordPosition(block), RECORD_SIZE, ORDER);
            long offset = record.getLong(), length = record.getLong();
            checkRecord(block, offset, length, file.size());
            verifyPayload(file, offset, length, record);
        }
    }

    /** Verify a recovery prefix with a fixed number of file handles. */
    public void verifyPrefix() throws IOException {
        try (FileChannel file = openRead(partial); FileChannel records = openRead(index)) {
            long expected = headerSize();
            for (long block = 0; block < nextBlock; block++) {
                ByteBuffer record = read(records, recordPosition(block), RECORD_SIZE, ORDER);
                long offset = record.getLong(), length = record.getLong();
                checkRecord(block, offset, length, file.size());
                if (offset != expected) throw new IOException("Noncontiguous TIFF recovery record for block " + block);
                verifyPayload(file, offset, length, record);
                expected = Math.addExact(expected, length);
            }
        }
    }

    /** Finalizes the partial file. Publish it only after the enclosing job commits the products. */
    public void finish() throws IOException {
        if (finished) return;
        if (nextBlock != layout.blockCount) throw new IOException("Cannot finish TIFF with missing blocks");
        try (FileChannel file = openWrite(partial); FileChannel records = openRead(index)) {
            List<Tag> tags = tags();
            int inlineBytes = layout.bigTiff ? 8 : 4;
            int ifdSize = (layout.bigTiff ? 8 + 20 * tags.size() : 2 + 12 * tags.size()) + inlineBytes;
            long directory = align(dataEnd, inlineBytes);
            long extra = align(directory + ifdSize, inlineBytes);
            ByteBuffer ifd = ByteBuffer.allocate(ifdSize).order(ORDER);
            if (layout.bigTiff) ifd.putLong(tags.size()); else ifd.putShort((short) tags.size());
            for (Tag tag : tags) {
                ifd.putShort((short) tag.id).putShort((short) tag.type);
                putOffset(ifd, tag.count);
                int start = ifd.position();
                long length = tag.bytes();
                if (length <= inlineBytes) {
                    if (tag.data != null) ifd.put(tag.data);
                    else putInlineValues(ifd, records, tag);
                    ifd.position(start + inlineBytes);
                } else {
                    putOffset(ifd, extra);
                    if (tag.data != null) writeFully(file, ByteBuffer.wrap(tag.data), extra);
                    else putIndexValues(file, records, tag, extra);
                    extra = align(Math.addExact(extra, length), inlineBytes);
                }
            }
            putOffset(ifd, 0);
            ifd.flip();
            writeFully(file, ifd, directory);
            file.force(true);
            writeFully(file, header(directory), 0);
            file.force(true);
        }
        finished = true;
    }

    private void checkRecord(long block, long offset, long length, long size) throws IOException {
        if (offset < headerSize() || length <= 0 || length > layout.bytesPerBlockUpperBound)
            throw new IOException("Invalid TIFF recovery record for block " + block);
        checkRange(offset, length, size);
    }

    private static void verifyPayload(FileChannel file, long offset, long length, ByteBuffer record) throws IOException {
        MessageDigest digest = digest();
        byte[] expected = new byte[HASH_SIZE];
        record.get(expected);
        ByteBuffer data = ByteBuffer.allocate((int) Math.min(65536, length));
        long left = length;
        while (left != 0) {
            data.clear();
            int count = (int) Math.min(data.capacity(), left);
            data.limit(count);
            readFully(file, data, offset);
            digest.update(data.array(), 0, count);
            offset += count;
            left -= count;
        }
        if (!MessageDigest.isEqual(expected, digest.digest()))
            throw new IOException("Compressed TIFF checkpoint checksum differs");
    }

    private void putInlineValues(ByteBuffer iff, FileChannel records, Tag tag) throws IOException {
        for (long i = 0; i < tag.count; i++) {
            ByteBuffer record = read(records, recordPosition(i) + tag.recordOffset, 8, ORDER);
            putOffset(iff, record.getLong());
        }
    }

    private void putIndexValues(FileChannel file, FileChannel records, Tag tag, long position) throws IOException {
        int valuesPerPage = 128;
        ByteBuffer page = ByteBuffer.allocate(valuesPerPage * RECORD_SIZE).order(ORDER);
        ByteBuffer values = ByteBuffer.allocate(valuesPerPage * tag.elementBytes).order(ORDER);
        for (long first = 0; first < tag.count;) {
            int count = (int) Math.min(valuesPerPage, tag.count - first);
            page.clear();
            page.limit(count * RECORD_SIZE);
            readFully(records, page, recordPosition(first));
            page.flip();
            values.clear();
            for (int i = 0; i < count; i++) putOffset(values, page.getLong(i * RECORD_SIZE + tag.recordOffset));
            values.flip();
            writeFully(file, values, position);
            position += count * tag.elementBytes;
            first += count;
        }
    }

    private List<Tag> tags() {
        List<Tag> tags = new ArrayList<Tag>();
        GridGeometry grid = layout.geometry;
        tags.add(Tag.uint(256, grid.width));
        tags.add(Tag.uint(257, grid.height));
        tags.add(Tag.ushort(258, layout.sampleType.bytes * 8));
        tags.add(Tag.ushort(259, layout.compression.tag));
        tags.add(Tag.ushort(262, 1));
        tags.add(Tag.ushort(277, 1));
        tags.add(Tag.ushort(284, 1));
        if (layout.predictor != 1) tags.add(Tag.ushort(317, layout.predictor));
        if (layout.tiled) {
            tags.add(Tag.uint(322, layout.blockWidth));
            tags.add(Tag.uint(323, layout.blockHeight));
        } else {
            tags.add(Tag.uint(278, layout.blockHeight));
        }
        tags.add(new Tag(layout.tiled ? 324 : 273, layout.bigTiff ? LONG8 : LONG,
                layout.blockCount, layout.bigTiff ? 8 : 4, null, 0));
        tags.add(new Tag(layout.tiled ? 325 : 279, layout.bigTiff ? LONG8 : LONG,
                layout.blockCount, layout.bigTiff ? 8 : 4, null, 8));
        tags.add(Tag.ushort(339, layout.sampleType.format));
        double originX = grid.originX, originY = grid.originY;
        if (grid.pixelIsPoint) {
            originX += (grid.xScale + grid.xShear) / 2;
            originY += (grid.yShear + grid.yScale) / 2;
        }
        if (grid.xShear == 0 && grid.yShear == 0 && grid.xScale > 0 && grid.yScale < 0) {
            tags.add(Tag.doubles(33550, grid.xScale, -grid.yScale, 0));
            tags.add(Tag.doubles(33922, 0, 0, 0, originX, originY, 0));
        } else {
            tags.add(Tag.doubles(34264, grid.xScale, grid.xShear, 0, originX, grid.yShear, grid.yScale, 0, originY,
                    0, 0, 0, 0, 0, 0, 0, 1));
        }
        tags.add(Tag.ushort(34735, 1, 1, 1, 3, 1024, 0, 1, grid.projected ? 1 : 2, 1025, 0, 1,
                grid.pixelIsPoint ? 2 : 1, grid.projected ? 3072 : 2048, 0, 1, grid.epsg));
        if (layout.metadataXml.length > 0) tags.add(Tag.ascii(42112, layout.metadataXml));
        if (layout.noData != null) tags.add(Tag.ascii(42113, zeroTerminated(layout.noData)));
        tags.sort(Comparator.comparingInt(tag -> tag.id));
        return tags;
    }

    private int headerSize() { return layout.bigTiff ? 16 : 8; }

    private ByteBuffer header(long directory) {
        ByteBuffer header = ByteBuffer.allocate(headerSize()).order(ORDER);
        header.putShort((short) 0x4949).putShort((short) (layout.bigTiff ? 43 : 42));
        if (layout.bigTiff) header.putShort((short) 8).putShort((short) 0);
        putOffset(header, directory);
        header.flip();
        return header;
    }

    private void putOffset(ByteBuffer target, long value) {
        if (layout.bigTiff) target.putLong(value);
        else {
            if (value < 0 || value > UINT32_MAX) throw new IllegalArgumentException("Classic TIFF offset/count overflow");
            target.putInt((int) value);
        }
    }

    private static long recordPosition(long block) {
        return Math.addExact(INDEX_HEADER, Math.multiplyExact(RECORD_SIZE, block));
    }

    private static long divideRoundUp(long number, long divisor) {
        return (number - 1) / divisor + 1;
    }

    private static long align(long position, int boundary) {
        return Math.addExact(position, (boundary - position % boundary) % boundary);
    }

    private static FileChannel openRead(Path path) throws IOException {
        return FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }

    private static FileChannel openWrite(Path path) throws IOException {
        return FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String validateNoData(String text, SampleType sampleType) {
        if (text == null) return null;
        String value = text.trim();
        double number;
        try {
            number = Double.parseDouble(value.equalsIgnoreCase("nan") ? "NaN" : value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid TIFF NoData value " + text, e);
        }
        if (value.length() > 64 || value.matches(".*[dDfFxXpP].*") ||
                (sampleType == SampleType.FLOAT32 && !Double.isNaN(number) && !Float.isFinite((float) number)) ||
                (sampleType != SampleType.FLOAT32 &&
                        (!Double.isFinite(number) || number < 0 || number > (sampleType == SampleType.UINT8 ? 255 : 65535) ||
                        number != Math.rint(number))))
            throw new IllegalArgumentException("NoData does not fit TIFF sample type " + sampleType);
        return Double.isNaN(number) ? "nan" : value;
    }

    private static byte[] metadata(Map<String,String> values) {
        if (values == null || values.isEmpty()) return new byte[0];
        StringBuilder xml = new StringBuilder("<GDALMetadata>\n");
        for (Map.Entry<String,String> entry : new TreeMap<String,String>(values).entrySet()) {
            xml.append("  <Item name=\"").append(xmlEscape(entry.getKey())).append("\">");
            xml.append(xmlEscape(entry.getValue())).append("</Item>\n");
        }
        xml.append("</GDALMetadata>\n");
        return zeroTerminated(xml.toString());
    }

    private static String xmlEscape(String value) {
        if (!StandardCharsets.US_ASCII.newEncoder().canEncode(value) ||
                value.chars().anyMatch(c -> c < 32 && c != '\t' && c != '\r' && c != '\n'))
            throw new IllegalArgumentException("TIFF GDAL metadata must be ASCII text");
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static byte[] zeroTerminated(String value) {
        return (value + "\0").getBytes(StandardCharsets.US_ASCII);
    }

    private static final class Tag {
        final int id, type, elementBytes, recordOffset;
        final long count;
        final byte[] data;

        Tag(int id, int type, long count, int elementBytes, byte[] data, int recordOffset) {
            this.id = id;
            this.type = type;
            this.count = count;
            this.elementBytes = elementBytes;
            this.data = data;
            this.recordOffset = recordOffset;
        }

        static Tag ushort(int id, int... values) {
            ByteBuffer bytes = ByteBuffer.allocate(values.length * 2).order(ORDER);
            for (int value : values) bytes.putShort((short) value);
            return new Tag(id, SHORT, values.length, 2, bytes.array(), -1);
        }

        static Tag uint(int id, long value) {
            byte[] bytes = ByteBuffer.allocate(4).order(ORDER).putInt((int) value).array();
            return new Tag(id, LONG, 1, 4, bytes, -1);
        }

        static Tag doubles(int id, double... values) {
            ByteBuffer bytes = ByteBuffer.allocate(values.length * 8).order(ORDER);
            for (double value : values) bytes.putDouble(value);
            return new Tag(id, DOUBLE, values.length, 8, bytes.array(), -1);
        }

        static Tag ascii(int id, byte[] bytes) {
            return new Tag(id, ASCII, bytes.length, 1, bytes, -1);
        }

        long bytes() { return Math.multiplyExact(count, elementBytes); }
    }
}

