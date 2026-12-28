// android/src/app/anyphone/Pipe.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Messages over a pair of streams, to the engine and to the helper alike. Free of Android classes.
 * Frame: length (4 bytes, little endian), kind, device, body.
 */
public class Pipe {
    public static final int EVERYONE = 255;
    public static final int DELTA = 0, KEY = 1, SOUND = 2, SETUP = 3;
    private static final int LIVE = 250, MAX_FRAME = 64 * 1024 * 1024, LIVE_HEAD = 11;

    /** Called on the reader's thread. */
    public interface Listener {
        void onRecord(int device, Wire.Record record);

        void onLive(int device, int stream, int kind, byte[] data);

        void onStopped();
    }

    private final OutputStream out;
    private final Listener listener;
    private final Runnable close;

    /** {@code close}: called when either direction fails, and by {@link #stop}. */
    Pipe(String name, InputStream in, OutputStream out, Listener listener, Runnable close) {
        this.out = out;
        this.listener = listener;
        this.close = close;
        new Thread(() -> read(in), name).start();
    }

    public void send(int device, Wire.Record record) {
        WireOut body = new WireOut();
        record.put(body);
        byte[] b = body.done();
        write(head(record.kind(), device, b.length, 6), b, 0, b.length);
    }

    public void sendLive(int device, int stream, int kind, byte[] data, int from, int length) {
        byte[] h = head(LIVE, device, length + 5, LIVE_HEAD);
        little(h, 6, stream);
        h[10] = (byte) kind;
        write(h, data, from, length);
    }

    private static byte[] head(int kind, int device, int body, int size) {
        byte[] h = new byte[size];
        little(h, 0, body + 2);
        h[4] = (byte) kind;
        h[5] = (byte) device;
        return h;
    }

    private static void little(byte[] to, int at, int v) {
        for (int i = 0; i < 4; i++) to[at + i] = (byte) (v >>> 8 * i);
    }

    private synchronized void write(byte[] head, byte[] body, int from, int length) {
        try {
            out.write(head);
            out.write(body, from, length);
            out.flush();
        } catch (IOException e) {
            // The other side ended; the reader notices too and reports it once.
            close.run();
        }
    }

    private void read(InputStream raw) {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(raw, 1 << 17))) {
            while (true) {
                int length = Integer.reverseBytes(in.readInt());
                if (length < 2 || length > MAX_FRAME) throw new IOException("bad frame");
                int kind = in.readUnsignedByte();
                int device = in.readUnsignedByte();
                if (kind == LIVE) {
                    int stream = Integer.reverseBytes(in.readInt());
                    int unit = in.readUnsignedByte();
                    byte[] data = new byte[length - 7];
                    in.readFully(data);
                    listener.onLive(device, stream, unit, data);
                    continue;
                }
                byte[] body = new byte[length - 2];
                in.readFully(body);
                Wire.Record r = Wire.decode(kind, body);
                if (r != null) listener.onRecord(device, r);
            }
        } catch (EOFException ended) {
            // Normal end.
        } catch (IOException | WireIn.Malformed e) {
            System.err.println("pipe: " + e);
        }
        close.run();
        listener.onStopped();
    }

    public void stop() {
        close.run();
    }
}
