package density.backend;

import java.io.IOException;
import java.util.Arrays;

/** TIFF 6.0 LZW with MSB-first codes and TIFF's early width change. */
final class TiffLzw {
    private static final int CLEAR = 256, END = 257, FIRST = 258, MAX = 4096;

    private TiffLzw() {}

    static long maxBytes(long length) {
        return Math.addExact(Math.multiplyExact(length, 2), 16);
    }

    static final class Encoder {
        private final int[] keys = new int[8192];
        private final short[] codes = new short[keys.length];

        byte[] encode(byte[] data) {
            BitsOut out = new BitsOut(Math.toIntExact(maxBytes(data.length)));
            Arrays.fill(keys, -1);
            int next = FIRST, width = 9;
            out.write(CLEAR, width);
            if (data.length != 0) {
                int prefix = data[0] & 255;
                for (int i = 1; i < data.length; i++) {
                    int suffix = data[i] & 255;
                    int key = (prefix << 8) | suffix;
                    int slot = (key * 0x9e3779b9) >>> 19;
                    while (keys[slot] != -1 && keys[slot] != key) slot = (slot + 1) & (keys.length - 1);
                    if (keys[slot] == key) {
                        prefix = codes[slot];
                    } else {
                        out.write(prefix, width);
                        keys[slot] = key;
                        codes[slot] = (short) next++;
                        prefix = suffix;
                        if (next == MAX - 2) {
                            out.write(CLEAR, width);
                            Arrays.fill(keys, -1);
                            next = FIRST;
                            width = 9;
                        } else if (next == (1 << width)) {
                            width++;
                        }
                    }
                }
                out.write(prefix, width);
                if (++next == MAX - 2) {
                    out.write(CLEAR, width);
                    width = 9;
                } else if (next == (1 << width)) {
                    width++;
                }
            }
            out.write(END, width);
            return out.finish();
        }
    }

    static final class Decoder {
        private final short[] prefixes = new short[MAX];
        private final byte[] suffixes = new byte[MAX], stack = new byte[MAX];

        byte[] decode(byte[] encoded, int length) throws IOException {
            BitsIn in = new BitsIn(encoded);
            byte[] data = new byte[length];
            int next = FIRST, width = 9, preceding = -1, first = 0, offset = 0;
            if (in.read(width) != CLEAR) throw new IOException("TIFF LZW block lacks its initial clear code");
            while (true) {
                int code = in.read(width);
                if (code == END) break;
                if (code == CLEAR) {
                    next = FIRST;
                    width = 9;
                    preceding = -1;
                    continue;
                }
                if (code > next || (preceding == -1 && code >= 256) || (code == next && next == MAX))
                    throw new IOException("Invalid TIFF LZW code " + code);
                int source = code;
                int size = 0;
                if (source == next) {
                    stack[size++] = (byte) first;
                    source = preceding;
                }
                while (source >= FIRST) {
                    stack[size++] = suffixes[source];
                    source = prefixes[source];
                }
                if (source >= 256) throw new IOException("Invalid TIFF LZW dictionary prefix");
                first = source;
                stack[size++] = (byte) first;
                if (size > length - offset) throw new IOException("TIFF LZW block exceeds its decoded size");
                while (size > 0) data[offset++] = stack[--size];
                if (preceding >= 0 && next < MAX) {
                    prefixes[next] = (short) preceding;
                    suffixes[next++] = (byte) first;
                    if (width < 12 && next == (1 << width) - 1) width++;
                }
                preceding = code;
            }
            if (offset != length) throw new IOException("TIFF LZW block decoded to " + offset + " bytes, expected " + length);
            return data;
        }
    }

    private static final class BitsOut {
        private final byte[] bytes;
        private int position, bits, pending;

        BitsOut(int size) {
            bytes = new byte[size];
        }

        void write(int code, int width) {
            pending = (pending << width) | code;
            bits += width;
            while (bits >= 8) {
                bits -= 8;
                bytes[position++] = (byte) (pending >>> bits);
            }
        }

        byte[] finish() {
            if (bits > 0) bytes[position++] = (byte) (pending << (8 - bits));
            return Arrays.copyOf(bytes, position);
        }
    }

    private static final class BitsIn {
        private final byte[] bytes;
        private int position, bits, pending;

        BitsIn(byte[] bytes) {
            this.bytes = bytes;
        }

        int read(int width) throws IOException {
            while (bits < width) {
                if (position == bytes.length) throw new IOException("Truncated TIFF LZW stream");
                pending = (pending << 8) | (bytes[position++] & 255);
                bits += 8;
            }
            bits -= width;
            return (pending >>> bits) & ((1 << width) - 1);
        }
    }
}
