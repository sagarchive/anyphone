// android/src/app/anyphone/Qr.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Reads the code the Mac shows. Free of Android classes, so it is tested on a desktop.
 *
 * <p>Only what the Mac draws: error correction level M, up to version 20, not mirrored. Anything else is
 * simply not found. More levels need more rows in the two tables.
 */
final class Qr {
    private static final int[] ECC = {0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26};
    private static final int[] BLOCKS = {0, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16};
    private static final String SIGNS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:";
    private static final int[] EXP = new int[512], LOG = new int[256];

    static {
        for (int i = 0, x = 1; i < 255; i++) {
            EXP[i] = EXP[i + 255] = x;
            LOG[x] = i;
            x = x << 1 ^ (x >= 128 ? 0x11D : 0);
        }
    }

    private final int w, h;
    private final boolean[] dark;

    private Qr(int[] pixels, int w, int h) {
        this.w = w;
        this.h = h;
        dark = new boolean[w * h];
        // Darker than its surroundings, so a shadow or a bright lamp does not matter.
        long[] sum = new long[(w + 1) * (h + 1)];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int p = pixels[y * w + x], l = ((p >> 16 & 255) * 3 + (p >> 8 & 255) * 6 + (p & 255)) / 10;
                sum[(y + 1) * (w + 1) + x + 1] = l + sum[y * (w + 1) + x + 1] + sum[(y + 1) * (w + 1) + x] - sum[y * (w + 1) + x];
            }
        }
        int r = Math.max(8, Math.min(w, h) / 14);
        for (int y = 0; y < h; y++) {
            int t = Math.max(0, y - r), b = Math.min(h, y + r + 1);
            for (int x = 0; x < w; x++) {
                int a = Math.max(0, x - r), c = Math.min(w, x + r + 1);
                long all = sum[b * (w + 1) + c] - sum[t * (w + 1) + c] - sum[b * (w + 1) + a] + sum[t * (w + 1) + a];
                // Its eight neighbours count too: that takes out the grain of a dim room.
                int u = Math.max(0, y - 1), d = Math.min(h, y + 2), e = Math.max(0, x - 1), f = Math.min(w, x + 2);
                long here = sum[d * (w + 1) + f] - sum[u * (w + 1) + f] - sum[d * (w + 1) + e] + sum[u * (w + 1) + e];
                dark[y * w + x] = here * (b - t) * (c - a) * 100 < all * (d - u) * (f - e) * 90;
            }
        }
    }

    /** The words in the code in this picture (ARGB), or null. */
    static String read(int[] pixels, int w, int h) {
        return new Qr(pixels, w, h).find();
    }

    private boolean at(double x, double y) {
        int a = (int) Math.floor(x), b = (int) Math.floor(y);
        return a >= 0 && b >= 0 && a < w && b < h && dark[b * w + a];
    }

    // ---- where it is --------------------------------------------------------------------------

    /** A corner square: {x, y, size of a module, times seen}. */
    private List<double[]> corners() {
        List<double[]> found = new ArrayList<>();
        for (int y = 0; y < h; y += 2) {
            int[] run = new int[5];
            boolean was = false;
            for (int x = 0; x <= w; x++) {
                boolean is = x < w && dark[y * w + x];
                if (is == was && x < w) {
                    run[4]++;
                    continue;
                }
                if (was && looksRight(run)) {
                    double[] c = centre(x - run[4] - run[3] - run[2] / 2.0, y + 0.5);
                    if (c != null) add(found, c);
                }
                System.arraycopy(run, 1, run, 0, 4);
                run[4] = 1;
                was = is;
            }
        }
        found.sort((a, b) -> Double.compare(b[3], a[3]));
        return found.size() > 10 ? found.subList(0, 10) : found;
    }

    private static void add(List<double[]> found, double[] c) {
        for (double[] f : found) {
            if (Math.hypot(f[0] - c[0], f[1] - c[1]) > f[2] * 3) continue;
            for (int i = 0; i < 3; i++) f[i] = (f[i] * f[3] + c[i]) / (f[3] + 1);
            f[3]++;
            return;
        }
        found.add(c);
    }

    /** Dark, light, dark, light, dark as 1 : 1 : 3 : 1 : 1. */
    private static boolean looksRight(int[] r) {
        double m = (r[0] + r[1] + r[2] + r[3] + r[4]) / 7.0;
        if (m < 1) return false;
        for (int i = 0; i < 5; i++) {
            if (Math.abs(r[i] - (i == 2 ? 3 * m : m)) > (i == 2 ? 1.2 : 0.7) * m) return false;
        }
        return true;
    }

    private double[] centre(double x, double y) {
        double[] v = across(x, y, 0, 1);
        if (v == null) return null;
        y += v[0];
        double[] s = across(x, y, 1, 0);
        if (s == null || s[1] > v[1] * 2 || v[1] > s[1] * 2) return null;
        return new double[] {x + s[0], y, (s[1] + v[1]) / 2, 1};
    }

    /** Walks both ways from the middle of a corner square: {how far off the middle was, size of a module}. */
    private double[] across(double x, double y, double dx, double dy) {
        int[] r = new int[5];
        int[] ends = new int[2];
        for (int way = 0; way < 2; way++) {
            int s = way == 0 ? -1 : 1, i = way == 0 ? 0 : 1, part = 0;
            for (; part < 3; i++) {
                double a = x + s * i * dx, b = y + s * i * dy;
                boolean in = a >= 0 && b >= 0 && a < w && b < h;
                if (!in && part < 2) return null;
                if (!in || at(a, b) != (part != 1)) {
                    part++;
                    if (part == 1) ends[way] = i;
                    i--;
                    continue;
                }
                r[2 + s * part]++;
            }
        }
        if (!looksRight(r)) return null;
        return new double[] {(ends[1] - ends[0]) / 2.0, (r[0] + r[1] + r[2] + r[3] + r[4]) / 7.0};
    }

    private String find() {
        List<double[]> c = corners();
        List<double[]> tries = new ArrayList<>();
        int n = c.size();
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                for (int k = 0; k < n; k++) {
                    if (i == j || j == k || i == k) continue;
                    double[] a = c.get(i), b = c.get(j), d = c.get(k);
                    double bx = b[0] - a[0], by = b[1] - a[1], dx = d[0] - a[0], dy = d[1] - a[1];
                    double p = Math.hypot(bx, by), q = Math.hypot(dx, dy), turn = (bx * dy - by * dx) / (p * q);
                    // The one with the right angle first, then clockwise.
                    if (turn < 0.8 || p > 1.6 * q || q > 1.6 * p) continue;
                    double big = Math.max(a[2], Math.max(b[2], d[2])), small = Math.min(a[2], Math.min(b[2], d[2]));
                    if (big > 1.8 * small) continue;
                    tries.add(new double[] {i, j, k, (1 - turn) * 2 + Math.abs(Math.log(p / q)) + Math.log(big / small)});
                }
            }
        }
        tries.sort((a, b) -> Double.compare(a[3], b[3]));
        for (double[] t : tries.subList(0, Math.min(12, tries.size()))) {
            String s = read(c.get((int) t[0]), c.get((int) t[1]), c.get((int) t[2]));
            if (s != null) return s;
        }
        return null;
    }

    private String read(double[] a, double[] b, double[] c) {
        double p = Math.hypot(b[0] - a[0], b[1] - a[1]), q = Math.hypot(c[0] - a[0], c[1] - a[1]);
        double m = (size(a, b, p) + size(b, a, p)) / 2, k = (size(a, c, q) + size(c, a, q)) / 2;
        int guess = (int) Math.round(((p / m + q / k) / 2 + 7 - 17) / 4);
        for (int off : new int[] {0, 1, -1, 2, -2}) {
            int v = guess + off;
            if (v < 1 || v >= ECC.length) continue;
            int n = v * 4 + 17;
            double[] plain = {b[0] + c[0] - a[0], b[1] + c[1] - a[1], n - 3.5}, mark = v == 1 ? null : mark(a, b, c, n);
            for (double[] d : mark == null ? new double[][] {plain} : new double[][] {mark, plain}) {
                String s = words(sample(a, b, c, d, n), v);
                if (s != null) return s;
            }
        }
        return null;
    }

    /** The size of a module, measured in the direction of the other corner. */
    private double size(double[] from, double[] to, double far) {
        double[] r = across(from[0], from[1], (to[0] - from[0]) / far, (to[1] - from[1]) / far);
        return r == null ? from[2] : r[1];
    }

    /** The small square near the fourth corner. It says how the code is tilted. */
    private double[] mark(double[] a, double[] b, double[] c, int n) {
        double ux = (b[0] - a[0]) / (n - 7), uy = (b[1] - a[1]) / (n - 7), vx = (c[0] - a[0]) / (n - 7), vy = (c[1] - a[1]) / (n - 7);
        double reach = Math.max(4, n * 0.14), x = 0, y = 0, near = 1e9;
        int best = 22, times = 0;
        for (double i = -reach; i <= reach; i += 0.25) {
            for (double j = -reach; j <= reach; j += 0.25) {
                double px = a[0] + (n - 10 + i) * ux + (n - 10 + j) * vx, py = a[1] + (n - 10 + i) * uy + (n - 10 + j) * vy;
                int fits = 0;
                for (int s = -2; s <= 2; s++) {
                    for (int t = -2; t <= 2; t++) {
                        if (at(px + s * ux + t * vx, py + s * uy + t * vy) == (Math.max(Math.abs(s), Math.abs(t)) != 1)) fits++;
                    }
                }
                double far = Math.hypot(i, j);
                if (fits < best || fits == best && times > 0 && far > near + 1.5) continue;
                if (fits > best || times == 0 || far < near - 1.5) {
                    best = fits;
                    times = 0;
                    x = y = 0;
                    near = far;
                }
                x += px;
                y += py;
                times++;
            }
        }
        return times == 0 ? null : new double[] {x / times, y / times, n - 6.5};
    }

    /** Looks at the middle of every module, as seen from the side if need be. */
    private boolean[][] sample(double[] a, double[] b, double[] c, double[] d, int n) {
        double e = n - 3.5;
        double[][] from = {{3.5, 3.5}, {e, 3.5}, {3.5, e}, {d[2], d[2]}}, to = {a, b, c, d}, m = new double[8][9];
        for (int i = 0; i < 4; i++) {
            double x = from[i][0], y = from[i][1], X = to[i][0], Y = to[i][1];
            m[2 * i] = new double[] {x, y, 1, 0, 0, 0, -x * X, -y * X, X};
            m[2 * i + 1] = new double[] {0, 0, 0, x, y, 1, -x * Y, -y * Y, Y};
        }
        for (int i = 0; i < 8; i++) {
            int top = i;
            for (int r = i; r < 8; r++) if (Math.abs(m[r][i]) > Math.abs(m[top][i])) top = r;
            double[] row = m[top];
            m[top] = m[i];
            m[i] = row;
            if (Math.abs(row[i]) < 1e-9) return null;
            for (int r = 0; r < 8; r++) {
                if (r == i) continue;
                double f = m[r][i] / row[i];
                for (int s = i; s < 9; s++) m[r][s] -= f * row[s];
            }
        }
        double[] t = new double[8];
        for (int i = 0; i < 8; i++) t[i] = m[i][8] / m[i][i];
        boolean[][] out = new boolean[n][n];
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                double u = x + 0.5, v = y + 0.5, z = t[6] * u + t[7] * v + 1;
                out[y][x] = at((t[0] * u + t[1] * v + t[2]) / z, (t[3] * u + t[4] * v + t[5]) / z);
            }
        }
        return out;
    }

    // ---- what it says -------------------------------------------------------------------------

    private static String words(boolean[][] g, int v) {
        if (g == null) return null;
        int n = g.length, mask = mask(g, n);
        if (mask < 0) return null;
        int raw = (16 * v + 128) * v + 64, marks = v / 7 + 2;
        if (v > 1) raw -= (25 * marks - 10) * marks - 55;
        if (v > 6) raw -= 36;
        raw /= 8;
        boolean[][] fixed = fixed(n, v, marks);
        int[] all = new int[raw];
        int bit = 0;
        for (int right = n - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int i = 0; i < n; i++) {
                int y = (right + 1 & 2) == 0 ? n - 1 - i : i;
                for (int x = right; x > right - 2; x--) {
                    if (fixed[y][x] || bit >= raw * 8) continue;
                    if (g[y][x] != flips(mask, x, y)) all[bit / 8] |= 128 >> bit % 8;
                    bit++;
                }
            }
        }
        int blocks = BLOCKS[v], ecc = ECC[v], length = raw / blocks, shorter = blocks - raw % blocks, at = 0;
        int[][] b = new int[blocks][];
        for (int i = 0; i < blocks; i++) b[i] = new int[length + (i < shorter ? 0 : 1)];
        for (int i = 0; i <= length - ecc; i++) {
            for (int[] one : b) if (i < one.length - ecc) one[i] = all[at++];
        }
        for (int i = 0; i < ecc; i++) {
            for (int[] one : b) one[one.length - ecc + i] = all[at++];
        }
        int[] data = new int[raw - blocks * ecc];
        at = 0;
        for (int[] one : b) {
            if (!repair(one, ecc)) return null;
            System.arraycopy(one, 0, data, at, one.length - ecc);
            at += one.length - ecc;
        }
        return text(data, v);
    }

    /** Which pattern was laid over it, from the better of the two places that say so. Level M is 00. */
    private static int mask(boolean[][] g, int n) {
        int one = 0, two = 0;
        for (int i = 0; i < 15; i++) {
            boolean p = i < 6 ? g[i][8] : i == 6 ? g[7][8] : i == 7 ? g[8][8] : i == 8 ? g[8][7] : g[8][14 - i];
            boolean q = i < 8 ? g[8][n - 1 - i] : g[n - 15 + i][8];
            if (p) one |= 1 << i;
            if (q) two |= 1 << i;
        }
        int best = -1, off = 4;
        for (int m = 0; m < 8; m++) {
            int rest = m;
            for (int i = 0; i < 10; i++) rest = rest << 1 ^ (rest >> 9) * 0x537;
            int is = (m << 10 | rest) ^ 0x5412, d = Math.min(Integer.bitCount(is ^ one), Integer.bitCount(is ^ two));
            if (d < off) {
                off = d;
                best = m;
            }
        }
        return best;
    }

    private static boolean flips(int mask, int x, int y) {
        switch (mask) {
            case 0: return (x + y) % 2 == 0;
            case 1: return y % 2 == 0;
            case 2: return x % 3 == 0;
            case 3: return (x + y) % 3 == 0;
            case 4: return (x / 3 + y / 2) % 2 == 0;
            case 5: return x * y % 2 + x * y % 3 == 0;
            case 6: return (x * y % 2 + x * y % 3) % 2 == 0;
            default: return ((x + y) % 2 + x * y % 3) % 2 == 0;
        }
    }

    /** What is there in every code and carries no words. */
    private static boolean[][] fixed(int n, int v, int marks) {
        boolean[][] f = new boolean[n][n];
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                f[y][x] = x == 6 || y == 6 || x < 9 && y < 9 || x >= n - 8 && y < 9 || x < 9 && y >= n - 8
                        || v > 6 && (x >= n - 11 && y < 6 || x < 6 && y >= n - 11);
            }
        }
        if (v == 1) return f;
        int step = (v * 4 + marks * 2 + 1) / (marks * 2 - 2) * 2;
        int[] at = new int[marks];
        for (int i = marks - 1; i > 0; i--) at[i] = n - 7 - (marks - 1 - i) * step;
        at[0] = 6;
        for (int i = 0; i < marks; i++) {
            for (int j = 0; j < marks; j++) {
                if (i == 0 && j == 0 || i == 0 && j == marks - 1 || i == marks - 1 && j == 0) continue;
                for (int y = -2; y <= 2; y++) Arrays.fill(f[at[i] + y], at[j] - 2, at[j] + 3, true);
            }
        }
        return f;
    }

    private static int times(int a, int b) {
        return a == 0 || b == 0 ? 0 : EXP[LOG[a] + LOG[b]];
    }

    private static int over(int a, int b) {
        return a == 0 ? 0 : EXP[LOG[a] + 255 - LOG[b]];
    }

    /** The value of a polynomial, lowest power first. */
    private static int value(int[] p, int x) {
        int y = 0;
        for (int i = p.length - 1; i >= 0; i--) y = times(y, x) ^ p[i];
        return y;
    }

    /** What is left when everything is right: nothing but zeros. */
    private static int[] rest(int[] d, int ecc) {
        int[] s = new int[ecc];
        for (int i = 0; i < ecc; i++) for (int one : d) s[i] = times(s[i], EXP[i]) ^ one;
        return s;
    }

    /** Reed-Solomon: puts wrong bytes right in place, or says that there are too many. */
    private static boolean repair(int[] d, int ecc) {
        int[] s = rest(d, ecc), where = new int[ecc + 1], before = new int[ecc + 1];
        if (Arrays.stream(s).allMatch(x -> x == 0)) return true;
        where[0] = before[0] = 1;
        int count = 0, gap = 1, last = 1;
        for (int i = 0; i < ecc; i++) {
            int off = s[i];
            for (int j = 1; j <= count; j++) off ^= times(where[j], s[i - j]);
            if (off == 0) {
                gap++;
                continue;
            }
            int[] was = where.clone();
            int by = over(off, last);
            for (int j = 0; j + gap <= ecc; j++) where[j + gap] ^= times(by, before[j]);
            if (2 * count <= i) {
                count = i + 1 - count;
                before = was;
                last = off;
                gap = 1;
            } else {
                gap++;
            }
        }
        if (count > ecc / 2) return false;
        int[] size = new int[ecc], slope = new int[ecc];
        for (int i = 0; i < ecc; i++) for (int j = 0; j <= i; j++) size[i] ^= times(s[i - j], where[j]);
        for (int i = 1; i <= ecc; i += 2) slope[i - 1] = where[i];
        for (int i = 0; i < d.length; i++) {
            int power = d.length - 1 - i, back = EXP[255 - power];
            if (value(where, back) != 0) continue;
            int down = value(slope, back);
            if (down == 0) return false;
            d[i] ^= times(EXP[power], over(value(size, back), down));
        }
        return Arrays.stream(rest(d, ecc)).allMatch(x -> x == 0);
    }

    private static String text(int[] data, int v) {
        int[] at = {0};
        int end = data.length * 8;
        StringBuilder out = new StringBuilder();
        while (end - at[0] >= 4) {
            int kind = bits(data, at, 4);
            if (kind == 0) break;
            int head = kind == 1 ? v < 10 ? 10 : 12 : kind == 2 ? v < 10 ? 9 : 11 : kind == 4 ? v < 10 ? 8 : 16 : 0;
            if (head == 0 || end - at[0] < head) return null;
            int count = bits(data, at, head);
            if (kind == 4) {
                if (end - at[0] < count * 8) return null;
                byte[] b = new byte[count];
                for (int i = 0; i < count; i++) b[i] = (byte) bits(data, at, 8);
                out.append(new String(b, java.nio.charset.StandardCharsets.UTF_8));
                continue;
            }
            int most = kind == 1 ? 3 : 2;
            while (count > 0) {
                int now = Math.min(most, count), need = kind == 1 ? now * 3 + 1 : now == 2 ? 11 : 6;
                if (end - at[0] < need) return null;
                int x = bits(data, at, need);
                if (kind == 1) {
                    out.append(String.format(java.util.Locale.ROOT, "%0" + now + "d", x));
                } else {
                    if (x >= (now == 2 ? 45 * 45 : 45)) return null;
                    if (now == 2) out.append(SIGNS.charAt(x / 45));
                    out.append(SIGNS.charAt(x % 45));
                }
                count -= now;
            }
        }
        return out.toString();
    }

    private static int bits(int[] data, int[] at, int count) {
        int x = 0;
        for (int i = 0; i < count; i++, at[0]++) x = x << 1 | data[at[0] / 8] >> 7 - at[0] % 8 & 1;
        return x;
    }
}
