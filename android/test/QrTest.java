// android/test/QrTest.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.Random;
import javax.imageio.ImageIO;

/**
 * The code reader against pictures of real codes, turned, tilted, blurred, dim and noisy. On a Mac:
 *
 * <pre>
 * swift android/test/qr.swift build/qr
 * javac -d build/qr android/src/app/anyphone/Qr.java android/test/QrTest.java
 * java -cp build/qr app.anyphone.QrTest build/qr
 * </pre>
 */
public final class QrTest {
    /** As a camera sees it: {@code size} wide in a 720 x 1280 picture. */
    private static int[] see(BufferedImage code, double size, double turn, double tilt, double dim, double noise, boolean blur, Random r) {
        int w = 720, h = 1280, n = code.getWidth();
        int[] out = new int[w * h];
        double c = Math.cos(turn), s = Math.sin(turn);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double sum = 0;
                int k = blur ? 2 : 0;
                for (int i = -k; i <= k; i += 2) {
                    for (int j = -k; j <= k; j += 2) {
                        double u = x + i - w / 2.0, v = y + j - h / 2.0, z = 1 + tilt * u / w;
                        double a = (c * u + s * v) / z / size * n + n / 2.0, b = (-s * u + c * v) / z / size * n + n / 2.0;
                        boolean in = a >= 0 && b >= 0 && a < n && b < n;
                        sum += in ? code.getRGB((int) a, (int) b) & 255 : 90;
                    }
                }
                double l = sum / (blur ? 9 : 1);
                // Darker to one side, as with a lamp.
                l = 20 + l * dim * (0.6 + 0.4 * x / w) + r.nextGaussian() * noise;
                int g = (int) Math.max(0, Math.min(255, l));
                out[y * w + x] = 0xFF000000 | g << 16 | g << 8 | g;
            }
        }
        return out;
    }

    public static void main(String[] a) throws Exception {
        Random r = new Random(7);
        File[] files = new File(a[0]).listFiles((d, f) -> f.endsWith(".png"));
        if (files == null || files.length == 0) throw new AssertionError("no codes to read; run qr.swift first");
        java.util.Arrays.sort(files);
        int right = 0, all = 0;
        long slowest = 0;
        for (File f : files) {
            String want = new String(java.nio.file.Files.readAllBytes(new File(f.getPath().replace(".png", ".txt")).toPath()), "UTF-8");
            BufferedImage p = ImageIO.read(f), code = new BufferedImage(p.getWidth(), p.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = code.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, p.getWidth(), p.getHeight());
            g.drawImage(p, 0, 0, null);
            for (double size : new double[] {420, 600}) {
                for (double turn : new double[] {0, 0.2, -0.5, 1.57, 3}) {
                    for (double tilt : new double[] {0, 0.25}) {
                        for (int hard = 0; hard < 2; hard++) {
                            int[] seen = see(code, size, turn, tilt, hard == 0 ? 0.9 : 0.4, hard == 0 ? 2 : 8, hard == 1, r);
                            long t = System.nanoTime();
                            String got = Qr.read(seen, 720, 1280);
                            slowest = Math.max(slowest, System.nanoTime() - t);
                            all++;
                            if (want.equals(got)) right++;
                            else if (got != null) throw new AssertionError("read wrongly: " + got);
                            else System.out.println("missed " + f.getName() + " size " + size + " turn " + turn + " tilt " + tilt + " hard " + hard);
                        }
                    }
                }
            }
        }
        int[] nothing = new int[720 * 1280];
        for (int i = 0; i < nothing.length; i++) nothing[i] = r.nextInt();
        if (Qr.read(nothing, 720, 1280) != null || Qr.read(new int[1], 1, 1) != null) throw new AssertionError("saw what is not there");
        System.out.println(right + " of " + all + " read, slowest " + slowest / 1_000_000 + " ms");
        // A camera looks many times a second, so a miss now and then is fine.
        if (right < all * 0.9) System.exit(1);
    }
}
