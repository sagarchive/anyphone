// android/src/app/anyphone/WireIn.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

/** Reads the compact encoding defined in crates/core/src/codec.rs. */
public final class WireIn {
    /** The bytes do not match the contract. */
    public static final class Malformed extends RuntimeException {
        Malformed(String why) {
            super(why);
        }
    }

    private final byte[] in;
    private int at;

    public WireIn(byte[] in) {
        this.in = in;
    }

    private int next() {
        if (at >= in.length) throw new Malformed("too short");
        return in[at++] & 0xff;
    }

    public long u64() {
        long v = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            int b = next();
            if (shift == 63 && b > 1) break;
            v |= (long) (b & 0x7f) << shift;
            if (b < 0x80) return v;
        }
        throw new Malformed("number too long");
    }

    public int small(int max) {
        long v = u64();
        if (v < 0 || v > max) throw new Malformed("number out of range");
        return (int) v;
    }

    /** Returned in an int; use {@code Integer.toUnsignedLong} where the top bit matters. */
    public int u32() {
        long v = u64();
        if (v >>> 32 != 0) throw new Malformed("number out of range");
        return (int) v;
    }

    public int i32() {
        int v = u32();
        return (v >>> 1) ^ -(v & 1);
    }

    public boolean bool() {
        int b = next();
        if (b > 1) throw new Malformed("not a yes or no");
        return b == 1;
    }

    /** An optional field; one that an older sender left out counts as absent. */
    public boolean present() {
        return at < in.length && bool();
    }

    /** Length of a list. Every element takes a byte, so a false length cannot reserve memory. */
    public int count() {
        long n = u64();
        if (n < 0 || n > in.length - at) throw new Malformed("list too long");
        return (int) n;
    }

    public byte[] bytes() {
        int n = count();
        byte[] v = new byte[n];
        System.arraycopy(in, at, v, 0, n);
        at += n;
        return v;
    }

    public String text() {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes())).toString();
        } catch (CharacterCodingException e) {
            throw new Malformed("not text");
        }
    }

    public <E extends Enum<E>> E choice(E[] all) {
        return all[small(all.length - 1)];
    }
}
