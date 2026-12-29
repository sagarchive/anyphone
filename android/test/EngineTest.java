// android/test/EngineTest.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import app.anyphone.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Runs the phone app's own engine code against the real engine: java EngineTest.java ENGINE. */
public class EngineTest {
    static final class Device implements Engine.Listener {
        final BlockingQueue<Object> in = new LinkedBlockingQueue<>();
        final Engine engine;

        Device(String... command) throws Exception {
            engine = new Engine(Arrays.asList(command), this);
        }

        @Override public void onRecord(int device, Wire.Record r) { in.add(r); }
        @Override public void onLive(int d, int s, int k, byte[] data) { in.add(new int[] {s, k, data.length}); }
        @Override public void onStopped() { in.add("stopped"); }

        <T> T await(Class<T> type) throws Exception {
            long end = System.nanoTime() + 10_000_000_000L;
            while (true) {
                Object o = in.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (o == null) throw new AssertionError("no " + type.getSimpleName());
                if (o instanceof Wire.Problem) throw new AssertionError(((Wire.Problem) o).text);
                if (type.isInstance(o)) return type.cast(o);
            }
        }
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        System.out.println("ok " + what);
    }

    static byte[] unhex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    public static void main(String[] a) {
        try {
            test(a);
        } catch (Throwable e) {
            e.printStackTrace();
            System.exit(1);
        }
        System.exit(0);
    }

    static void test(String[] a) throws Exception {
        List<String> lines = Files.readAllLines(Paths.get("contract/vectors.txt"));
        for (String line : lines) {
            int space = line.indexOf(' ');
            byte[] body = unhex(line.substring(space + 1));
            WireOut out = new WireOut();
            Wire.decode(Integer.parseInt(line.substring(0, space)), body).put(out);
            if (!Arrays.equals(out.done(), body)) throw new AssertionError("differs: " + line);
        }
        check(lines.size() > 300, lines.size() + " test vectors decode and encode to the same bytes");

        Path t = Files.createTempDirectory("anyphone");
        Files.write(t.resolve("app.apk"), new byte[100_000]);
        String[] macCommand = {a[0], "serve", "--home", t + "/mac", "--downloads", t + "/in", "--name", "Mac", "--listen", "47901", "--apk", t + "/app.apk"};
        String[] phoneCommand = {a[0], "serve", "--home", t + "/phone", "--downloads", t + "/phone-in", "--name", "Galaxy"};
        Wire.StartPairing start = new Wire.StartPairing();
        start.addrs.add("127.0.0.1");
        // Another program holds the port of the pairing page during the whole test, and first the usual port too.
        java.net.ServerSocket next = new java.net.ServerSocket(47902);
        try (java.net.ServerSocket usual = new java.net.ServerSocket(47901)) {
            String[] there = macCommand.clone(), here = phoneCommand.clone();
            there[3] = t + "/mac2";
            here[3] = t + "/phone2";
            Device moved = new Device(there), caller = new Device(here);
            check(moved.await(Wire.Ready.class).port != 47901, "the engine starts although both of its ports are taken");
            moved.engine.send(0, start);
            String offer = moved.await(Wire.PairingOffer.class).page;
            Wire.Join find = new Wire.Join();
            find.code = offer.substring(offer.indexOf('#') + 1);
            caller.engine.send(0, find);
            check(moved.await(Wire.PairingRequest.class).name.equals("Galaxy"), "its code leads to the port it moved to");
            moved.engine.stop();
            caller.engine.stop();
        }

        Device mac = new Device(macCommand), phone = new Device(phoneCommand);
        check(mac.await(Wire.Ready.class).port == 47901, "both engines start");
        phone.await(Wire.Ready.class);

        mac.engine.send(0, start);
        String page = mac.await(Wire.PairingOffer.class).page;
        String root = page.substring(0, page.indexOf('#'));
        String html = new String(new java.net.URL(root).openStream().readAllBytes(), "UTF-8");
        check(html.contains("Connect this phone to Mac") && !html.contains(page.substring(page.indexOf('#') + 1)), "the pairing page never contains the code");
        check(new java.net.URL(root + "anyphone.apk").openStream().readAllBytes().length == 100_000, "the page serves the app");

        Wire.Join join = new Wire.Join();
        join.code = page.substring(page.indexOf('#') + 1);
        phone.engine.send(0, join);
        Wire.PairingRequest asked = mac.await(Wire.PairingRequest.class);
        check(asked.name.equals("Galaxy") && asked.check.equals(phone.await(Wire.PairingCheck.class).check), "both screens show the same six digits: " + asked.check);
        java.net.HttpURLConnection closed = (java.net.HttpURLConnection) new java.net.URL(root).openConnection();
        check(closed.getResponseCode() == 410, "the page closes once the code is used");
        Thread.sleep(1500);
        check(phone.in.stream().noneMatch(o -> o instanceof Wire.Device), "the digits stay until the Mac allows the phone");
        mac.engine.send(0, new Wire.ConfirmPairing());
        while (!(phone.in.poll(5, TimeUnit.SECONDS) instanceof Wire.Problem)) {}
        check(phone.in.isEmpty() && mac.in.isEmpty(), "a no on the Mac ends it on both sides");

        mac.engine.send(0, start);
        page = mac.await(Wire.PairingOffer.class).page;
        join.code = page.substring(page.indexOf('#') + 1);
        phone.engine.send(0, join);
        mac.await(Wire.PairingRequest.class);
        phone.await(Wire.PairingCheck.class);
        Wire.ConfirmPairing yes = new Wire.ConfirmPairing();
        yes.accept = true;
        mac.engine.send(0, yes);
        while (mac.await(Wire.Device.class).link != Wire.LinkState.Connected) {}
        while (phone.await(Wire.Device.class).link != Wire.LinkState.Connected) {}
        Thread.sleep(500);
        check(mac.in.isEmpty() && phone.in.isEmpty(), "paired, and connected exactly once");

        Wire.Notification n = new Wire.Notification();
        n.appName = "Messages";
        n.text = "કેમ છો?";
        n.code = "482913";
        phone.engine.send(Engine.EVERYONE, n);
        Wire.Notification got = mac.await(Wire.Notification.class);
        check(got.text.equals(n.text) && got.code.equals("482913") && got.progress == null, "a notification reaches the Mac");

        Wire.ClipChanged clip = new Wire.ClipChanged();
        clip.data = "copied".getBytes();
        long t0 = System.nanoTime();
        mac.engine.send(0, clip);
        Wire.ClipArrived arrived = phone.await(Wire.ClipArrived.class);
        check(Arrays.equals(arrived.data, clip.data), "the clipboard arrives in " + (System.nanoTime() - t0) / 1000 + " µs");
        Wire.ClipChanged echo = new Wire.ClipChanged();
        echo.data = arrived.data;
        phone.engine.send(0, echo);
        Wire.ClipChanged secret = new Wire.ClipChanged();
        secret.data = "hunter2".getBytes();
        secret.concealed = true;
        mac.engine.send(0, secret);
        Thread.sleep(300);
        check(mac.in.stream().noneMatch(o -> o instanceof Wire.ClipArrived) && phone.in.stream().noneMatch(o -> o instanceof Wire.ClipArrived), "no echo, and passwords stay put");

        Path video = t.resolve("clip.mp4");
        byte[] data = new byte[50_000_000];
        new Random(1).nextBytes(data);
        Files.write(video, data);
        Wire.SendFile f = new Wire.SendFile();
        f.path = video.toString();
        f.deleteAfter = true;
        phone.engine.send(Engine.EVERYONE, f);
        Wire.FileDone done = mac.await(Wire.FileDone.class);
        check(done.incoming && Arrays.equals(Files.readAllBytes(Paths.get(done.path)), data), "a 50 MB file arrives intact");
        phone.await(Wire.FileDone.class);
        check(!Files.exists(video), "the temporary copy is removed afterwards");

        byte[] picture = new byte[70_000];
        phone.engine.sendLive(Engine.EVERYONE, 1, Engine.KEY, picture, 0, picture.length);
        int[] unit = mac.await(int[].class);
        check(unit[0] == 1 && unit[1] == Engine.KEY && unit[2] == 70_000, "a live picture arrives whole");

        mac.engine.stop();
        while (phone.await(Wire.Device.class).link == Wire.LinkState.Connected) {}
        phone.engine.send(0, new Wire.Link());
        long down = System.nanoTime();
        mac = new Device(macCommand);
        while (phone.await(Wire.Device.class).link != Wire.LinkState.Connected) {}
        mac.await(Wire.Link.class);
        check(true, "after the Mac app restarts, it reconnects and the waiting message arrives (" + (System.nanoTime() - down) / 1_000_000 + " ms)");
        Wire.Forget forget = new Wire.Forget();
        mac.engine.send(0, forget);
        while (phone.await(Wire.Device.class).link == Wire.LinkState.Connected) {}
        Thread.sleep(800);
        check(phone.in.stream().noneMatch(o -> o instanceof Wire.Device && ((Wire.Device) o).link == Wire.LinkState.Connected), "a removed phone cannot come back");
        mac.engine.stop();
        phone.engine.stop();
        phone.await(String.class);
        check(true, "both engines stop with their app");
    }
}
