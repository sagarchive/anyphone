// android/test/PaceTest.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import app.anyphone.Pace;
import java.util.*;

/** Plays a screen and an encoder against {@link Pace}, microsecond by microsecond: java PaceTest. */
public class PaceTest {
    static final long MS = 1000;
    static int failures;
    /** The encoder gives nothing out for half a second from here on. */
    static long pauseAt = Long.MAX_VALUE;

    /** What one run showed. Ages: from the moment a picture was on the phone's screen until it came out. */
    static final class Seen {
        long oldest, all, endedAfter = -1;
        int drawn, came;
        final List<Long> ages = new ArrayList<>();
        boolean lastCame;
        long keyAfter = -1;

        long median() {
            List<Long> sorted = new ArrayList<>(ages);
            Collections.sort(sorted);
            return sorted.isEmpty() ? -1 : sorted.get(sorted.size() / 2);
        }
    }

    /**
     * {@code encode}: time for one picture. {@code holds}: pictures it keeps until more come in.
     * {@code changes}: times at which the screen changes. {@code paced}: false puts every change in,
     * and ten repeats after each, the way Android's own setting does.
     */
    static Seen play(int fps, long encode, int holds, int skipEvery, long[] changes, long keyAt, boolean paced) {
        Pace p = new Pace(fps);
        Seen s = new Seen();
        ArrayDeque<long[]> encoder = new ArrayDeque<>();
        long busyUntil = 0, end = changes[changes.length - 1] + 3_000 * MS, newest = 0;
        int next = 0, count = 0, repeats = 10;
        long repeatAt = Long.MAX_VALUE;
        boolean key = false;
        for (long now = 0; now < end; now += 100) {
            boolean change = next < changes.length && changes[next] <= now;
            if (change) {
                newest = changes[next++];
                p.changed();
            }
            if (keyAt >= 0 && now == keyAt) {
                p.keyWanted();
                key = true;
            }
            boolean draw;
            if (paced) {
                draw = p.delay(now) == 0;
            } else {
                if (change) repeats = 0;
                draw = change || now >= repeatAt && repeats++ < 10;
                if (draw) repeatAt = now + 1_000_000 / fps;
            }
            if (draw) {
                if (encoder.isEmpty()) busyUntil = now + encode;
                encoder.add(new long[] {now, newest, key ? 1 : 0});
                key = false;
                s.drawn++;
                if (paced) p.drew(now);
            }
            if (encoder.size() > holds && now >= busyUntil && (now < pauseAt || now > pauseAt + 500 * MS)) {
                long[] done = encoder.poll();
                busyUntil = now + encode;
                if (skipEvery > 0 && ++count % skipEvery == 0) continue;
                s.came++;
                if (paced) p.came(done[0], done[2] == 1, now);
                if (done[2] == 1) s.keyAfter = now - keyAt;
                if (s.ages.isEmpty() || done[1] != s.all) s.ages.add(now - done[1]);
                s.all = done[1];
                s.oldest = Math.max(s.oldest, s.ages.get(s.ages.size() - 1));
                if (done[1] == changes[changes.length - 1] && !s.lastCame) {
                    s.lastCame = true;
                    s.endedAfter = now - done[1];
                }
            }
        }
        return s;
    }

    static long[] steady(int perSecond, int count) {
        long[] t = new long[count];
        for (int i = 0; i < count; i++) t[i] = 100 * MS + i * 1_000_000L / perSecond / 100 * 100;
        return t;
    }

    static void check(String what, Seen s, long oldest, int mostDrawn) {
        boolean ok = s.lastCame && s.oldest <= oldest && s.drawn <= mostDrawn;
        if (!ok) failures++;
        System.out.printf("%s %-46s age median %5.1f ms, oldest %6.1f ms; %d in, %d out, last one after %.1f ms%n",
                ok ? "PASS" : "FAIL", what, s.median() / 1e3, s.oldest / 1e3, s.drawn, s.came, s.endedAfter / 1e3);
    }

    public static void main(String[] a) {
        long[] scroll = steady(60, 300), fast = steady(120, 600), taps = steady(2, 10);
        Seen before = play(60, 40 * MS, 0, 0, scroll, -1, false);
        System.out.printf("before: an encoder too slow for the screen falls behind by %.1f s%n", before.oldest / 1e6);
        check("slow encoder, 60 changes a second", play(60, 40 * MS, 0, 0, scroll, -1, true), 140 * MS, 200);
        pauseAt = 2_000 * MS;
        Seen p = play(60, 40 * MS, 0, 0, scroll, -1, true);
        long late = p.ages.subList(p.ages.size() - 40, p.ages.size()).stream().mapToLong(x -> x).max().getAsLong();
        check("slow encoder that pauses for half a second", p, 760 * MS, 200);
        if (late > 140 * MS) failures++;
        System.out.printf("%s   and is not behind afterwards: %.1f ms%n", late <= 140 * MS ? "PASS" : "FAIL", late / 1e3);
        pauseAt = Long.MAX_VALUE;
        check("quick encoder, 60 changes a second", play(60, 6 * MS, 0, 0, scroll, -1, true), 7 * MS, 301);
        check("quick encoder, 120 Hz screen, 60 wanted", play(60, 6 * MS, 0, 0, fast, -1, true), 24 * MS, 460);
        check("holds one back, taps", play(60, 6 * MS, 1, 0, taps, -1, true), 30 * MS, 21);
        check("holds two back, taps", play(60, 6 * MS, 2, 0, taps, -1, true), 220 * MS, 40);
        check("holds nothing back, taps", play(60, 6 * MS, 0, 0, taps, -1, true), 7 * MS, 11);
        check("slow, holds nothing back, taps", play(60, 40 * MS, 0, 0, taps, -1, true), 41 * MS, 12);
        check("leaves out every fifth picture", play(60, 6 * MS, 0, 5, scroll, -1, true), 160 * MS, 330);
        check("leaves out every second, taps", play(60, 6 * MS, 0, 2, taps, -1, true), 170 * MS, 25);
        for (int holds = 0; holds < 3; holds++) {
            Seen k = play(60, 6 * MS, holds, 0, new long[] {100 * MS}, 2_000 * MS, true);
            boolean ok = k.keyAfter >= 0 && k.keyAfter < 220 * MS;
            if (!ok) failures++;
            System.out.printf("%s a complete picture of a still screen, %d held back: after %.1f ms%n", ok ? "PASS" : "FAIL", holds, k.keyAfter / 1e3);
        }
        System.out.println(failures == 0 ? "ALL PASS" : failures + " FAILED");
        if (failures > 0) System.exit(1);
    }
}
