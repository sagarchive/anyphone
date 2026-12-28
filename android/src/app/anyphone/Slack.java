// android/src/app/anyphone/Slack.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import java.util.ArrayDeque;

/**
 * Sound that arrives unevenly, played evenly, with no more delay than the Wi-Fi asks for. A Mac's
 * radio leaves the Wi-Fi for up to 70 ms twice a second to look for other Macs. A fixed buffer is
 * either too short for that or too long for everyone else. So nothing is held back beforehand: the
 * first gap makes the delay it needs by itself, and what was never used for a while is taken out.
 */
final class Slack {
    /** Pieces kept at most: 300 ms of 10 ms each. */
    private static final int MOST = 30;
    /** Eight visits of the radio elsewhere, about 4 s; doubled each time that proves too hasty. */
    private static final int LOOK = 400, LOOK_MOST = 6400;
    private final ArrayDeque<byte[]> waiting = new ArrayDeque<>();
    private int least = Integer.MAX_VALUE, seen, look = LOOK, extra;

    synchronized void add(byte[] piece) {
        if (waiting.size() >= MOST) waiting.poll();
        waiting.add(piece);
        notify();
    }

    synchronized void clear() {
        waiting.clear();
        least = Integer.MAX_VALUE;
        seen = extra = 0;
        look = LOOK;
    }

    synchronized int size() {
        return waiting.size();
    }

    /** The next piece, or null if none came within {@code patience} ms. */
    synchronized byte[] next(long patience) {
        least = Math.min(least, waiting.size());
        if (++seen >= look) {
            extra = least;
            least = Integer.MAX_VALUE;
            seen = 0;
        }
        if (waiting.isEmpty() && patience > 0) {
            try {
                wait(patience);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] b = waiting.poll();
        if (b == null) {
            // Also after taking too much out: be slower to do so again.
            if (seen < look) look = Math.min(LOOK_MOST, look * 2);
            extra = 0;
            return null;
        }
        if (extra > 0 && !waiting.isEmpty() && waiting.peek().length == b.length) {
            extra--;
            b = blend(b, waiting.poll());
        }
        return b;
    }

    /** Two pieces in the time of one, the first fading into the second: 16 bits, little end first. */
    static byte[] blend(byte[] a, byte[] b) {
        byte[] out = new byte[a.length];
        int n = a.length / 2;
        for (int i = 0; i < n; i++) {
            int x = a[2 * i] & 0xff | a[2 * i + 1] << 8, y = b[2 * i] & 0xff | b[2 * i + 1] << 8;
            int v = (x * (n - i) + y * i) / n;
            out[2 * i] = (byte) v;
            out[2 * i + 1] = (byte) (v >> 8);
        }
        return out;
    }
}
