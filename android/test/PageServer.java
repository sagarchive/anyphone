// android/test/PageServer.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import app.anyphone.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Opens the pairing page for scripts/page.py, prints its address, and closes pairing on a line of input. */
public class PageServer {
    public static void main(String[] a) throws Exception {
        Path t = Files.createTempDirectory("anyphone");
        Files.write(t.resolve("app.apk"), new byte[1000]);
        BlockingQueue<Wire.PairingOffer> offers = new LinkedBlockingQueue<>();
        Engine e = new Engine(Arrays.asList(a[0], "serve", "--home", t + "/mac", "--downloads", t + "/in",
                "--name", a[1], "--listen", "47931", "--apk", t + "/app.apk"), new Engine.Listener() {
            @Override public void onRecord(int device, Wire.Record r) {
                if (r instanceof Wire.PairingOffer) offers.add((Wire.PairingOffer) r);
            }
            @Override public void onLive(int d, int s, int k, byte[] data) {}
            @Override public void onStopped() {}
        });
        Wire.StartPairing s = new Wire.StartPairing();
        s.addrs.add("127.0.0.1");
        e.send(0, s);
        System.out.println(offers.poll(10, TimeUnit.SECONDS).page);
        System.in.read();
        e.send(0, new Wire.StopPairing());
        System.in.read();
        System.exit(0);
    }
}
