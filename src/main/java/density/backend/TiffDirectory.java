package density.backend;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Parses classic and BigTIFF IFDs and pages large offset/count fields from disk. */
final class TiffDirectory {
    static final int BYTE = 1, ASCII = 2, SHORT = 3, LONG = 4, DOUBLE = 12, IFD = 13, LONG8 = 16, IFD8 = 18;
    static final long UINT32_MAX = 0xffffffffL;
    private static final int PAGE_BYTES = 8192;

    private final FileChannel file;
    final ByteOrder order;
    final boolean bigTiff;
    final long next;
    private final Map<Integer, Field> fields = new HashMap<Integer, Field>();

    private TiffDirectory(FileChannel file, ByteOrder order, boolean bigTiff, long directory) throws IOException {
        this.file = file;
        this.order = order;
        this.bigTiff = bigTiff;
        int countBytes = bigTiff ? 8 : 2;
        int entryBytes = bigTiff ? 20 : 12;
        int inlineBytes = bigTiff ? 8 : 4;
        ByteBuffer header = read(file, directory, countBytes, order);
        long tags = bigTiff ? header.getLong() : unsignedShort(header.getShort());
        if (tags < 0 || tags > 65536)
            throw new IOException("Too many TIFF tags: " + tags);
        long entriesStart = directory + countBytes;
        int entriesLength = (int) tags * entryBytes;
        ByteBuffer entries = read(file, entriesStart, entriesLength + inlineBytes, order);
        for (int i = 0; i < tags; i++) {
            int tag = unsignedShort(entries.getShort());
            int type = unsignedShort(entries.getShort());
            long count = bigTiff ? entries.getLong() : unsignedInt(entries.getInt());
            int valuePosition = entries.position();
            int elementBytes = typeBytes(type);
            if (elementBytes != 0 && count >= 0 && count <= Long.MAX_VALUE / elementBytes) {
                long length = count * elementBytes;
                long address = length <= inlineBytes
                        ? entriesStart + valuePosition
                        : bigTiff ? entries.getLong() : unsignedInt(entries.getInt());
                if (fields.put(tag, new Field(file, tag, type, count, elementBytes, address, order)) != null)
                    throw new IOException("Duplicate TIFF tag " + tag);
            }
            entries.position(valuePosition + inlineBytes);
        }
        next = bigTiff ? entries.getLong() : unsignedInt(entries.getInt());
        if (next < 0) throw new IOException("TIFF next directory offset exceeds signed 64-bit address space");
    }

    static TiffDirectory read(FileChannel file) throws IOException {
        ByteBuffer header = read(file, 0, 8, ByteOrder.BIG_ENDIAN);
        int marker = unsignedShort(header.getShort());
        if (marker == 0x4949) header.order(ByteOrder.LITTLE_ENDIAN);
        else if (marker != 0x4d4d) throw new IOException("Invalid TIFF byte-order marker");
        int version = unsignedShort(header.getShort());
        if (version == 42) {
            long address = unsignedInt(header.getInt());
            if (address < 8) throw new IOException("Missing classic TIFF directory");
            return new TiffDirectory(file, header.order(), false, address);
        }
        if (version == 43) {
            if (unsignedShort(header.getShort()) != 8 || header.getShort() != 0)
                throw new IOException("Unsupported BigTIFF offset encoding");
            long address = read(file, 8, 8, header.order()).getLong();
            if (address < 16) throw new IOException("Missing BigTIFF directory");
            return new TiffDirectory(file, header.order(), true, address);
        }
        throw new IOException("Unsupported TIFF version " + version);
    }

    TiffDirectory readAt(long location) throws IOException {
        if (location < (bigTiff ? 16 : 8)) throw new IOException("Invalid TIFF directory address " + location);
        return new TiffDirectory(file, order, bigTiff, location);
    }

    boolean has(int tag) { return fields.containsKey(tag); }

    Field require(int tag) throws IOException {
        Field field = fields.get(tag);
        if (field == null) throw new IOException("Missing or invalid TIFF tag " + tag);
        return field;
    }

    long scalar(int tag) throws IOException {
        Field field = require(tag);
        if (field.count != 1) throw new IOException("Expected one value for TIFF tag " + tag);
        return field.unsigned(0);
    }

    long scalar(int tag, long fallback) throws IOException {
        return has(tag) ? scalar(tag) : fallback;
    }

    private static int typeBytes(int type) {
        switch (type) {
            case BYTE: case ASCII: case 6: case 7: return 1;
            case SHORT: case 8: return 2;
            case LONG: case 9: case 11: case IFD: return 4;
            case 5: case 10: case DOUBLE: case LONG8: case 17: case IFD8: return 8;
            default: return 0;
        }
    }

    static long unsignedInt(int value) { return value & UINT32_MAX; }
    static int unsignedShort(short value) { return value & 0xffff; }

    static ByteBuffer read(FileChannel file, long position, int count, ByteOrder order) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(count).order(order);
        readFully(file, buffer, position);
        buffer.flip();
        return buffer;
    }

    static void checkRange(long position, long count, long size) throws IOException {
        if (position < 0 || count < 0 || position > size || count > size - position)
            throw new IOException("TIFF bytes " + position + " + " + count + " exceed file size " + size);
    }

    /** Callers validate the range once for large indexed arrays and use paged reads. */
    static void readFully(FileChannel file, ByteBuffer buffer, long position) throws IOException {
        if (position < 0) throw new IOException("Negative TIFF file offset");
        while (buffer.hasRemaining()) {
            int count = file.read(buffer, position);
            if (count <= 0) throw new IOException("Truncated TIFF at byte " + position);
            position += count;
        }
    }

    static void writeFully(FileChannel file, ByteBuffer buffer, long position) throws IOException {
        while (buffer.hasRemaining()) {
            int count = file.write(buffer, position);
            if (count <= 0) throw new IOException("Could not write TIFF bytes at " + position);
            position += count;
        }
    }

    static final class Field {
        final int tag, type, elementBytes;
        final long count, position;
        private final FileChannel file;
        private final ByteOrder order;
        private ByteBuffer page;
        private long pageStart = -1;

        Field(FileChannel file, int tag, int type, long count, int elementBytes, long position, ByteOrder order) {
            this.file = file;
            this.tag = tag;
            this.type = type;
            this.count = count;
            this.elementBytes = elementBytes;
            this.position = position;
            this.order = order;
        }

        void validateRange() throws IOException {
            checkRange(position, count * elementBytes, file.size());
        }

        long unsigned(long index) throws IOException {
            if (index < 0 || index >= count) throw new IOException("Index outside TIFF tag " + tag);
            long byteIndex = index * elementBytes;
            if (page == null) {
                validateRange();
                page = ByteBuffer.allocate((int) Math.min(PAGE_BYTES, count * elementBytes)).order(order);
            }
            if (pageStart == -1 || byteIndex < pageStart || byteIndex - pageStart >= page.limit()) {
                pageStart = byteIndex - byteIndex % PAGE_BYTES;
                page.clear();
                page.limit((int) Math.min(PAGE_BYTES, count * elementBytes - pageStart));
                readFully(file, page, position + pageStart);
                page.flip();
            }
            int offset = (int) (byteIndex - pageStart);
            switch (type) {
                case BYTE: return page.get(offset) & 255;
                case SHORT: return unsignedShort(page.getShort(offset));
                case LONG: case IFD: return unsignedInt(page.getInt(offset));
                case LONG8: case IFD8:
                    long value = page.getLong(offset);
                    if (value >= 0) return value;
                    throw new IOException("TIFF tag " + tag + " exceeds signed 64-bit address space");
                default: throw new IOException("Unsupported unsigned TIFF field type " + type + " in tag " + tag);
            }
        }

        double[] doubles(int maxCount) throws IOException {
            if (type != DOUBLE || count > maxCount)
                throw new IOException("Invalid DOUBLE TIFF tag " + tag);
            validateRange();
            ByteBuffer bytes = read(file, position, (int) count * 8, order);
            double[] values = new double[(int) count];
            bytes.asDoubleBuffer().get(values);
            return values;
        }

        String ascii(int maxCount) throws IOException {
            if (type != ASCII || count > maxCount)
                throw new IOException("Invalid ASCII TIFF tag " + tag);
            validateRange();
            byte[] bytes = read(file, position, (int) count, order).array();
            int length = 0;
            while (length < bytes.length && bytes[length] != 0) length++;
            return new String(bytes, 0, length, StandardCharsets.US_ASCII);
        }
    }
}

