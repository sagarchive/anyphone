// bench/Cost.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
// The JVM side of `netlab cost`: 16 KiB records, AES-256-GCM, loopback TCP, both ends in one
// process. Only the bare loop, without scheduling or acknowledgements, so it flatters the JVM.
import java.io.*;
import java.lang.management.ManagementFactory;
import java.net.*;
import java.nio.ByteBuffer;
import javax.crypto.Cipher;
import javax.crypto.spec.*;

public class Cost {
    static final int BODY = 16 * 1024, TAG = 16;
    static volatile long received = 0;

    static byte[] nonce(long n) {
        return ByteBuffer.allocate(12).putInt(0).putLong(n).array();
    }

    public static void main(String[] a) throws Exception {
        SecretKeySpec key = new SecretKeySpec(new byte[32], "AES");
        ServerSocket l = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Socket out = new Socket(l.getInetAddress(), l.getLocalPort());
        Socket in = l.accept();
        out.setTcpNoDelay(true);
        Thread w = new Thread(() -> {
            try {
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                byte[] plain = new byte[BODY], wire = new byte[2 + BODY + TAG];
                OutputStream o = out.getOutputStream();
                for (long n = 0; ; n++) {
                    c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce(n)));
                    int len = c.doFinal(plain, 0, BODY, wire, 2);
                    wire[0] = (byte) len;
                    wire[1] = (byte) (len >> 8);
                    o.write(wire, 0, 2 + len);
                }
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        Thread r = new Thread(() -> {
            try {
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                byte[] wire = new byte[BODY + TAG], plain = new byte[BODY + TAG];
                DataInputStream i = new DataInputStream(new BufferedInputStream(in.getInputStream(), 128 * 1024));
                for (long n = 0; ; n++) {
                    int len = i.readUnsignedByte() | i.readUnsignedByte() << 8;
                    i.readFully(wire, 0, len);
                    c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce(n)));
                    received += c.doFinal(wire, 0, len, plain, 0);
                }
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        w.setDaemon(true); r.setDaemon(true); w.start(); r.start();
        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        Thread.sleep(6000);
        long cpu = os.getProcessCpuTime(), t = System.nanoTime(), b = received;
        Thread.sleep(5000);
        double gb = (received - b) / 1e9, used = (os.getProcessCpuTime() - cpu) / 1e9;
        double secs = (System.nanoTime() - t) / 1e9;
        long rss = 0;
        try (var s = new BufferedReader(new FileReader("/proc/self/status"))) {
            rss = s.lines().filter(x -> x.startsWith("VmRSS")).mapToLong(x -> Long.parseLong(x.replaceAll("\\D+", ""))).sum();
        }
        System.out.printf("  JVM, bare loop:   %.0f MB/s, %.2f s of processor time per GB, %d KB resident%n", gb * 1e3 / secs, used / gb, rss);
    }
}
