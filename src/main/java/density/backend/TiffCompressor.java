package density.backend;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

final class TiffCompressor {
    static final int NONE = 1, LZW = 5, DEFLATE = 8, LEGACY_DEFLATE = 32946, PACK_BITS = 32773;

    private TiffCompressor() {}

    static long maxBytes(int type, long length) {
        if (type == NONE) return length;
        if (type == LZW) return TiffLzw.maxBytes(length);
        // zlib compressBound for default window and memory levels.
        long overhead = (length >>> 12) + (length >>> 14) + (length >>> 25) + 13;
        return Math.addExact(length, overhead);
    }


    static byte[] predictorEncode(byte[] raw, int predictor, int columns, int bytes, ByteOrder order) {
        if (predictor == 1) return raw;
        int rowBytes = Math.multiplyExact(columns, bytes);
        byte[] transformed = new byte[raw.length];
        if (predictor == 2) {
            System.arraycopy(raw, 0, transformed, 0, raw.length);
            ByteBuffer data = ByteBuffer.wrap(transformed).order(order);
            for (int row = 0; row < raw.length; row += rowBytes) {
                for (int i = row + rowBytes - bytes; i > row; i -= bytes) {
                    if (bytes == 1) transformed[i] = (byte) (transformed[i] - transformed[i - 1]);
                    else if (bytes == 2) data.putShort(i, (short) (data.getShort(i) - data.getShort(i - 2)));
                    else data.putInt(i, data.getInt(i) - data.getInt(i - 4));
                }
            }
        } else {
            for (int row = 0; row < raw.length; row += rowBytes) {
                for (int plane = 0; plane < bytes; plane++) {
                    int sourceByte = order == ByteOrder.BIG_ENDIAN ? plane : bytes - 1 - plane;
                    for (int col = 0; col < columns; col++)
                        transformed[row + plane * columns + col] = raw[row + col * bytes + sourceByte];
                }
                for (int i = row + rowBytes - 1; i > row; i--) transformed[i] -= transformed[i - 1];
            }
        }
        return transformed;
    }

    static void predictorDecode(byte[] raw, int predictor, int columns, int bytes, ByteOrder order) {
        if (predictor == 1) return;
        int rowBytes = Math.multiplyExact(columns, bytes);
        if (predictor == 2) {
            ByteBuffer data = ByteBuffer.wrap(raw).order(order);
            for (int row = 0; row < raw.length; row += rowBytes) {
                for (int i = row + bytes; i < row + rowBytes; i += bytes) {
                    if (bytes == 1) raw[i] += raw[i - 1];
                    else if (bytes == 2) data.putShort(i, (short) (data.getShort(i) + data.getShort(i - 2)));
                    else data.putInt(i, data.getInt(i) + data.getInt(i - 4));
                }
            }
        } else {
            byte[] shuffled = new byte[rowBytes];
            for (int row = 0; row < raw.length; row += rowBytes) {
                for (int i = row + 1; i < row + rowBytes; i++) raw[i] += raw[i - 1];
                System.arraycopy(raw, row, shuffled, 0, rowBytes);
                for (int plane = 0; plane < bytes; plane++) {
                    int destinationByte = order == ByteOrder.BIG_ENDIAN ? plane : bytes - 1 - plane;
                    for (int col = 0; col < columns; col++)
                        raw[row + col * bytes + destinationByte] = shuffled[plane * columns + col];
                }
            }
        }
    }

    static final class Encoder implements Closeable {
        private final Deflater deflater;
        private final TiffLzw.Encoder lzw;

        Encoder(int type, int level) {
            deflater = type == DEFLATE ? new Deflater(level) : null;
            lzw = type == LZW ? new TiffLzw.Encoder() : null;
        }

        byte[] encode(byte[] raw) {
            if (lzw != null) return lzw.encode(raw);
            if (deflater == null) return raw;
            byte[] output = new byte[Math.toIntExact(maxBytes(DEFLATE, raw.length))];
            deflater.reset();
            deflater.setInput(raw);
            deflater.finish();
            int used = 0;
            while (!deflater.finished()) {
                int count = deflater.deflate(output, used, output.length - used);
                if (count == 0 && !deflater.finished()) throw new IllegalStateException("Deflate exceeded its block bound");
                used += count;
            }
            return Arrays.copyOf(output, used);
        }

        @Override public void close() {
            if (deflater != null) deflater.end();
        }
    }

    static final class Decoder implements Closeable {
        private final int type;
        private final Inflater inflater;
        private final TiffLzw.Decoder lzw;
        private final byte[] overflow = new byte[1];

        Decoder(int type) throws IOException {
            this.type = type;
            if (type != NONE && type != DEFLATE && type != LEGACY_DEFLATE && type != LZW && type != PACK_BITS)
                throw new IOException("Unsupported TIFF Compression=" + type + "; expected None, Deflate, LZW, or PackBits");
            inflater = type == DEFLATE || type == LEGACY_DEFLATE ? new Inflater() : null;
            lzw = type == LZW ? new TiffLzw.Decoder() : null;
        }

        byte[] decode(byte[] encoded, int size) throws IOException {
            if (type == NONE) {
                if (encoded.length != size) throw new IOException("Invalid uncompressed TIFF block size");
                return encoded;
            }
            if (lzw != null) return lzw.decode(encoded, size);
            if (type == PACK_BITS) return unpack(encoded, size);
            byte[] raw = new byte[size];
            inflater.reset();
            inflater.setInput(encoded);
            int used = 0;
            try {
                while (used < size && !inflater.finished()) {
                    int count = inflater.inflate(raw, used, size - used);
                    if (count == 0) break;
                    used += count;
                }
                if (used != size || (!inflater.finished() && inflater.inflate(overflow) != 0) || !inflater.finished())
                    throw new IOException("Deflate TIFF block does not match its declared decoded size");
                return raw;
            } catch (DataFormatException e) {
                throw new IOException("Invalid TIFF Deflate data", e);
            }
        }

        private static byte[] unpack(byte[] input, int size) throws IOException {
            byte[] output = new byte[size];
            int read = 0, written = 0;
            while (read < input.length && written < size) {
                int control = input[read++];
                if (control == -128) continue;
                int count = Math.abs(control) + 1;
                if (count > size - written || (control >= 0 ? count : 1) > input.length - read)
                    throw new IOException("Invalid PackBits TIFF run");
                if (control >= 0) {
                    System.arraycopy(input, read, output, written, count);
                    read += count;
                } else {
                    Arrays.fill(output, written, written + count, input[read++]);
                }
                written += count;
            }
            if (written != size) throw new IOException("Truncated PackBits TIFF block");
            return output;
        }

        @Override public void close() {
            if (inflater != null) inflater.end();
        }
    }
}
