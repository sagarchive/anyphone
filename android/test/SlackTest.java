// android/test/SlackTest.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Ten minutes of a call in simulated time over a Wi-Fi that goes away twice a second, then over a quiet one:
 *
 * <pre>
 * javac -d build/slack android/src/app/anyphone/Slack.java android/test/SlackTest.java
 * java -cp build/slack app.anyphone.SlackTest
 * </pre>
 */
public final class SlackTest {
    public static void main(String[] a) {
        Random r = new Random(1);
        Slack s = new Slack();
        // Until minute 5 with gaps of up to 70 ms every 524 ms, afterwards without.
        List<Double> arrives = new ArrayList<>();
        double last = 0;
        for (int i = 0; i < 60000; i++) {
            double t = i * 10 + 3 + r.nextDouble() * 5, gap = 45 + r.nextDouble() * 25;
            if (t < 300000 && t % 524 < gap) t += gap - t % 524;
            arrives.add(last = Math.max(last, t));
        }
        int in = 0;
        int[] silent = new int[10], depth = new int[10], count = new int[10];
        for (int k = 0; k < 60000; k++) {
            double now = k * 10 + 20;
            while (in < arrives.size() && arrives.get(in) <= now) s.add(piece(in++));
            int minute = k / 6000;
            depth[minute] += s.size();
            count[minute]++;
            if (s.next(0) == null) silent[minute]++;
        }
        for (int m = 0; m < 10; m++) {
            System.out.printf("minute %d: waits %3d ms, silent %d pieces%n", m + 1, depth[m] * 10 / count[m], silent[m]);
        }
        check(depth[3] / count[3] <= 9, "delay with gaps");
        check(silent[3] <= 12, "holes with gaps");
        check(depth[9] / count[9] <= 2, "delay is given back");
        check(silent[9] <= 1, "no holes on a quiet network");
        byte[] x = Slack.blend(piece(-1000), piece(-1000));
        check(x[0] == piece(-1000)[0] && x[1] == piece(-1000)[1], "blending the same changes nothing");
        System.out.println("ok");
    }

    private static byte[] piece(int v) {
        byte[] b = new byte[960];
        for (int i = 0; i < 960; i += 2) {
            b[i] = (byte) v;
            b[i + 1] = (byte) (v >> 8);
        }
        return b;
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
