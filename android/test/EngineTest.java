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

    static boolean isUp(Object o) {
        return o instanceof Wire.Device && ((Wire.Device) o).link == Wire.LinkState.Connected;
    }

    /** Processor time of all engines so far, in nanoseconds. */
    static long used() {
        return ProcessHandle.current().children().mapToLong(p -> p.info().totalCpuDuration().map(java.time.Duration::toNanos).orElse(0L)).sum();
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
        Wire.PairingOffer shown = mac.await(Wire.PairingOffer.class);
        String page = shown.page;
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

        // The second time by hand: eight digits instead of the QR code, first with a mistake in them.
        mac.engine.send(0, start);
        shown = mac.await(Wire.PairingOffer.class);
        check(shown.digits.matches("\\d{8}") && !shown.page.contains(shown.digits), "a code of eight digits is shown");
        join.near.add("127.0.0.1:1");
        join.near.add(new java.net.URL(shown.page).getAuthority());
        join.code = shown.digits.replaceAll(".$", shown.digits.endsWith("7") ? "3" : "7");
        phone.engine.send(0, join);
        String why = null;
        while (why == null) {
            Object o = phone.in.poll(15, TimeUnit.SECONDS);
            if (o == null) throw new AssertionError("no answer to a wrong code");
            if (o instanceof Wire.Problem) why = ((Wire.Problem) o).text;
        }
        check(why.contains("code is not right") && mac.in.isEmpty(), "a wrong digit gets nowhere: " + why);
        join.code = shown.digits.substring(0, 4) + " " + shown.digits.substring(4);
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
        // Disconnected by hand on either side it stays so, also after a restart, until somebody chooses Connect.
        Wire.Part part = new Wire.Part();
        for (Device by : new Device[] {phone, mac}) {
            part.on = true;
            by.engine.send(0, part);
            while (phone.await(Wire.Device.class).link != Wire.LinkState.Parted) {}
            while (mac.await(Wire.Device.class).link != Wire.LinkState.Parted) {}
            for (Device d : new Device[] {phone, mac}) d.engine.send(0, new Wire.NetworkChanged());
            Thread.sleep(1500);
            check(phone.in.stream().noneMatch(EngineTest::isUp) && mac.in.stream().noneMatch(EngineTest::isUp), "disconnected on the " + (by == mac ? "Mac" : "phone") + ", it stays so");
            part.on = false;
            // The other one of the two brings it back.
            (by == mac ? phone : mac).engine.send(0, part);
            while (!isUp(phone.await(Wire.Device.class))) {}
            while (!isUp(mac.await(Wire.Device.class))) {}
            check(true, "and Connect on the other one brings it back");
        }
        part.on = true;
        phone.engine.send(0, part);
        while (mac.await(Wire.Device.class).link != Wire.LinkState.Parted) {}
        phone.engine.stop();
        phone = new Device(phoneCommand);
        check(phone.await(Wire.Device.class).link == Wire.LinkState.Parted, "it is remembered over a restart");
        Thread.sleep(300);
        part.on = false;
        mac.engine.send(0, part);
        while (!isUp(phone.await(Wire.Device.class))) {}
        while (!isUp(mac.await(Wire.Device.class))) {}
        check(true, "and the Mac's Connect still reaches a phone that was started again");
        // A phone that got another address meanwhile could not say so. Only the Mac's engine knows its network's addresses.
        if (System.getProperty("os.name").startsWith("Mac")) {
            part.on = true;
            phone.engine.send(0, part);
            while (mac.await(Wire.Device.class).link != Wire.LinkState.Parted) {}
            mac.engine.stop();
            Path knocks = t.resolve("mac/knocks");
            // An address reserved for documents: nobody is there.
            Files.writeString(knocks, Files.readString(knocks).replaceFirst(" [0-9.]+:", " 192.0.2.1:"));
            mac = new Device(macCommand);
            mac.await(Wire.Ready.class);
            Thread.sleep(300);
            phone.in.clear();
            part.on = false;
            mac.engine.send(0, part);
            while (!isUp(phone.await(Wire.Device.class))) {}
            while (!isUp(mac.await(Wire.Device.class))) {}
            check(true, "and a phone that has got another address");
        }
        // Removed while disconnected: every thread for it has to end instead of turning in circles.
        part.on = true;
        phone.engine.send(0, part);
        while (mac.await(Wire.Device.class).link != Wire.LinkState.Parted) {}
        phone.engine.send(0, new Wire.Forget());
        Thread.sleep(300);
        long before = used(), at = System.nanoTime();
        Thread.sleep(1000);
        check((used() - before) * 5 < System.nanoTime() - at, "a removed Mac costs no processor time");
        // The Mac was never told. Paired again it is the same phone, not a second one.
        mac.engine.send(0, start);
        shown = mac.await(Wire.PairingOffer.class);
        join.near.clear();
        join.code = shown.page.substring(shown.page.indexOf('#') + 1);
        phone.engine.send(0, join);
        mac.await(Wire.PairingRequest.class);
        mac.engine.send(0, yes);
        while (!isUp(phone.await(Wire.Device.class))) {}
        while (!isUp(mac.await(Wire.Device.class))) {}
        check(true, "removed on the phone while disconnected, it can be paired again");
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
