// android/src/app/anyphone/WireOut.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** Writes the compact encoding defined in crates/core/src/codec.rs. */
public final class WireOut {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream(64);

    public void u64(long v) {
        while ((v & ~0x7fL) != 0) {
            out.write((int) (v & 0x7f) | 0x80);
            v >>>= 7;
        }
        out.write((int) v);
    }

    public void i32(int v) {
        u64(((v << 1) ^ (v >> 31)) & 0xffffffffL);
    }

    public void bool(boolean v) {
        out.write(v ? 1 : 0);
    }

    public void text(String v) {
        bytes(v.getBytes(StandardCharsets.UTF_8));
    }

    public void bytes(byte[] v) {
        u64(v.length);
        out.write(v, 0, v.length);
    }

    public byte[] done() {
        return out.toByteArray();
    }
}
