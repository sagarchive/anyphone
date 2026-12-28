// android/src/app/anyphone/Pace.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import java.util.ArrayDeque;

/**
 * Decides when a picture goes into the encoder. An encoder takes whatever it is given and works
 * through it in order, so one that is too slow for a moment falls behind for good. Here only two are
 * ever inside, the rest is skipped, and what goes in next is always the newest.
 *
 * <p>Some encoders give a picture out only when the next one comes in. For those the newest picture
 * goes in again, until it has come out. All times in microseconds.
 */
public final class Pace {
    /** Nothing to do until {@link #changed}, {@link #came} or {@link #keyWanted}. */
    public static final long NEVER = Long.MAX_VALUE;
    private static final int LEAST = 2, LIMIT = 8;
    private static final long STUCK = 150_000;
    private final long gap;
    private final ArrayDeque<Long> inside = new ArrayDeque<>();
    /** How many it may have at a time, and the fewest it was seen to keep. */
    private int most = LEAST, held = LIMIT;
    private boolean fresh, out = true, keyWanted, keyAsked;
    /** When the newest picture first went in; when anything last went in; when anything last moved. */
    private long first, last = -STUCK, moved = -STUCK;

    public Pace(int fps) {
        gap = 1_000_000 / fps;
    }

    /** There is a newer picture. */
    public void changed() {
        fresh = true;
    }

    /** The other side needs a complete picture, also while nothing changes. */
    public void keyWanted() {
        keyWanted = true;
        keyAsked = false;
    }

    /** How long to wait before the newest picture goes in: 0 for now. Ask again after every event. */
    public long delay(long now) {
        long at;
        if (fresh || keyWanted && !keyAsked) {
            // A little early is fine: screens are never exactly on time.
            at = last + gap * 3 / 4;
        } else if (!out) {
            at = Math.max(first, last) + (held == 0 ? STUCK : gap);
        } else {
            return NEVER;
        }
        if (inside.size() >= most) {
            if (now - moved < STUCK) return Math.max(1, moved + STUCK - now);
            // It wants more before it gives anything.
            if (most >= LIMIT) inside.clear();
            else most++;
        }
        return Math.max(0, at - now);
    }

    /** The newest picture went in, marked with this time. */
    public void drew(long at) {
        if (fresh || keyWanted && !keyAsked) {
            first = at;
            out = false;
            keyAsked = keyWanted;
        } else {
            // Asked for although it seemed to keep nothing: find out again.
            if (held == 0) held = LIMIT;
        }
        fresh = false;
        last = moved = at;
        inside.add(at);
    }

    /** The picture marked {@code mark} came out. Encoders may skip some, but keep the order. */
    public void came(long mark, boolean complete, long now) {
        while (!inside.isEmpty() && inside.peek() <= mark) inside.poll();
        moved = now;
        if (mark >= first) out = true;
        if (complete) keyWanted = false;
        else if (keyWanted && out) keyAsked = false;
        held = Math.min(held, inside.size());
        most = Math.max(LEAST, held + 1);
    }

    public int inside() {
        return inside.size();
    }
}
