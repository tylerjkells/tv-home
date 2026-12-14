package com.mihir.tvhome;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * A small QR code maker for the guest Wi-Fi card (ISO/IEC 18004): byte mode, error correction level
 * M (still reads with about 15% of it smudged), versions 1 to 10, so up to 213 bytes, plenty for a
 * network name and password. Plain Java with no Android parts, so it can be checked on a PC.
 */
final class QrCode {

    // Level M, per version 1 to 10: error correction codewords per block, and the number of blocks.
    private static final int[] ECC_PER_BLOCK = {0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26};
    private static final int[] BLOCKS = {0, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5};
    private static final int[][] ALIGNMENT = {{}, {}, {6, 18}, {6, 22}, {6, 26}, {6, 30}, {6, 34},
            {6, 22, 38}, {6, 24, 42}, {6, 26, 46}, {6, 28, 50}};
    private static final int MAX_VERSION = 10;

    final int version, size;
    private final boolean[][] dark;      // [y][x]
    private final boolean[][] reserved;  // finders, timing, alignment, format and version areas

    /** The code for this text, or null if it's too long for version 10. */
    static QrCode encode(String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        for (int v = 1; v <= MAX_VERSION; v++) {
            if (4 + countBits(v) + data.length * 8 <= dataCodewords(v) * 8) return new QrCode(v, data);
        }
        return null;
    }

    boolean isDark(int x, int y) {
        return dark[y][x];
    }

    /**
     * What phone cameras read as "join this Wi-Fi": WIFI:T:WPA;S:name;P:password;; with \ ; , : and "
     * escaped. security is "wpa" (WPA2/WPA3), "sae" (WPA3 only) or "open".
     */
    static String wifi(String ssid, String password, String security) {
        String type = "open".equals(security) ? "nopass" : "sae".equals(security) ? "SAE" : "WPA";
        StringBuilder s = new StringBuilder("WIFI:T:").append(type).append(";S:").append(escape(ssid)).append(';');
        if (!"open".equals(security)) s.append("P:").append(escape(password)).append(';');
        return s.append(';').toString();
    }

    private static String escape(String s) {
        return s.replaceAll("([\\\\;,:\"])", "\\\\$1");
    }

    private QrCode(int version, byte[] data) {
        this.version = version;
        size = version * 4 + 17;
        dark = new boolean[size][size];
        reserved = new boolean[size][size];
        drawFunctionPatterns();
        drawCodewords(withErrorCorrection(dataCodewords(data)));
        // Try all eight masks and keep the one that's easiest for cameras (lowest penalty).
        int best = 0;
        long bestPenalty = Long.MAX_VALUE;
        for (int m = 0; m < 8; m++) {
            applyMask(m);
            drawFormat(m);
            long p = penalty();
            if (p < bestPenalty) {
                best = m;
                bestPenalty = p;
            }
            applyMask(m); // masking twice undoes it
        }
        applyMask(best);
        drawFormat(best);
    }

    // ---------------------------------------------------------------- data

    private static int countBits(int version) {
        return version <= 9 ? 8 : 16;
    }

    /** Modules left for data and error correction once the fixed patterns are drawn. */
    private static int rawCodewords(int v) {
        int modules = (16 * v + 128) * v + 64;
        if (v >= 2) {
            int align = v / 7 + 2;
            modules -= (25 * align - 10) * align - 55;
            if (v >= 7) modules -= 36;
        }
        return modules / 8;
    }

    private static int dataCodewords(int v) {
        return rawCodewords(v) - ECC_PER_BLOCK[v] * BLOCKS[v];
    }

    /** Byte mode header, the bytes, a terminator, then the standard 0xEC 0x11 padding. */
    private byte[] dataCodewords(byte[] data) {
        int capacity = dataCodewords(version);
        Bits bits = new Bits(capacity * 8);
        bits.add(0b0100, 4);
        bits.add(data.length, countBits(version));
        for (byte b : data) bits.add(b & 0xFF, 8);
        bits.add(0, Math.min(4, capacity * 8 - bits.length));
        bits.add(0, (8 - bits.length % 8) % 8);
        for (int pad = 0xEC; bits.length < capacity * 8; pad ^= 0xEC ^ 0x11) bits.add(pad, 8);
        return bits.bytes;
    }

    /** Split into blocks, add Reed-Solomon codewords to each, and interleave them. */
    private byte[] withErrorCorrection(byte[] data) {
        int blocks = BLOCKS[version], eccLen = ECC_PER_BLOCK[version], raw = rawCodewords(version);
        int shortBlocks = blocks - raw % blocks;
        int shortLen = raw / blocks; // data + error correction in a short block
        byte[] divisor = rsDivisor(eccLen);
        byte[][] blockData = new byte[blocks][];
        byte[][] blockEcc = new byte[blocks][];
        for (int b = 0, k = 0; b < blocks; b++) {
            int len = shortLen - eccLen + (b < shortBlocks ? 0 : 1);
            blockData[b] = Arrays.copyOfRange(data, k, k + len);
            blockEcc[b] = rsRemainder(blockData[b], divisor);
            k += len;
        }
        byte[] out = new byte[raw];
        int n = 0;
        for (int i = 0; i <= shortLen - eccLen; i++) {
            for (int b = 0; b < blocks; b++) if (i < blockData[b].length) out[n++] = blockData[b][i];
        }
        for (int i = 0; i < eccLen; i++) {
            for (int b = 0; b < blocks; b++) out[n++] = blockEcc[b][i];
        }
        return out;
    }

    private static byte[] rsDivisor(int degree) {
        byte[] result = new byte[degree];
        result[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) {
                result[j] = (byte) gfMultiply(result[j] & 0xFF, root);
                if (j + 1 < degree) result[j] ^= result[j + 1];
            }
            root = gfMultiply(root, 0x02);
        }
        return result;
    }

    private static byte[] rsRemainder(byte[] data, byte[] divisor) {
        byte[] result = new byte[divisor.length];
        for (byte b : data) {
            int factor = (b ^ result[0]) & 0xFF;
            System.arraycopy(result, 1, result, 0, result.length - 1);
            result[result.length - 1] = 0;
            for (int i = 0; i < result.length; i++) result[i] ^= (byte) gfMultiply(divisor[i] & 0xFF, factor);
        }
        return result;
    }

    /** Multiplication in GF(256) with the QR polynomial x^8 + x^4 + x^3 + x^2 + 1. */
    private static int gfMultiply(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            z ^= ((y >>> i) & 1) * x;
        }
        return z;
    }

    // ---------------------------------------------------------------- drawing

    private void set(int x, int y, boolean on) {
        dark[y][x] = on;
        reserved[y][x] = true;
    }

    private void drawFunctionPatterns() {
        for (int i = 0; i < size; i++) {
            set(6, i, i % 2 == 0);
            set(i, 6, i % 2 == 0);
        }
        drawFinder(3, 3);
        drawFinder(size - 4, 3);
        drawFinder(3, size - 4);
        int[] at = ALIGNMENT[version];
        int last = at.length - 1;
        for (int i = 0; i < at.length; i++) {
            for (int j = 0; j < at.length; j++) {
                boolean underFinder = (i == 0 && j == 0) || (i == 0 && j == last) || (i == last && j == 0);
                if (!underFinder) drawAlignment(at[i], at[j]);
            }
        }
        drawFormat(0); // reserves the format area; the real bits go in once the mask is chosen
        drawVersion();
    }

    /** The big corner square, with its light border. */
    private void drawFinder(int cx, int cy) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int ring = Math.max(Math.abs(dx), Math.abs(dy)), x = cx + dx, y = cy + dy;
                if (x >= 0 && x < size && y >= 0 && y < size) set(x, y, ring != 2 && ring != 4);
            }
        }
    }

    private void drawAlignment(int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) set(cx + dx, cy + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
        }
    }

    /** Error correction level (M is 00) and mask, BCH-protected, in its two copies. */
    private void drawFormat(int mask) {
        int data = mask; // level M's two bits are 00
        int rem = data;
        for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        int bits = (data << 10 | rem) ^ 0x5412;
        for (int i = 0; i <= 5; i++) set(8, i, bit(bits, i));
        set(8, 7, bit(bits, 6));
        set(8, 8, bit(bits, 7));
        set(7, 8, bit(bits, 8));
        for (int i = 9; i < 15; i++) set(14 - i, 8, bit(bits, i));
        for (int i = 0; i < 8; i++) set(size - 1 - i, 8, bit(bits, i));
        for (int i = 8; i < 15; i++) set(8, size - 15 + i, bit(bits, i));
        set(8, size - 8, true); // the one module that's always dark
    }

    /** Versions 7 and up spell out their number, BCH-protected, by two corners. */
    private void drawVersion() {
        if (version < 7) return;
        int rem = version;
        for (int i = 0; i < 12; i++) rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
        int bits = version << 12 | rem;
        for (int i = 0; i < 18; i++) {
            boolean on = bit(bits, i);
            int a = size - 11 + i % 3, b = i / 3;
            set(a, b, on);
            set(b, a, on);
        }
    }

    /** Lay the bits in two-column stripes, zigzagging up and down from the bottom-right corner. */
    private void drawCodewords(byte[] data) {
        int i = 0;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5; // skip the vertical timing line
            for (int vert = 0; vert < size; vert++) {
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    boolean upward = ((right + 1) & 2) == 0;
                    int y = upward ? size - 1 - vert : vert;
                    if (!reserved[y][x] && i < data.length * 8) {
                        dark[y][x] = bit(data[i >>> 3], 7 - (i & 7));
                        i++;
                    }
                }
            }
        }
    }

    private void applyMask(int mask) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (reserved[y][x]) continue;
                boolean flip;
                switch (mask) {
                    case 0: flip = (x + y) % 2 == 0; break;
                    case 1: flip = y % 2 == 0; break;
                    case 2: flip = x % 3 == 0; break;
                    case 3: flip = (x + y) % 3 == 0; break;
                    case 4: flip = (x / 3 + y / 2) % 2 == 0; break;
                    case 5: flip = x * y % 2 + x * y % 3 == 0; break;
                    case 6: flip = (x * y % 2 + x * y % 3) % 2 == 0; break;
                    default: flip = ((x + y) % 2 + x * y % 3) % 2 == 0;
                }
                if (flip) dark[y][x] = !dark[y][x];
            }
        }
    }

    // ---------------------------------------------------------------- mask choice

    /** The standard's four penalties: long runs, 2x2 blocks, finder look-alikes, and dark balance. */
    private long penalty() {
        long p = 0;
        boolean[] column = new boolean[size];
        for (int i = 0; i < size; i++) {
            p += linePenalty(dark[i]);
            for (int y = 0; y < size; y++) column[y] = dark[y][i];
            p += linePenalty(column);
        }
        int darkCount = 0;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (dark[y][x]) darkCount++;
                if (x + 1 < size && y + 1 < size && dark[y][x] == dark[y][x + 1]
                        && dark[y][x] == dark[y + 1][x] && dark[y][x] == dark[y + 1][x + 1]) p += 3;
            }
        }
        int percent = darkCount * 100 / (size * size);
        p += 10L * (Math.abs(percent - 50) / 5);
        return p;
    }

    private static int linePenalty(boolean[] m) {
        int p = 0, run = 1;
        for (int i = 1; i <= m.length; i++) {
            if (i < m.length && m[i] == m[i - 1]) {
                run++;
            } else {
                if (run >= 5) p += 3 + run - 5;
                run = 1;
            }
        }
        for (int i = 0; i + 7 <= m.length; i++) {
            boolean finderLike = m[i] && !m[i + 1] && m[i + 2] && m[i + 3] && m[i + 4] && !m[i + 5] && m[i + 6];
            if (finderLike && (allLight(m, i - 4, i) || allLight(m, i + 7, i + 11))) p += 40;
        }
        return p;
    }

    /** Outside the code counts as light: that's the quiet zone around it. */
    private static boolean allLight(boolean[] m, int from, int to) {
        for (int i = from; i < to; i++) if (i >= 0 && i < m.length && m[i]) return false;
        return true;
    }

    private static boolean bit(int x, int i) {
        return ((x >>> i) & 1) != 0;
    }

    /** A bit stream that fills a fixed number of bytes. */
    private static final class Bits {
        final byte[] bytes;
        int length;

        Bits(int capacityBits) {
            bytes = new byte[capacityBits / 8];
        }

        void add(int value, int count) {
            for (int i = count - 1; i >= 0; i--, length++) {
                if (((value >>> i) & 1) != 0) bytes[length >>> 3] |= (byte) (0x80 >>> (length & 7));
            }
        }
    }
}
