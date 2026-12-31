// android/test/PhoneTest.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import app.anyphone.*;
import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;
import java.util.regex.*;

/**
 * Drives the installed app on an emulated phone, playing the Mac's part with the real engine:
 * java PhoneTest ENGINE SCREENSHOT_FOLDER. The phone reaches this computer as 10.0.2.2.
 */
public class PhoneTest implements Engine.Listener {
    private static final String APP = "app.anyphone";
    private final BlockingQueue<Object> in = new LinkedBlockingQueue<>();
    private final Path shots;
    private Engine mac;
    private int failures;

    PhoneTest(Path shots) {
        this.shots = shots;
    }

    @Override public void onRecord(int d, Wire.Record r) { in.add(r); }
    @Override public void onLive(int d, int s, int k, byte[] data) {
        int peak = 0;
        if (k == Engine.SOUND) for (int i = 0; i + 1 < data.length; i += 2) peak = Math.max(peak, Math.abs(data[i] & 255 | data[i + 1] << 8));
        in.add(new int[] {s, k, data.length, peak, (int) ((System.nanoTime() - START) / 1_000_000)});
        if (k != Engine.SOUND && s < arrived.length) arrived[s] = System.nanoTime();
    }

    private static final long START = System.nanoTime();

    /** When the last picture of each stream came. */
    private final long[] arrived = new long[64];

    /** Waits until {@code app.prop} logged something. */
    private void said(String what, int seconds) throws Exception {
        long end = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < end) {
            if (shell("logcat -d -s Prop").contains(what)) return;
            Thread.sleep(200);
        }
        throw new AssertionError("the app never said: " + what);
    }

    private void stage(String extra) throws Exception {
        shell("wm dismiss-keyguard; logcat -b main -c; am start -W -n app.prop/.Stage" + (extra == null ? "" : " --ez " + extra + " true"));
        Thread.sleep(800);
    }

    /** All that two fingers did. A click among it would be wrong. */
    private List<Wire.Scroll> untilLift() throws Exception {
        List<Wire.Scroll> all = new ArrayList<>();
        do {
            Wire.Record r = await(Wire.Record.class, 5, x -> x instanceof Wire.Scroll || x instanceof Wire.Pointer);
            if (r instanceof Wire.Scroll) all.add((Wire.Scroll) r);
            else if (((Wire.Pointer) r).phase == Wire.PointerPhase.Down) throw new AssertionError("two fingers clicked");
        } while (all.isEmpty() || all.get(all.size() - 1).stage != Wire.TouchStage.Lift);
        return all;
    }

    private void fingers(String places) throws Exception {
        String said = shell("CLASSPATH=$(pm path app.prop | cut -d: -f2) app_process / app.prop.Fingers " + places);
        if (!said.isBlank()) System.out.println("  " + said.trim());
    }

    /** From sending a tap to the first picture that shows its effect. */
    private long[] tapDelays(int stream, int y, int times) throws Exception {
        long[] took = new long[times];
        // How far the phone's clock is ahead, from the quickest of a few questions.
        long ahead = 0, quickest = Long.MAX_VALUE;
        for (int i = 0; i < 8; i++) {
            long before = System.currentTimeMillis(), n = System.nanoTime(), there = Long.parseLong(shell("date +%s%3N").trim());
            long trip = (System.nanoTime() - n) / 1_000_000;
            if (trip < quickest) {
                quickest = trip;
                ahead = there - before - trip / 2;
            }
        }
        long asked = 0, came = 0;
        // What the connection itself says, on both ends, and a plain round trip next to it.
        System.out.println("  phone: " + shell("ping -c 5 -i 0.3 10.0.2.2 | tail -2; su 0 ss -tinm | grep -A1 47801 | cut -c1-420").trim().replace("\n", "\n    "));
        System.out.println("  Mac: " + new String(raw("sh", "-c", "ss -tinm | grep -A1 47801 | cut -c1-420"), StandardCharsets.UTF_8).trim().replace("\n", "\n    "));
        for (int i = 0; i < times; i++) {
            Thread.sleep(700);
            in.clear();
            long t = System.nanoTime();
            asked = System.currentTimeMillis() + ahead;
            press(stream, 32000, y);
            // A tap colours most of the page, which no other change does: a blinking cursor or a
            // picture sent twice is small. The press itself waits, so what counts is when it came.
            List<Integer> sizes = new ArrayList<>();
            int[] p;
            try {
                p = await(int[].class, 10, u -> u[0] == stream && u[1] != Engine.SOUND && sizes.add(u[2]) && u[2] > 2000);
            } catch (AssertionError e) {
                throw new AssertionError("tap " + i + ": pictures of " + sizes + " bytes only\n" + shell("logcat -d -v epoch -s AnyPhone:D Prop:I | tail -24"));
            }
            took[i] = p[4] - (t - START) / 1_000_000;
            came = asked + took[i];
        }
        java.util.Arrays.sort(took);
        System.out.printf("  the last one, on the phone's clock (to about %d ms): sent %.3f, picture came %.3f%n%s%n", quickest / 2, asked / 1e3, came / 1e3,
                shell("logcat -d -v epoch -s AnyPhone:D Prop:I | tail -24").replaceAll("(?m)^", "    "));
        return took;
    }

    private void press(int stream, int x, int y) throws Exception {
        for (Wire.PointerPhase phase : new Wire.PointerPhase[] {Wire.PointerPhase.Down, Wire.PointerPhase.Up}) {
            send(with(new Wire.Pointer(), p -> { p.stream = stream; p.x = x; p.y = y; p.phase = phase; p.buttons = 1; }));
            Thread.sleep(30);
        }
    }

    private void type(int stream, String text) {
        send(with(new Wire.Typed(), t -> { t.stream = stream; t.text = text; }));
    }
    @Override public void onStopped() { in.add("stopped"); }

    interface Step { void run() throws Exception; }

    /** One failing feature must not hide the others. */
    private void feature(String name, Step s) {
        if (!name.equals("pairing") && !name.matches(".*(" + only + ").*")) return;
        in.clear();
        try {
            s.run();
            System.out.println("PASS " + name);
        } catch (Throwable t) {
            failures++;
            System.out.println("FAIL " + name + ": " + t);
            try {
                shot("fail-" + name.replaceAll("\\W+", "-"));
                shell("rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml");
                Matcher m = Pattern.compile("(?:text|content-desc)=\"([^\"]+)\"").matcher(shell("cat /sdcard/ui.xml"));
                StringBuilder seen = new StringBuilder("  on screen:");
                while (m.find()) seen.append(" [").append(m.group(1)).append(']');
                System.out.println(seen);
                System.out.println("  log: " + shell("logcat -d -s AnyPhone:W | tail -14").trim().replace("\n", "\n       "));
            } catch (Exception e) {
                System.out.println("  no screenshot: " + e);
            }
        }
    }

    private <T> T await(Class<T> type, int seconds, Predicate<T> wanted) throws Exception {
        long end = System.nanoTime() + seconds * 1_000_000_000L;
        while (true) {
            Object o = in.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (o == null) throw new AssertionError("no " + type.getSimpleName() + " within " + seconds + " s");
            if (o instanceof Wire.Problem) System.out.println("  problem: " + ((Wire.Problem) o).text);
            if (type.isInstance(o) && wanted.test(type.cast(o))) return type.cast(o);
        }
    }

    private static byte[] raw(String... command) throws Exception {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        // Some commands never end on some versions of Android; one of them must not take the whole test along.
        CompletableFuture.delayedExecutor(90, TimeUnit.SECONDS).execute(p::destroyForcibly);
        byte[] out = p.getInputStream().readAllBytes();
        p.waitFor();
        return out;
    }

    private static String adb(String... args) throws Exception {
        List<String> c = new ArrayList<>(List.of("adb"));
        c.addAll(List.of(args));
        return new String(raw(c.toArray(new String[0])), StandardCharsets.UTF_8);
    }

    private static String as(String command) throws Exception {
        String said = shell(command).trim();
        System.out.println("  " + command.replaceAll(" --bind.*", "") + " -> " + said);
        return said;
    }

    private static String found(String query) throws Exception {
        String said = as(query);
        if (!said.contains("_id=")) throw new AssertionError(query + ": " + said);
        return said.replaceAll("(?s).*_id=(\\d+).*", "$1");
    }

    private static String shell(String command) throws Exception {
        return adb("shell", command);
    }

    private void shot(String name) throws Exception {
        Files.write(shots.resolve("phone-" + name + ".png"), raw("adb", "exec-out", "screencap", "-p"));
    }

    /** Finds something on the phone's screen by its text and taps it. */
    private void tap(String text, int seconds) throws Exception {
        long end = System.currentTimeMillis() + seconds * 1000L;
        Pattern p = Pattern.compile("(?:text|content-desc)=\"(?:" + text + ")\"[^>]*?bounds=\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\"");
        for (int n = 0; System.currentTimeMillis() < end; n++) {
            // All windows: menus over a text are windows of their own. Android 11 sometimes leaves the main one out then.
            shell("rm -f /sdcard/ui.xml; uiautomator dump " + (n % 2 == 0 ? "--windows " : "") + "/sdcard/ui.xml");
            String now = shell("cat /sdcard/ui.xml");
            Matcher m = p.matcher(now);
            // Emulated phones are slow; a person would press Wait as well.
            if (now.contains("t responding") && !text.equals("Wait")) {
                tap("Wait", 5);
                continue;
            }
            if (m.find()) {
                shell("input tap " + (Integer.parseInt(m.group(1)) + Integer.parseInt(m.group(3))) / 2 + " " + (Integer.parseInt(m.group(2)) + Integer.parseInt(m.group(4))) / 2);
                return;
            }
            Thread.sleep(500);
        }
        throw new AssertionError("nothing on the screen says " + text);
    }

    private <T extends Wire.Record> T with(T r, java.util.function.Consumer<T> f) {
        f.accept(r);
        return r;
    }

    private void send(Wire.Record r) {
        mac.send(Engine.EVERYONE, r);
    }

    public static void main(String[] a) {
        int bad = 1;
        try {
            Path shots = Paths.get(a[1]);
            if (a.length > 2) only = a[2];
            Files.createDirectories(shots);
            PhoneTest t = new PhoneTest(shots);
            t.run(a[0]);
            bad = t.failures;
        } catch (Throwable e) {
            e.printStackTrace();
        }
        System.out.println(bad == 0 ? "ALL FEATURES PASS" : bad + " FAILED");
        System.exit(Math.min(1, bad));
    }

    /** Which checks to run, for finding a mistake without waiting for all of them. */
    private static String only = "";

    private static double load() throws Exception {
        return Double.parseDouble(shell("cat /proc/loadavg").split(" ")[0]);
    }

    /** Scrolls until it is there, a third of the screen at a time. */
    private void find(String description) throws Exception {
        for (int i = 0; i < 9 && !screen().contains("content-desc=\"" + description + "\""); i++) shell("input swipe 500 1500 500 900 300");
    }

    private String screen() throws Exception {
        shell("rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml");
        return shell("cat /sdcard/ui.xml");
    }

    // ---- the one-time setup and what it adds --------------------------------------------------

    private Wire.Extras extras;

    private void extras() throws Exception {
        shell("setprop log.tag.AnyPhone DEBUG");
        feature("one-time setup over the cable", () -> {
            long t = System.nanoTime();
            System.out.println("  phone says: " + shell("P=$(pm path " + APP + " | head -1 | cut -d: -f2); CLASSPATH=$P app_process / app.anyphone.Setup all").trim());
            extras = await(Wire.Extras.class, 30, e -> e.running);
            System.out.println("  helper runs after " + (System.nanoTime() - t) / 1_000_000 + " ms; trusted " + extras.trusted + ", windows " + extras.panes + ", call sound " + extras.calls);
            // The shell user may open windows for apps from Android 14 on.
            if (!extras.trusted || extras.panes != (extras.android >= 34)) throw new AssertionError("not everything is on");
        });
        if (extras == null) {
            System.out.println(shell("logcat -d -s AnyPhone AndroidRuntime:E | tail -60"));
            return;
        }
        feature("screen without any question, with sound", () -> {
            stage("play");
            long t = System.nanoTime();
            send(with(new Wire.MirrorStart(), m -> { m.stream = 1; m.width = 1280; m.height = 1280; m.fps = 60; m.sound = true; }));
            await(int[].class, 10, u -> u[0] == 1 && u[1] == Engine.KEY && u[2] > 1000);
            System.out.println("  picture after " + (System.nanoTime() - t) / 1_000_000 + " ms");
            int[] heard = new int[2];
            try {
                await(int[].class, 10, u -> {
                    if (u[0] == 2) {
                        heard[0]++;
                        heard[1] = Math.max(heard[1], u[3]);
                    }
                    return u[0] == 2 && u[3] > 2000;
                });
            } catch (AssertionError e) {
                System.out.println("  " + heard[0] + " pieces of sound, loudest " + heard[1] + "\n" + shell("logcat -d -s Prop; dumpsys media.audio_policy | grep -iE 'submix' | head; dumpsys media.audio_flinger | grep -A12 -iE 'type.*submix|tracks of which' | head -70; dumpsys audio | grep -A8 'players:' | head -20"));
                send(with(new Wire.StreamStop(), s -> s.stream = 1));
                throw e;
            }
            System.out.println("  sound at " + heard[1] + " of 32767 with the phone's volume at " + shell("cmd media_session volume --stream 3 --get | tail -1").trim());
            long[] ms = tapDelays(1, 20000, 9);
            System.out.println("  tap to picture, software encoder: median " + ms[4] + " ms, worst " + ms[8] + " ms");
            send(with(new Wire.StreamStop(), s -> s.stream = 1));
            await(Wire.StreamStop.class, 10, s -> s.stream == 1);
        });
        if (extras.panes) feature("an app in its own window", () -> {
            shell("am force-stop app.prop; logcat -b main -c; input keyevent KEYCODE_HOME");
            send(new Wire.AppsWanted());
            await(Wire.Apps.class, 10, a -> a.all.stream().anyMatch(x -> x.id.equals("app.prop") && x.name.equals("Prop")));
            send(with(new Wire.MirrorStart(), m -> { m.stream = 16; m.app = "app.prop"; m.width = 800; m.height = 1200; m.dpi = 240; m.fps = 60; }));
            Wire.StreamInfo i = await(Wire.StreamInfo.class, 15, x -> x.stream == 16);
            await(int[].class, 10, u -> u[0] == 16 && u[1] == Engine.KEY);
            Thread.sleep(3000);
            press(16, 32000, 15000);
            said("tap 1 on display", 10);
            if (shell("logcat -d -s Prop").contains("on display 0")) throw new AssertionError("opened on the phone's own screen");
            type(16, "window ");
            type(16, "કેમ છો");
            said("text window કેમ છો", 10);
            if (!shell("dumpsys window | grep mCurrentFocus").toLowerCase().contains("launcher")) System.out.println("  note: " + shell("dumpsys window | grep mCurrentFocus").trim());
            long[] ms = tapDelays(16, 15000, 9);
            System.out.println("  " + i.width + " x " + i.height + ", tap to picture: median " + ms[4] + " ms, worst " + ms[8] + " ms");
        });
        if (extras.panes) feature("the window goes on while the phone is locked", () -> {
            try {
                shell("locksettings set-pin 1234; input keyevent KEYCODE_SLEEP");
                Thread.sleep(2500);
                in.clear();
                press(16, 32000, 15000);
                await(int[].class, 10, u -> u[0] == 16 && u[1] != Engine.SOUND && u[2] > 200);
            } finally {
                shell("locksettings clear --old 1234; input keyevent KEYCODE_WAKEUP; sleep 1; wm dismiss-keyguard");
            }
            send(with(new Wire.StreamStop(), s -> s.stream = 16));
            await(Wire.StreamStop.class, 10, s -> s.stream == 16);
        });
        feature("widgets of the phone on the Mac", () -> {
            send(new Wire.WidgetsWanted());
            Wire.Widgets all = await(Wire.Widgets.class, 10, w -> !w.all.isEmpty());
            for (Wire.Widget w : all.all) System.out.println("  " + w.name + ", " + w.width + " x " + w.height + ", " + w.id);
            Wire.Widget w = all.all.stream().filter(x -> x.id.toLowerCase().contains("clock")).findFirst().orElse(all.all.get(0));
            long t = System.nanoTime();
            send(with(new Wire.WidgetShow(), s -> { s.slot = 1; s.id = w.id; s.width = 200; s.height = 200; s.scale = 2; }));
            Wire.WidgetPicture p = await(Wire.WidgetPicture.class, 20, x -> x.slot == 1 && (x.problem != null || colors(x.png) > 1));
            if (p.problem != null) throw new AssertionError(p.problem);
            Files.write(shots.resolve("phone-widget.png"), p.png);
            System.out.println("  " + w.name + " after " + (System.nanoTime() - t) / 1_000_000 + " ms, " + p.png.length / 1024 + " KB");
            in.clear();
            send(with(new Wire.WidgetTap(), x -> { x.slot = 1; x.x = 32000; x.y = 32000; }));
            Thread.sleep(2000);
            send(with(new Wire.WidgetHide(), x -> x.slot = 1));
        });
        if (extras.android >= 33) feature("clipboard at once, without taking the focus", () -> {
            shell("am force-stop app.prop");
            stage(null);
            tap("field", 10);
            shell("input text direct; input keycombination KEYCODE_CTRL_LEFT KEYCODE_A");
            in.clear();
            long t = System.nanoTime();
            shell("input keycombination KEYCODE_CTRL_LEFT KEYCODE_C");
            await(Wire.ClipArrived.class, 10, c -> new String(c.data, StandardCharsets.UTF_8).equals("direct"));
            System.out.println("  " + (System.nanoTime() - t) / 1_000_000 + " ms, most of it for pressing the keys");
        });
        feature("the voices of a call move to the Mac and back", () -> {
            adb("emu", "gsm", "call", "5550166");
            Wire.Call c = await(Wire.Call.class, 20, x -> x.state == Wire.CallState.Ringing && x.number.contains("5550166"));
            Thread.sleep(1500);
            send(with(new Wire.CallCommand(), k -> { k.id = c.id; k.act = Wire.CallAct.Answer; }));
            Wire.Call on = await(Wire.Call.class, 20, x -> x.state == Wire.CallState.Active);
            Thread.sleep(1000);
            System.out.println("  devices: " + shell("dumpsys media.audio_policy | grep -iE 'telephony' | head -6").trim());
            if (on.can.contains(Wire.CallAct.SpeakOnMac) != extras.calls) throw new AssertionError("offer and ability differ");
            if (extras.calls) {
                send(with(new Wire.CallCommand(), k -> { k.id = c.id; k.act = Wire.CallAct.SpeakOnMac; }));
                Wire.CallSound s = await(Wire.CallSound.class, 10, x -> true);
                System.out.println("  on the Mac: " + s.onMac + " " + s.problem + ", mode " + shell("dumpsys audio | grep -m1 'mMode'").trim());
                if (s.onMac) {
                    await(int[].class, 10, u -> u[0] == 5 && u[1] == Engine.SOUND);
                    mac.sendLive(Engine.EVERYONE, 6, Engine.SOUND, new byte[640], 0, 640);
                    send(with(new Wire.CallCommand(), k -> { k.id = c.id; k.act = Wire.CallAct.SpeakOnPhone; }));
                    await(Wire.CallSound.class, 10, x -> !x.onMac);
                }
            } else {
                System.out.println("  this emulated phone has no call hardware, so it is not offered, as it should be");
            }
            send(with(new Wire.CallCommand(), k -> { k.id = c.id; k.act = Wire.CallAct.HangUp; }));
            await(Wire.Call.class, 20, x -> x.state == Wire.CallState.Ended);
        });
        feature("a stopped helper is told to the Mac", () -> {
            shell("pkill -f '^anyphone-helper'");
            await(Wire.Extras.class, 20, e -> !e.running && e.trusted);
        });
        feature("the extras stay off once turned off on the phone", () -> {
            String apk = shell("pm path " + APP).trim().replace("package:", "");
            shell("CLASSPATH=" + apk + " app_process / app.anyphone.Setup start");
            await(Wire.Extras.class, 20, e -> e.running);
            shell("am start -W -n " + APP + "/.MainActivity");
            Thread.sleep(1500);
            find("App windows and call sound");
            tap("App windows and call sound", 10);
            tap("Turn off: App windows and call sound", 10);
            await(Wire.Extras.class, 15, e -> !e.running && !e.trusted);
            Thread.sleep(5000);
            if (!shell("pgrep -f '^anyphone-helper'").isBlank()) throw new AssertionError("the helper still runs");
        });
    }

    // ---- new in 0.4 -----------------------------------------------------------------------------

    private static java.awt.image.BufferedImage picture(byte[] data) throws IOException {
        return javax.imageio.ImageIO.read(new ByteArrayInputStream(data));
    }

    /** How many clearly different colours a picture has; a blank one has one. */
    private static int colors(byte[] png) {
        try {
            var i = picture(png);
            if (i == null) return 0;
            Set<Integer> all = new HashSet<>();
            for (int y = 0; y < i.getHeight(); y += 3) for (int x = 0; x < i.getWidth(); x += 3) all.add(i.getRGB(x, y) & 0xE0E0E0);
            return all.size();
        } catch (IOException e) {
            return 0;
        }
    }

    private void pointer(int stream, Wire.PointerPhase phase, int x, int y, int button) {
        send(with(new Wire.Pointer(), p -> { p.stream = stream; p.phase = phase; p.x = x; p.y = y; p.buttons = button; }));
    }

    private String focus() throws Exception {
        return shell("dumpsys window | grep mCurrentFocus").trim();
    }

    // ---- the grid -------------------------------------------------------------------------------

    /** Left, top, right, bottom of everything in the app that can be pressed or written in. */
    private Map<String, int[]> pressable() throws Exception {
        Map<String, int[]> all = new LinkedHashMap<>();
        Matcher m = Pattern.compile("<node [^>]*?text=\"([^\"]*)\"[^>]*?class=\"([^\"]*)\" package=\"app\\.anyphone\"[^>]*?content-desc=\"([^\"]*)\"[^>]*?clickable=\"(true|false)\"[^>]*?bounds=\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\"").matcher(screen());
        while (m.find()) {
            if (!m.group(4).equals("true")) continue;
            // Android 12 also lists what is scrolled out of sight, without a size.
            if (m.group(5).equals(m.group(7)) || m.group(6).equals(m.group(8))) continue;
            String name = m.group(3).isEmpty() ? m.group(1) : m.group(3);
            all.put(name.isEmpty() ? "no name " + all.size() : name, new int[] {Integer.parseInt(m.group(5)), Integer.parseInt(m.group(6)), Integer.parseInt(m.group(7)), Integer.parseInt(m.group(8))});
        }
        return all;
    }

    private static final Set<String> TILES = Set.of("Send files", "Second display", "Clipboard", "Find my Mac"),
            ROWS = Set.of("Stay connected", "Alerts", "Notifications", "Texts", "Calls", "Silence from the Mac", "Mouse and keyboard", "Files and photos", "Camera and mic", "Web pages", "App windows and call sound");

    /**
     * Measures the main screen as it stands: equal margins, tiles of one size 8 apart in full rows,
     * settings of one width, nothing over the side or over something else, nothing smaller than 48.
     */
    private String measure(int width, int height, float dp) throws Exception {
        List<String> wrong = new ArrayList<>();
        Map<String, int[]> all = pressable();
        int right = 0;
        List<int[]> tiles = new ArrayList<>(), rows = new ArrayList<>();
        // Up to Android 12 the bar at the bottom is higher; there the lowest one shows where the list is cut.
        int low = all.values().stream().mapToInt(b -> b[3]).max().orElse(height);
        for (Map.Entry<String, int[]> e : all.entrySet()) {
            int[] b = e.getValue();
            // What is cut by the end of the screen is not small, only scrolled.
            boolean cut = b[3] >= Math.min(low, height - 50 * dp) || b[1] <= 60 * dp;
            right = Math.max(right, b[2]);
            if (e.getKey().startsWith("no name")) wrong.add("something without a name");
            if (b[2] - b[0] < 48 * dp - 2 || !cut && b[3] - b[1] < 48 * dp - 2) wrong.add(e.getKey() + " is " + Math.round((b[2] - b[0]) / dp) + " x " + Math.round((b[3] - b[1]) / dp));
            for (int[] o : all.values()) if (o != b && o[0] < b[2] && b[0] < o[2] && o[1] < b[3] && b[1] < o[3]) wrong.add(e.getKey() + " lies over something");
            if (TILES.contains(e.getKey()) && !cut) tiles.add(b);
            if (ROWS.contains(e.getKey())) rows.add(b);
        }
        if (right > width) wrong.add("reaches over the side by " + (right - width));
        int[] first = tiles.isEmpty() ? null : tiles.get(0);
        for (int[] t : tiles) {
            if (Math.abs(t[2] - t[0] - first[2] + first[0]) > 2 || Math.abs(t[3] - t[1] - first[3] + first[1]) > 2) wrong.add("tiles of different size");
            boolean starts = Math.abs(t[0] - first[0]) <= 2, follows = false;
            for (int[] o : tiles) follows |= Math.abs(t[0] - o[2] - 8 * dp) <= 2 && Math.abs(t[1] - o[1]) <= 2;
            if (!starts && !follows) wrong.add("a hole between tiles");
        }
        for (int[] r : rows) if (Math.abs(r[0] - rows.get(0)[0]) > 2 || Math.abs(r[2] - rows.get(0)[2]) > 2) wrong.add("settings of different width");
        // Tiles begin at the margin; rows lie in a group and begin 8 further in.
        int a = Integer.MAX_VALUE, b = Integer.MAX_VALUE, in = Math.round(8 * dp);
        for (Map.Entry<String, int[]> e : all.entrySet()) {
            int more = TILES.contains(e.getKey()) ? 0 : ROWS.contains(e.getKey()) ? in : -1;
            if (more < 0) continue;
            a = Math.min(a, e.getValue()[0] - more);
            b = Math.min(b, width - e.getValue()[2] - more);
        }
        if (a < 16 * dp - 2 || b < 16 * dp - 2) wrong.add("margins of only " + Math.round(a / dp) + " and " + Math.round(b / dp));
        // Lying down, the camera may take something on one side.
        if (width < height && Math.abs(a - b) > 3) wrong.add("margins " + Math.round(a / dp) + " and " + Math.round(b / dp));
        System.out.println("  " + Math.round(width / dp) + " x " + Math.round(height / dp) + ": " + all.size() + " to press, " + tiles.size() + " tiles, " + rows.size() + " settings, " + (wrong.isEmpty() ? "all in line, margins " + Math.round(a / dp) + " and " + Math.round(b / dp) : String.join("; ", wrong)));
        return wrong.isEmpty() ? "" : Math.round(width / dp) + ": " + String.join("; ", wrong) + "\n";
    }

    private void looks() throws Exception {
        feature("the app's screen on every size of phone, all in line", () -> {
            StringBuilder wrong = new StringBuilder();
            // width, height, dots per inch, size of text, dark
            Object[][] all = {{1080, 2400, 420, "1.0", "no"}, {1080, 2400, 420, "1.0", "yes"}, {720, 1600, 320, "1.0", "no"}, {720, 1280, 360, "1.0", "no"},
                    {1080, 2400, 420, "1.3", "no"}, {1080, 2400, 420, "2.0", "yes"}, {2400, 1080, 420, "1.0", "no"}, {1600, 2560, 320, "1.0", "no"},
                    // A large phone, a narrow one, a foldable opened, a flip phone, a small tablet on its side.
                    {1440, 3120, 600, "1.0", "no"}, {1080, 2520, 480, "1.0", "no"}, {1840, 2208, 420, "1.0", "no"}, {1080, 2640, 420, "1.0", "yes"}, {1920, 1200, 240, "1.0", "no"}};
            try {
                for (Object[] o : all) {
                    int w = (int) o[0], h = (int) o[1], dpi = (int) o[2];
                    shell("wm size " + w + "x" + h + "; wm density " + dpi + "; settings put system font_scale " + o[3] + "; cmd uimode night " + o[4]);
                    Thread.sleep(2500);
                    shell("am start -W -n " + APP + "/.MainActivity");
                    Thread.sleep(2000);
                    String name = Math.round(w / (dpi / 160f)) + (o[3].equals("1.0") ? "" : "-text-" + o[3]) + (o[4].equals("yes") ? "-dark" : "");
                    shot("grid-" + name);
                    wrong.append(measure(w, h, dpi / 160f));
                    shell("input swipe " + w / 2 + " " + h * 3 / 4 + " " + w / 2 + " " + h / 5 + " 300");
                    Thread.sleep(700);
                    shot("grid-" + name + "-end");
                    wrong.append(measure(w, h, dpi / 160f));
                }
            } finally {
                shell("wm size reset; wm density reset; settings put system font_scale 1.0; cmd uimode night no");
                Thread.sleep(3000);
            }
            if (wrong.length() > 0) throw new AssertionError(wrong.toString());
        });
        feature("one question at a time, and away again", () -> {
            shell("am start -W -n " + APP + "/.MainActivity");
            Thread.sleep(1000);
            find("Calls");
            tap("Calls", 10);
            Thread.sleep(600);
            shot("17-sheet");
            if (!screen().contains("answer, decline and dial") && !screen().contains("Answer, decline and dial")) throw new AssertionError("no question");
            // Pulled down with the finger; then the same with Back. From the top of it and not from a button near the
            // edge of the screen: a slow emulator sends too few steps for a speed, so the distance has to do.
            int[] b = pressable().get("Done");
            int x = (b[0] + b[2]) / 2, y = (b[1] + b[3]) / 2;
            shell("input swipe " + x + " " + (y - 400) + " " + x + " 2380 300");
            Thread.sleep(800);
            if (screen().contains("Answer, decline and dial")) throw new AssertionError("it cannot be thrown away");
            tap("Calls", 10);
            Thread.sleep(600);
            // The page below must not be reached while there is a question.
            for (int i = 0; i < 6; i++) {
                shell("input keyevent KEYCODE_TAB");
                Matcher m = Pattern.compile("(?:text|content-desc)=\"([^\"]+)\"[^>]*?focused=\"true\"").matcher(screen());
                if (m.find() && TILES.contains(m.group(1))) throw new AssertionError("the keyboard leaves the question for " + m.group(1));
            }
            shell("input keyevent KEYCODE_BACK");
            Thread.sleep(600);
            tap("Calls", 10);
            Thread.sleep(600);
            shell("input keyevent KEYCODE_BACK");
            Thread.sleep(600);
            if (screen().contains("Answer, decline and dial") || !focus().contains(APP)) throw new AssertionError("Back does something else: " + focus());
        });
        feature("files chosen in the app", () -> {
            shell("mkdir -p /sdcard/Download; echo chosen > /sdcard/Download/chosen-here.txt; content call --uri content://media --method scan_file --arg /sdcard/Download/chosen-here.txt");
            shell("am start -W -f 0x10008000 -n " + APP + "/.MainActivity");
            Thread.sleep(1000);
            tap("Send files", 10);
            Thread.sleep(2500);
            shot("19-choose");
            try {
                tap("chosen-here.txt", 12);
            } catch (AssertionError e) {
                // Not among the recent ones: by way of the folder.
                tap("Show roots", 5);
                Thread.sleep(800);
                tap("Downloads", 5);
                shot("19-downloads");
                tap("chosen-here.txt", 12);
            }
            Thread.sleep(1500);
            // Android 11's own window for files takes no taps from a test, only keys.
            if (shell("dumpsys window | grep mCurrentFocus").contains("documentsui")) shell("input keyevent KEYCODE_TAB; input keyevent KEYCODE_ENTER");
            await(Wire.FileDone.class, 20, f -> f.error == null && f.name.contains("chosen-here"));
        });
        feature("the keyboard walks through the app", () -> {
            // Begun anew, but not stopped: Android would switch its accessibility service off.
            shell("am start -W -f 0x10008000 -n " + APP + "/.MainActivity");
            Thread.sleep(1500);
            Set<String> seen = new LinkedHashSet<>();
            for (int i = 0; i < 10; i++) {
                shell("input keyevent KEYCODE_TAB");
                Thread.sleep(250);
                Matcher m = Pattern.compile("content-desc=\"([^\"]*)\"[^>]*?focused=\"true\"").matcher(screen());
                if (m.find()) seen.add(m.group(1));
                if (i == 2) shot("18-focus");
            }
            System.out.println("  " + String.join(" > ", seen));
            if (seen.size() < 7 || !seen.contains("Second display")) throw new AssertionError("only " + seen);
        });
    }

    private void newer() throws Exception {
        looks();
        feature("the Mac's mouse and keyboard on the phone's own screen", () -> {
            shell("am force-stop app.prop");
            stage(null);
            for (int x = 2000; x <= 32000; x += 3000) {
                pointer(8, Wire.PointerPhase.Hover, x, 20000, 0);
                Thread.sleep(16);
            }
            Thread.sleep(500);
            if (!shell("dumpsys window windows").contains("AnyPhone pointer")) throw new AssertionError("no pointer on the screen");
            shot("10-pointer");
            pointer(8, Wire.PointerPhase.Down, 32000, 20000, 1);
            Thread.sleep(40);
            pointer(8, Wire.PointerPhase.Up, 32000, 20000, 1);
            said("tap 1 on display 0", 10);
            type(8, "from the Mac");
            said("text from the Mac", 10);
            pointer(8, Wire.PointerPhase.Down, 32000, 20000, 2);
            Thread.sleep(1500);
            // The first Back may only close the keyboard.
            if (focus().contains("app.prop")) {
                pointer(8, Wire.PointerPhase.Down, 32000, 20000, 2);
                Thread.sleep(1500);
            }
            if (focus().contains("app.prop")) throw new AssertionError("the right button does not go back: " + focus());
            pointer(8, Wire.PointerPhase.Cancel, 0, 0, 0);
            Thread.sleep(500);
            if (shell("dumpsys window windows").contains("AnyPhone pointer")) throw new AssertionError("the pointer stays");
        });
        feature("the phone as the Mac's second display", () -> {
            byte[] film = Files.readAllBytes(Paths.get("mac/Tests/moving.h264"));
            // Android explains full screen once, in a window that takes the first touches.
            shell("settings put secure immersive_mode_confirmations confirmed; input keyevent KEYCODE_HOME");
            send(with(new Wire.DisplayWanted(), d -> d.on = true));
            Wire.DisplayReady r = await(Wire.DisplayReady.class, 15, x -> x.width > x.height);
            System.out.println("  " + r.width + " x " + r.height + ", " + r.dpi + " dots per inch, " + r.fps + " pictures a second");
            // Cut where a new picture starts, with the settings in front of the first.
            List<Integer> cuts = new ArrayList<>();
            for (int i = 0; i + 4 < film.length; i++) {
                if (film[i] == 0 && film[i + 1] == 0 && film[i + 2] == 1 && (film[i + 3] & 0x1f) <= 5) cuts.add(i > 0 && film[i - 1] == 0 ? i - 1 : i);
            }
            cuts.set(0, 0);
            cuts.add(film.length);
            int goes = 0;
            do {
                for (int i = 0; i + 1 < cuts.size(); i++) {
                    mac.sendLive(Engine.EVERYONE, 7, i == 0 ? Engine.KEY : Engine.DELTA, film, cuts.get(i), cuts.get(i + 1) - cuts.get(i));
                    Thread.sleep(16);
                }
                Thread.sleep(1000);
            } while (++goes < 4 && screen().contains("Waiting for your Mac"));
            System.out.println("  shown after sending the film " + goes + " times; asked again for a complete picture "
                    + in.stream().filter(x -> x instanceof Wire.KeyframeWanted).count() + " times");
            shot("11-display");
            int seen = colors(Files.readAllBytes(shots.resolve("phone-11-display.png")));
            System.out.println("  " + (cuts.size() - 1) + " pictures sent, " + seen + " colours on the phone's screen");
            if (seen < 3 || screen().contains("Waiting for your Mac")) throw new AssertionError("nothing to see");
            in.clear();
            shell("input tap 600 500");
            await(Wire.Pointer.class, 5, p -> p.stream == 7 && p.phase == Wire.PointerPhase.Hover);
            Wire.Pointer down = await(Wire.Pointer.class, 5, p -> p.phase == Wire.PointerPhase.Down);
            await(Wire.Pointer.class, 5, p -> p.phase == Wire.PointerPhase.Up);
            if (down.buttons != 1) throw new AssertionError("button " + down.buttons);
            shell("input swipe 600 500 600 500 900");
            await(Wire.Pointer.class, 5, p -> p.phase == Wire.PointerPhase.Down && p.buttons == 2);
            // Quickly up with two fingers, and apart.
            in.clear();
            fingers("500 800 700 800 500 300 700 300 200");
            List<Wire.Scroll> all = untilLift();
            Wire.Scroll up = all.get(all.size() - 1);
            int far = all.stream().mapToInt(w -> w.dy).sum();
            System.out.println("  two fingers 500 up: " + far + ", lifted at " + up.speedY + " a second");
            if (Math.abs(far + 500) > 25 || up.zoom != null || up.speedY == null || up.speedY > -1200 || up.speedY < -5000) throw new AssertionError("wrong way or speed");
            in.clear();
            fingers("500 500 700 500 300 500 900 500 300");
            all = untilLift();
            double grown = all.stream().mapToDouble(w -> w.zoom == null ? 0 : 1 + w.zoom / 10000.0).reduce(1, (x, y) -> x * y);
            System.out.println("  two fingers three times as far apart: " + grown);
            if (Math.abs(grown - 3) > 0.1) throw new AssertionError("no pinch");
            in.clear();
            shell("input keyevent KEYCODE_BACK");
            await(Wire.StreamStop.class, 5, s -> s.stream == 7);
            send(with(new Wire.DisplayWanted(), d -> d.on = true));
            await(Wire.DisplayReady.class, 15, x -> true);
            send(with(new Wire.StreamStop(), s -> s.stream = 7));
            Thread.sleep(1500);
            if (focus().contains("DisplayActivity")) throw new AssertionError("it stays open");
        });
        feature("a photo for what is being written on the Mac", () -> {
            send(with(new Wire.CaptureWanted(), c -> { c.request = 51; c.kind = Wire.CaptureKind.Photo; }));
            Thread.sleep(3000);
            tap("Take photo", 15);
            Thread.sleep(3000);
            shot("12-camera");
            tap("Use photo", 20);
            Wire.Captured c = await(Wire.Captured.class, 15, x -> x.request == 51);
            var p = c.picture == null ? null : picture(c.picture);
            if (p == null) throw new AssertionError("no photo");
            System.out.println("  photo " + p.getWidth() + " x " + p.getHeight() + ", " + c.picture.length / 1024 + " KB");
            send(with(new Wire.CaptureWanted(), x -> { x.request = 52; x.kind = Wire.CaptureKind.Scan; }));
            for (int i = 0; i < 10 && !screen().contains("Take photo"); i++) Thread.sleep(500);
            shell("input keyevent KEYCODE_BACK");
            if (await(Wire.Captured.class, 10, x -> x.request == 52).picture != null) throw new AssertionError("cancelling sent a picture");
        });
        feature("a sketch for the Mac", () -> {
            send(with(new Wire.CaptureWanted(), c -> { c.request = 53; c.kind = Wire.CaptureKind.Sketch; }));
            Thread.sleep(2500);
            shell("input swipe 300 700 800 1200 300; input swipe 800 700 300 1200 300");
            tap("Red", 10);
            shell("input swipe 300 1300 800 1300 300");
            shot("13-sketch");
            tap("Done", 10);
            Wire.Captured c = await(Wire.Captured.class, 10, x -> x.request == 53);
            var p = c.picture == null ? null : picture(c.picture);
            int[] marks = new int[2];
            for (int y = 0; p != null && y < p.getHeight(); y += 2) for (int x = 0; x < p.getWidth(); x += 2) {
                int v = p.getRGB(x, y), red = v >> 16 & 255, blue = v & 255;
                if (red < 60 && blue < 60) marks[0]++;
                if (red > 180 && blue < 60) marks[1]++;
            }
            System.out.println("  " + marks[0] + " black and " + marks[1] + " red points");
            if (marks[0] < 200 || marks[1] < 100) throw new AssertionError("the lines are missing");
        });
        feature("showing and finding, started on the phone", () -> {
            shell("am start -W -n " + APP + "/.MainActivity");
            Thread.sleep(1500);
            shot("14-app");
            tap("Show on Mac", 10);
            await(Wire.Show.class, 5, s -> s.stream == 1);
            tap("Find my Mac", 10);
            await(Wire.Ring.class, 5, r -> r.on);
            tap("Stop the sound", 10);
            await(Wire.Ring.class, 5, r -> !r.on);
        });
        feature("going on with a web page, both ways", () -> {
            shell("am start -W -n " + APP + "/.MainActivity");
            Thread.sleep(1000);
            find("Web pages");
            tap("Web pages", 10);
            tap("Allow: Web pages", 10);
            send(with(new Wire.Page(), p -> { p.url = "https://en.wikipedia.org/wiki/Sitar"; p.title = "Sitar"; }));
            for (int i = 0; !shell("dumpsys notification --noredact").contains("(Sitar)"); i++) {
                if (i == 20) throw new AssertionError("the Mac's page is not offered");
                Thread.sleep(500);
            }
            send(new Wire.Page());
            // The emulated phone's browser starts with questions otherwise.
            shell("pm grant com.android.chrome android.permission.POST_NOTIFICATIONS; am set-debug-app --persistent com.android.chrome; echo 'chrome --disable-fre --no-default-browser-check --no-first-run' > /data/local/tmp/chrome-command-line");
            in.clear();
            shell("am start -W -a android.intent.action.VIEW -d 'https://example.com/' com.android.chrome");
            try {
                Wire.Page p = await(Wire.Page.class, 30, x -> x.url.contains("example.com"));
                System.out.println("  " + p.url + ", " + p.title);
            } finally {
                shot("15-browser");
            }
            shell("input keyevent KEYCODE_HOME");
            await(Wire.Page.class, 10, x -> x.url.isEmpty());
        });
        feature("a widget after one question on the phone", () -> {
            shell("input keyevent KEYCODE_HOME");
            send(with(new Wire.WidgetShow(), s -> { s.slot = 2; s.id = "com.google.android.deskclock/com.android.alarmclock.DigitalAppWidgetProvider"; s.width = 200; s.height = 120; s.scale = 2; }));
            Wire.WidgetPicture first = await(Wire.WidgetPicture.class, 15, x -> x.slot == 2);
            System.out.println("  the Mac shows: " + first.problem);
            Thread.sleep(1500);
            shot("16-question");
            tap("(?i)create|allow", 15);
            Wire.WidgetPicture p = await(Wire.WidgetPicture.class, 20, x -> x.slot == 2 && (x.problem != null || colors(x.png) > 2));
            if (p.problem != null) throw new AssertionError(p.problem);
            Files.write(shots.resolve("phone-widget-clock.png"), p.png);
            send(with(new Wire.WidgetHide(), x -> x.slot = 2));
        });
        feature("sending a picture message", () -> {
            var i = new java.awt.image.BufferedImage(1600, 1200, java.awt.image.BufferedImage.TYPE_INT_RGB);
            Random r = new Random(5);
            for (int y = 0; y < 1200; y++) for (int x = 0; x < 1600; x++) i.setRGB(x, y, (x * 255 / 1600) << 16 | (y * 255 / 1200) << 8 | r.nextInt(64));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            javax.imageio.ImageIO.write(i, "jpeg", out);
            System.out.println("  " + out.size() / 1024 + " KB from the Mac");
            send(with(new Wire.SmsSend(), s -> { s.token = 9; s.to.add("5550155"); s.body = "કેમ છો, a picture"; s.picture = out.toByteArray(); }));
            // This emulated phone's network carries no picture messages, so it has to be told apart
            // from one that went out, and Android's own parser has to find everything in it.
            // Android 12 tries for minutes before it gives up.
            Wire.SmsState end = await(Wire.SmsResult.class, 400, x -> x.token == 9).state;
            String parsed = shell("su 0 cp /data/data/" + APP + "/cache/message.pdu /data/local/tmp/m.pdu; su 0 chmod 644 /data/local/tmp/m.pdu; "
                    + "CLASSPATH=$(pm path app.prop | cut -d: -f2) app_process / app.prop.Pdu /data/local/tmp/m.pdu").trim();
            System.out.println("  " + end + "; Android reads: " + parsed);
            if (end != Wire.SmsState.Failed) throw new AssertionError("it cannot have been sent");
            if (!parsed.matches("(?s).*SendReq to 5550155.*image/jpeg \\d{4,}.*") || !parsed.contains("[કેમ છો, a picture] charset 106")) throw new AssertionError("not what was sent");
        });
    }

    private boolean paired;

    /** Where emulated phones say how to join their radio. */
    private static final Path RADIO = Paths.get(System.getProperty("java.io.tmpdir"), "netsim.ini");

    /** The engine's headset with an emulated radio in place of the USB stick, joined to that of the phone. */
    private static final class Radio implements AutoCloseable {
        private final Process headset;
        private final Socket air;
        private final LinkedBlockingQueue<byte[]> said = new LinkedBlockingQueue<>();

        Radio(String engine, Path bond) throws Exception {
            String port = Files.readAllLines(RADIO).stream().filter(l -> l.startsWith("hci.port=")).findFirst().get().substring(9).trim();
            air = new Socket("127.0.0.1", Integer.parseInt(port));
            headset = new ProcessBuilder(engine, "headset", bond.toString(), "Sample Mac Calls").redirectError(ProcessBuilder.Redirect.INHERIT).start();
            run(() -> {
                DataInputStream from = new DataInputStream(headset.getInputStream());
                while (true) {
                    byte[] b = new byte[Short.toUnsignedInt(Short.reverseBytes(from.readShort()))];
                    from.readFully(b);
                    if (b[0] <= 4) air.getOutputStream().write(b);
                    else said.add(b);
                }
            });
            run(() -> {
                DataInputStream from = new DataInputStream(air.getInputStream());
                while (true) {
                    int kind = from.readByte();
                    byte[] head = new byte[kind == 2 ? 4 : kind == 3 ? 3 : 2];
                    from.readFully(head);
                    int more = kind == 2 ? (head[2] & 255) | (head[3] & 255) << 8 : head[head.length - 1] & 255;
                    byte[] all = Arrays.copyOf(head, head.length + more);
                    from.readFully(all, head.length, more);
                    say(kind, all);
                }
            });
        }

        private interface Pump { void go() throws Exception; }

        private static void run(Pump p) {
            Thread t = new Thread(() -> {
                try {
                    p.go();
                } catch (Exception e) {
                    // Closed.
                }
            });
            t.setDaemon(true);
            t.start();
        }

        synchronized void say(int kind, byte... body) throws IOException {
            ByteBuffer b = ByteBuffer.allocate(body.length + 3).order(ByteOrder.LITTLE_ENDIAN);
            b.putShort((short) (body.length + 1)).put((byte) kind).put(body);
            headset.getOutputStream().write(b.array());
            headset.getOutputStream().flush();
        }

        void say(int kind, int what) throws IOException {
            say(kind, new byte[] {(byte) what});
        }

        /** Waits for one kind of news; a problem on the way ends it. */
        byte[] next(char kind, int seconds) throws Exception {
            long end = System.currentTimeMillis() + seconds * 1000L;
            while (true) {
                byte[] b = said.poll(Math.max(0, end - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
                if (b == null) throw new AssertionError("the headset did not say " + kind);
                byte[] body = Arrays.copyOfRange(b, 1, b.length);
                if (b[0] == kind) return body;
                if (b[0] == 'P') throw new AssertionError(new String(body, StandardCharsets.UTF_8));
            }
        }

        @Override public void close() throws IOException {
            headset.destroy();
            air.close();
        }
    }

    private void run(String engine) throws Exception {
        Path home = Files.createTempDirectory("mac");
        mac = new Engine(List.of(engine, "serve", "--home", home + "/engine", "--downloads", home + "/in",
                "--name", "MacBook", "--listen", "47801"), this);
        await(Wire.Ready.class, 10, r -> true);
        // A phone that just started is busy; dialogs about that would cover what is tested.
        shell("settings put global hide_error_dialogs 1; settings put global window_animation_scale 0; settings put global transition_animation_scale 0; settings put global animator_duration_scale 0");
        for (int i = 0; i < 60 && load() > 3; i++) Thread.sleep(3000);
        System.out.println("  phone settled, load " + load());
        shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard");
        shell("am start -W -n " + APP + "/.MainActivity");
        Thread.sleep(2000);
        shot("1-start");

        feature("pairing", () -> {
            mac.send(0, with(new Wire.StartPairing(), p -> p.addrs.add("10.0.2.2")));
            String code = await(Wire.PairingOffer.class, 5, o -> true).code;
            shell("am start -W -a android.intent.action.VIEW -d 'anyphone://pair?code=" + code + "'");
            tap("Pair with this Mac", 15);
            Wire.PairingRequest asked = await(Wire.PairingRequest.class, 20, o -> true);
            feature("six digits on the phone", () -> {
                shot("2-pairing");
                String digits = asked.check.substring(0, 3) + " " + asked.check.substring(3);
                long end = System.currentTimeMillis() + 15_000;
                do {
                    shell("rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml");
                    if (shell("cat /sdcard/ui.xml").contains(digits)) return;
                    Thread.sleep(300);
                } while (System.currentTimeMillis() < end);
                throw new AssertionError("the phone does not show " + digits);
            });
            mac.send(0, with(new Wire.ConfirmPairing(), c -> c.accept = true));
            await(Wire.Device.class, 20, d -> d.link == Wire.LinkState.Connected);
            paired = true;
        });
        if (!paired) return;
        feature("asks for what it needs right after pairing", () -> {
            long end = System.currentTimeMillis() + 15_000;
            while (!screen().contains("Tap Allow here") && System.currentTimeMillis() < end) Thread.sleep(300);
            shot("2-guide");
            if (!screen().contains("Stay connected") || !screen().contains("1 of ")) throw new AssertionError("no question by itself");
            tap("Skip", 10);
            Thread.sleep(800);
            if (!screen().contains("2 of ")) throw new AssertionError("no second question");
        });
        // Whatever is still asked would cover what is tested.
        shell("input keyevent KEYCODE_BACK");
        Thread.sleep(600);

        for (String p : "POST_NOTIFICATIONS READ_SMS SEND_SMS READ_CONTACTS READ_PHONE_STATE READ_CALL_LOG ANSWER_PHONE_CALLS CALL_PHONE CAMERA RECORD_AUDIO".split(" ")) {
            shell("pm grant " + APP + " android.permission." + p);
        }
        shell("appops set " + APP + " MANAGE_EXTERNAL_STORAGE allow");
        // Android 10 has the older permissions instead.
        shell("pm grant " + APP + " android.permission.READ_EXTERNAL_STORAGE; pm grant " + APP + " android.permission.WRITE_EXTERNAL_STORAGE");
        shell("cmd notification allow_listener " + APP + "/" + APP + ".NotifyService");
        shell("cmd notification allow_dnd " + APP);
        shell("settings put secure enabled_accessibility_services " + APP + "/" + APP + ".TouchService");
        shell("settings put secure accessibility_enabled 1");
        shell("dumpsys deviceidle whitelist +" + APP);
        Thread.sleep(3000);
        shell("am start -W -n " + APP + "/.MainActivity");
        Thread.sleep(1500);
        shot("3-connected");

        feature("status", () -> {
            shell("dumpsys battery set level 73");
            Wire.Status s = await(Wire.Status.class, 10, x -> x.battery == 73);
            shell("dumpsys battery reset");
            if (s.network == Wire.Network.None) throw new AssertionError("no network");
        });
        feature("notification with one-time code", () -> {
            shell("cmd notification post -S bigtext -t 'Bank' otp 'Your verification code is 482 913'");
            Wire.Notification n = await(Wire.Notification.class, 10, x -> x.title.equals("Bank"));
            if (!"482913".equals(n.code)) throw new AssertionError("code: " + n.code);
            send(with(new Wire.Removed(), r -> r.key = n.key));
            await(Wire.Removed.class, 10, r -> r.key.equals(n.key));
            send(with(new Wire.IconWanted(), i -> i.app = "com.android.settings"));
            if (await(Wire.AppIcon.class, 10, i -> true).png.length < 100) throw new AssertionError("no icon");
        });
        feature("incoming text and history", () -> {
            Thread.sleep(500);
            adb("emu", "sms", "send", "5550123", "Hello from the test");
            Wire.Sms s = await(Wire.Sms.class, 20, x -> x.body.contains("Hello from the test"));
            if (s.outgoing || !s.with.get(0).contains("5550123")) throw new AssertionError("wrong sender");
            send(with(new Wire.SmsHistory(), h -> { h.thread = s.thread; h.limit = 20; }));
            await(Wire.Sms.class, 10, x -> x.id == s.id);
        });
        feature("a message with a picture", () -> {
            // Only the phone's own messages app may write these, unless root allows it. The message
            // comes first and its contents later, so an app that looks at once finds nothing.
            shell("su 0 appops set com.android.shell WRITE_SMS allow");
            String thread = found("content query --uri 'content://mms-sms/threadID?recipient=5550188'");
            as("content insert --uri content://mms/inbox --bind thread_id:i:" + thread + " --bind date:l:" + System.currentTimeMillis() / 1000
                    + " --bind m_type:i:132 --bind msg_box:i:1 --bind read:i:0");
            String id = found("content query --uri content://mms --projection _id --where 'm_type=132'");
            as("content insert --uri content://mms/" + id + "/addr --bind address:s:5550188 --bind type:i:137 --bind charset:i:106");
            as("content insert --uri content://mms/" + id + "/part --bind seq:i:2 --bind ct:s:image/png --bind cl:s:a.png");
            String part = found("content query --uri content://mms/" + id + "/part --projection _id");
            shell("screencap -p /data/local/tmp/a.png");
            // Android 11 fails at this in its own code; root can put the picture there as well.
            if (as("content write --uri content://mms/part/" + part + " < /data/local/tmp/a.png").contains("Error")) {
                shell("su 0 cp /data/local/tmp/a.png $(content query --uri content://mms/part --projection _data --where '_id=" + part + "' | sed 's/.*_data=//')");
            }
            as("content insert --uri content://mms/" + id + "/part --bind seq:i:1 --bind ct:s:text/plain --bind text:s:Look");
            as("content update --uri content://mms/" + id + " --bind read:i:1");
            Wire.Sms s = await(Wire.Sms.class, 20, x -> !x.pictures.isEmpty());
            if (s.outgoing || !s.with.equals(List.of("5550188"))) throw new AssertionError("wrong sender " + s.with);
            in.clear();
            send(with(new Wire.SmsHistory(), h -> { h.thread = s.thread; h.limit = 20; }));
            Wire.Sms again = await(Wire.Sms.class, 10, x -> x.id == s.id && x.body.equals("Look"));
            var p = again.pictures.isEmpty() ? null : javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(again.pictures.get(0)));
            if (p == null || Math.max(p.getWidth(), p.getHeight()) != 960) throw new AssertionError(again.pictures.size() + " pictures");
            System.out.println("  picture " + p.getWidth() + " x " + p.getHeight() + ", " + again.pictures.get(0).length / 1024 + " KB");
        });
        feature("reply and buttons of a notification", () -> {
            stage("notify");
            Wire.Notification n = await(Wire.Notification.class, 10, x -> x.title.equals("Asha"));
            if (n.actions.size() != 3 || !n.actions.get(0).reply) throw new AssertionError("actions: " + n.actions.size());
            send(with(new Wire.Acted(), a -> { a.key = n.key; a.action = 0; a.reply = "હા, આઠ વાગે"; }));
            said("reply: હા, આઠ વાગે", 10);
            send(with(new Wire.Acted(), a -> { a.key = n.key; a.action = 1; }));
            said("read", 10);
        });
        feature("a notification that opens an app shows the phone on the Mac", () -> {
            // The button only where Android can say that it opens an app; the notification itself always.
            shell("am force-stop app.prop");
            stage("notify");
            Wire.Notification n = await(Wire.Notification.class, 10, x -> x.title.equals("Asha"));
            for (int what : Integer.parseInt(shell("getprop ro.build.version.sdk").trim()) >= 31 ? new int[] {2, 1000} : new int[] {1000}) {
                shell("input keyevent HOME");
                Thread.sleep(1500);
                send(with(new Wire.Acted(), a -> { a.key = n.key; a.action = what; }));
                await(Wire.Show.class, 10, x -> x.stream == 1);
                boolean front = false;
                for (int i = 0; i < 20 && !front; i++) {
                    Thread.sleep(500);
                    front = shell("dumpsys window | grep mCurrentFocus").contains("app.prop");
                }
                if (!front) throw new AssertionError("the app is not in front after " + what);
            }
        });
        feature("music: what plays, pause, next, volume", () -> {
            stage("play");
            await(Wire.NowPlaying.class, 10, n -> n.title.equals("Morning Raga") && n.artist.equals("Sitar Ensemble") && n.playing);
            send(with(new Wire.MediaCommand(), m -> m.act = Wire.MediaAct.Toggle));
            said("player pauses", 10);
            await(Wire.NowPlaying.class, 10, n -> !n.playing);
            send(with(new Wire.MediaCommand(), m -> m.act = Wire.MediaAct.Next));
            said("next", 10);
            send(with(new Wire.MediaCommand(), m -> { m.act = Wire.MediaAct.Volume; m.value = 80; }));
            await(Wire.NowPlaying.class, 10, n -> n.volume >= 70 && n.volume <= 90);
        });
        feature("contacts", () -> {
            shell("content insert --uri content://com.android.contacts/raw_contacts --bind account_type:n: --bind account_name:n:");
            String id = shell("content query --uri content://com.android.contacts/raw_contacts --projection _id").trim().replaceAll("(?s).*_id=(\\d+).*", "$1");
            String data = "content insert --uri content://com.android.contacts/data --bind raw_contact_id:i:" + id + " --bind mimetype:s:vnd.android.cursor.item/";
            shell(data + "name --bind data1:s:'Ravi Shah'");
            shell(data + "phone_v2 --bind data1:s:5550777");
            mac.send(0, new Wire.NetworkChanged());
            shell("am force-stop " + APP + "; am start -W -n " + APP + "/.MainActivity");
            await(Wire.Contacts.class, 30, c -> c.all.stream().anyMatch(x -> x.name.equals("Ravi Shah") && x.numbers.contains("5550777")));
            // Stopping an app by force also switches its accessibility service off. Android 11 forgets that only
            // once it leaves the list; being stopped has emptied that already, so it goes in, out and in again.
            String on = "settings put secure enabled_accessibility_services " + APP + "/" + APP + ".TouchService; settings put secure accessibility_enabled 1; sleep 2; ";
            shell(on + "settings put secure enabled_accessibility_services ''; settings put secure accessibility_enabled 1; sleep 2; " + on);
            shell("cmd notification disallow_listener " + APP + "/" + APP + ".NotifyService; cmd notification allow_listener " + APP + "/" + APP + ".NotifyService");
            Thread.sleep(2500);
        });
        feature("links from the share sheet, and to the phone", () -> {
            // Without -W: this window closes before it is drawn, and Android 10 and 11 would wait for it forever.
            shell("am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT 'https://example.com/a?b=1' -n " + APP + "/.ShareActivity");
            await(Wire.Link.class, 10, l -> l.url.equals("https://example.com/a?b=1"));
        });
        feature("typing on the phone, in any script", () -> {
            stage(null);
            tap("field", 10);
            Thread.sleep(1500);
            type(1, "hello ");
            type(1, "નમસ્તે");
            said("text hello નમસ્તે", 10);
            send(with(new Wire.Key(), k -> { k.stream = 1; k.usage = 0x2A; k.down = true; }));
            said("text hello નમસ્ત\n", 10);
        });
        feature("sending a text", () -> {
            send(with(new Wire.SmsSend(), s -> { s.token = 7; s.to.add("5550123"); s.body = "Reply from the Mac"; }));
            // Either may be first.
            Wire.SmsState[] result = new Wire.SmsState[1];
            boolean[] listed = new boolean[1];
            await(Wire.Record.class, 30, x -> {
                if (x instanceof Wire.SmsResult && ((Wire.SmsResult) x).token == 7) result[0] = ((Wire.SmsResult) x).state;
                if (x instanceof Wire.Sms && ((Wire.Sms) x).outgoing && ((Wire.Sms) x).body.equals("Reply from the Mac")) listed[0] = true;
                return result[0] != null && listed[0];
            });
            if (result[0] != Wire.SmsState.Sent) throw new AssertionError("result " + result[0]);
        });
        feature("incoming call, answer, hang up", () -> {
            adb("emu", "gsm", "call", "5550199");
            Wire.Call c = await(Wire.Call.class, 20, x -> x.state == Wire.CallState.Ringing && x.number.contains("5550199"));
            Thread.sleep(1500);
            send(with(new Wire.CallCommand(), k -> { k.id = c.id; k.act = Wire.CallAct.Answer; }));
            await(Wire.Call.class, 20, x -> x.state == Wire.CallState.Active);
            Thread.sleep(1000);
            send(with(new Wire.CallCommand(), k -> { k.id = c.id; k.act = Wire.CallAct.HangUp; }));
            await(Wire.Call.class, 20, x -> x.state == Wire.CallState.Ended);
            await(Wire.CallLog.class, 20, l -> l.entries.stream().anyMatch(e -> e.number.contains("5550199")));
        });
        feature("a call that ends while the Mac is out of reach", () -> {
            Thread.sleep(1500);
            adb("emu", "gsm", "call", "5550155");
            Wire.Call c = await(Wire.Call.class, 20, x -> x.state == Wire.CallState.Ringing && x.number.contains("5550155"));
            shell("input keyevent KEYCODE_CALL");
            await(Wire.Call.class, 20, x -> x.state == Wire.CallState.Active);
            in.clear();
            shell("svc wifi disable; svc data disable");
            // The phone needs a while to give the connection up.
            Thread.sleep(15000);
            adb("emu", "gsm", "cancel", "5550155");
            Thread.sleep(2000);
            shell("svc wifi enable; svc data enable");
            await(Wire.StreamStop.class, 60, s -> s.stream == 0);
            await(Wire.Call.class, 10, x -> x.id.equals(c.id) && x.state == Wire.CallState.Ended);
            // A Mac that shows it nevertheless gets an answer to its button.
            send(with(new Wire.CallCommand(), k -> { k.id = c.id; k.act = Wire.CallAct.HangUp; }));
            await(Wire.Call.class, 10, x -> x.id.equals(c.id) && x.state == Wire.CallState.Ended);
        });
        feature("declining a call with a text", () -> {
            Thread.sleep(1500);
            adb("emu", "gsm", "call", "5550144");
            Wire.Call c = await(Wire.Call.class, 20, x -> x.state == Wire.CallState.Ringing && x.number.contains("5550144"));
            Thread.sleep(1000);
            send(with(new Wire.CallCommand(), k -> { k.id = c.id; k.act = Wire.CallAct.Decline; k.declineText = "In a meeting"; }));
            await(Wire.Call.class, 20, x -> x.state == Wire.CallState.Missed || x.state == Wire.CallState.Ended);
            Thread.sleep(6000);
            System.out.println("  stored: " + shell("content query --uri content://sms --projection _id:type:address:body --sort '_id DESC'").trim().replace("\n", " | "));
            await(Wire.Sms.class, 20, x -> x.outgoing && x.body.equals("In a meeting"));
        });
        feature("dialling", () -> {
            Thread.sleep(1500);
            send(with(new Wire.Dial(), d -> d.number = "5550188"));
            Wire.Call c = await(Wire.Call.class, 20, x -> x.state == Wire.CallState.Active || x.state == Wire.CallState.Dialing);
            Thread.sleep(1500);
            send(with(new Wire.CallCommand(), k -> { k.id = c.id; k.act = Wire.CallAct.HangUp; }));
            await(Wire.Call.class, 20, x -> x.state == Wire.CallState.Ended);
        });
        feature("clipboard, both ways", () -> {
            byte[] text = "copied on the Mac".getBytes(StandardCharsets.UTF_8);
            mac.send(0, with(new Wire.ClipChanged(), c -> c.data = text));
            Thread.sleep(1500);
            // Only a real paste proves it: into the text field of another app, opened anew and empty.
            shell("am force-stop app.prop");
            stage(null);
            tap("field", 10);
            Thread.sleep(1500);
            shell("input keycombination KEYCODE_CTRL_LEFT KEYCODE_A");
            shell("input keyevent KEYCODE_PASTE");
            Thread.sleep(1500);
            if (!screen().contains("copied on the Mac")) throw new AssertionError("pasting gives something else");
        });
        feature("copied with the Copy button, arrives by itself", () -> {
            // Opened anew the field is empty; Android 12 and older have no command for Ctrl+A.
            shell("am force-stop app.prop");
            stage(null);
            tap("field", 10);
            Thread.sleep(1000);
            shell("input text typed%son%sthe%sphone");
            // A long press on the text brings up Android's own Cut, Copy, Paste.
            Matcher m = Pattern.compile("text=\"typed on the phone\"[^>]*?bounds=\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\"").matcher(screen());
            if (!m.find()) throw new AssertionError("typing did not work");
            int x = Integer.parseInt(m.group(1)) + 120, y = (Integer.parseInt(m.group(2)) + Integer.parseInt(m.group(4))) / 2;
            shell("input swipe " + x + " " + y + " " + x + " " + y + " 900");
            Thread.sleep(1000);
            shot("8-toolbar");
            in.clear();
            // Android 10 does not list that small window, so there it is pressed where it is: a line above the text.
            if (shell("getprop ro.build.version.sdk").trim().equals("29")) shell("input tap 240 " + (y - 120));
            else tap("Copy", 10);
            long t = System.nanoTime();
            await(Wire.ClipArrived.class, 10, c -> "typed on the phone".contains(new String(c.data, StandardCharsets.UTF_8)));
            System.out.println("  after " + (System.nanoTime() - t) / 1_000_000 + " ms");
        });
        if (Integer.parseInt(shell("getprop ro.build.version.sdk").trim()) < 33) System.out.println("SKIP copied with the keyboard: this Android has no command for Ctrl+C");
        else feature("copied with the keyboard, arrives by itself", () -> {
            // Soon enough that Android still shows the first one.
            Thread.sleep(2500);
            for (int i = 0; i < 5 && !screen().contains("text=\"another text\""); i++) {
                shell("input keycombination KEYCODE_CTRL_LEFT KEYCODE_A; input text another%stext");
                Thread.sleep(700);
            }
            shell("input keycombination KEYCODE_CTRL_LEFT KEYCODE_A");
            in.clear();
            shell("input keycombination KEYCODE_CTRL_LEFT KEYCODE_C");
            long t = System.nanoTime();
            Thread.sleep(1500);
            shot("9-bubble");
            await(Wire.ClipArrived.class, 20, c -> new String(c.data, StandardCharsets.UTF_8).equals("another text"));
            System.out.println("  within " + (System.nanoTime() - t) / 1_000_000 + " ms");
        });
        feature("files both ways", () -> {
            byte[] data = new byte[20_000_000];
            new Random(3).nextBytes(data);
            Path f = home.resolve("from-mac.bin");
            Files.write(f, data);
            long t = System.nanoTime();
            send(with(new Wire.SendFile(), s -> s.path = f.toString()));
            await(Wire.FileDone.class, 60, d -> !d.incoming && d.error == null);
            System.out.println("  20 MB to the phone in " + (System.nanoTime() - t) / 1_000_000 + " ms");
            String where = shell("find /sdcard/Download /sdcard/Android/data/" + APP + " -name 'from-mac*' 2>/dev/null").trim();
            shell("cp '" + where + "' /sdcard/Download/back.bin");
            send(with(new Wire.Fetch(), w -> w.path = "Download/back.bin"));
            Wire.FileDone d = await(Wire.FileDone.class, 60, x -> x.incoming);
            if (d.error != null || !Arrays.equals(Files.readAllBytes(Paths.get(d.path)), data)) throw new AssertionError("differs: " + d.error);
        });
        feature("browsing folders, no way out of them", () -> {
            send(with(new Wire.ListWanted(), l -> { l.request = 1; l.path = ""; }));
            Wire.Listing l = await(Wire.Listing.class, 10, x -> x.request == 1);
            if (l.entries.stream().noneMatch(e -> e.folder && e.name.equals("Download"))) throw new AssertionError(l.error);
            send(with(new Wire.ListWanted(), x -> { x.request = 2; x.path = "../../../data"; }));
            if (await(Wire.Listing.class, 10, x -> x.request == 2).error == null) throw new AssertionError("escaped");
        });
        feature("photos and thumbnails", () -> {
            shell("mkdir -p /sdcard/DCIM/Camera; screencap -p /sdcard/DCIM/Camera/one.png");
            shell("content call --uri content://media --method scan_file --arg /storage/emulated/0/DCIM/Camera/one.png");
            Thread.sleep(2000);
            send(with(new Wire.ListWanted(), l -> { l.request = 3; l.path = "photos:"; }));
            Wire.Listing l = await(Wire.Listing.class, 10, x -> x.request == 3);
            Wire.Entry e = l.entries.stream().filter(x -> x.name.endsWith("one.png")).findFirst().orElseThrow();
            send(with(new Wire.ThumbnailWanted(), t -> { t.request = 4; t.path = e.name; t.pixels = 256; }));
            if (await(Wire.Thumbnail.class, 10, x -> x.request == 4).jpeg.length < 500) throw new AssertionError("empty");
        });
        feature("find my phone", () -> {
            send(with(new Wire.Ring(), r -> r.on = true));
            Thread.sleep(1500);
            String playing = shell("dumpsys audio");
            if (!playing.contains("USAGE_ALARM")) throw new AssertionError("silent");
            shot("4-ringing");
            send(new Wire.Ring());
        });
        feature("do not disturb", () -> {
            send(with(new Wire.Settings(), s -> s.doNotDisturb = true));
            await(Wire.Status.class, 10, s -> s.doNotDisturb);
            send(with(new Wire.Settings(), s -> s.doNotDisturb = false));
            await(Wire.Status.class, 10, s -> !s.doNotDisturb);
        });
        shell("setprop log.tag.AnyPhone DEBUG");
        feature("the question for the screen survives Home", () -> {
            // Home and the question start in the same moment; either may win.
            int again = 0;
            for (int i = 0; i < 8; i++) {
                shell("am start -W -a android.settings.SETTINGS; logcat -b main -c; input keyevent KEYCODE_HOME");
                send(with(new Wire.MirrorStart(), m -> { m.width = 1280; m.height = 1280; m.fps = 60; }));
                Thread.sleep(2500);
                Pattern asks = Pattern.compile("text=\"(?i:start now|start|share screen|start recording|next|cancel)\"");
                boolean there = false;
                for (int n = 0; n < 4 && !there; n++) there = asks.matcher(screen()).find();
                if (shell("logcat -d -s AnyPhone").contains("opens Show this screen on your Mac? again")) again++;
                if (!there) throw new AssertionError("no question at try " + (i + 1));
                shell("input keyevent KEYCODE_BACK");
                Thread.sleep(800);
                if (asks.matcher(screen()).find()) throw new AssertionError("asked twice at try " + (i + 1));
            }
            System.out.println("  8 of 8 asked, " + again + " of them brought back");
        });
        feature("mirroring", () -> {
            shell("input keyevent KEYCODE_HOME");
            send(with(new Wire.MirrorStart(), m -> { m.width = 1280; m.height = 1280; m.fps = 60; m.sound = true; }));
            Thread.sleep(2500);
            shot("5-consent");
            tap("(?i)start now|start|share screen|start recording", 15);
            Wire.StreamInfo i = await(Wire.StreamInfo.class, 15, x -> x.stream == 1);
            await(int[].class, 10, u -> u[0] == 1 && u[1] == Engine.SETUP);
            await(int[].class, 10, u -> u[0] == 1 && u[1] == Engine.KEY && u[2] > 1000);
            System.out.println("  picture " + i.width + " x " + i.height);
        });
        feature("sound of the mirrored phone", () -> {
            stage("play");
            await(int[].class, 15, u -> u[0] == 2 && u[1] == Engine.SOUND && u[3] > 2000);
        });
        feature("delay of a tap on the mirrored phone", () -> {
            stage(null);
            long[] ms = tapDelays(1, 20000, 9);
            System.out.println("  tap to picture, software encoder: median " + ms[4] + " ms, worst " + ms[8] + " ms");
        });
        feature("mouse and keys on the mirrored phone", () -> {
            shell("am start -W -a android.settings.SETTINGS");
            Thread.sleep(1500);
            String before = shell("uiautomator dump /sdcard/ui.xml >/dev/null; md5sum < /sdcard/ui.xml");
            for (int y = 50000; y >= 15000; y -= 2500) {
                int at = y;
                send(with(new Wire.Pointer(), p -> { p.stream = 1; p.x = 32000; p.y = at; p.phase = at == 50000 ? Wire.PointerPhase.Down : Wire.PointerPhase.Move; }));
                Thread.sleep(16);
            }
            send(with(new Wire.Pointer(), p -> { p.stream = 1; p.x = 32000; p.y = 15000; p.phase = Wire.PointerPhase.Up; }));
            Thread.sleep(1500);
            if (before.equals(shell("uiautomator dump /sdcard/ui.xml >/dev/null; md5sum < /sdcard/ui.xml"))) throw new AssertionError("nothing scrolled");
            shot("6-scrolled");
            send(with(new Wire.Key(), k -> { k.usage = 0xF002; k.down = true; }));
            Thread.sleep(1500);
            if (!shell("dumpsys window | grep mCurrentFocus").toLowerCase().contains("launcher")) throw new AssertionError("not at home");
        });
        feature("stopping the mirror", () -> {
            send(with(new Wire.StreamStop(), s -> s.stream = 1));
            await(Wire.StreamStop.class, 10, s -> s.stream == 1);
        });
        feature("Android's sharing sign ends with the window", () -> {
            long end = System.currentTimeMillis() + 5_000;
            while (shell("dumpsys media_projection").contains(APP)) {
                if (System.currentTimeMillis() > end) throw new AssertionError("still shared: " + shell("dumpsys media_projection"));
                Thread.sleep(200);
            }
        });
        feature("phone as camera", () -> {
            send(with(new Wire.CameraStart(), c -> { c.width = 1280; c.height = 720; c.fps = 30; }));
            await(Wire.StreamInfo.class, 20, x -> x.stream == 3);
            await(int[].class, 15, u -> u[0] == 3 && u[1] == Engine.KEY);
            send(with(new Wire.StreamStop(), s -> s.stream = 3));
        });
        feature("phone as microphone", () -> {
            send(new Wire.MicStart());
            await(int[].class, 20, u -> u[0] == 4 && u[1] == Engine.SOUND && u[2] == 960);
            send(with(new Wire.StreamStop(), s -> s.stream = 4));
        });
        if (Files.exists(RADIO)) feature("a call through the Mac's own headset", () -> {
            try (Radio r = new Radio(engine, home.resolve("headset"))) {
                String address = new String(r.next('R', 15), StandardCharsets.UTF_8);
                if (Integer.parseInt(shell("getprop ro.build.version.sdk").trim()) >= 31) shell("pm grant " + APP + " android.permission.BLUETOOTH_CONNECT");
                shell("cmd bluetooth_manager enable; am start -W -n " + APP + "/.MainActivity");
                Thread.sleep(3000);
                r.say('C', 1);
                send(with(new Wire.Headset(), h -> h.address = address));
                byte[] ours = r.next('N', 30);
                Wire.Headset theirs = await(Wire.Headset.class, 15, h -> h.number != null || h.problem != null);
                if (theirs.problem != null) throw new AssertionError(theirs.problem);
                if (theirs.number != ByteBuffer.wrap(ours).order(ByteOrder.LITTLE_ENDIAN).getInt()) throw new AssertionError("the numbers differ");
                r.say('Y', 1);
                shot("19-headset");
                tap("(?i)pair", 15);
                r.next('B', 20);
                r.say('C', 0);
                Thread.sleep(2000);

                adb("emu", "gsm", "call", "5550177");
                Wire.Call c = await(Wire.Call.class, 20, x -> x.state == Wire.CallState.Ringing && x.number.contains("5550177"));
                r.say('W', 1);
                Thread.sleep(3000);
                long t = System.nanoTime();
                r.say('W', 3);
                boolean wide = r.next('V', 15)[0] == 1;
                System.out.println("  answered on the Mac, voices there after " + (System.nanoTime() - t) / 1_000_000 + " ms, " + (wide ? "HD voice" : "plain voice"));
                await(Wire.Call.class, 10, x -> x.state == Wire.CallState.Active);
                // Back to the phone and to the Mac once more, in the same call.
                r.say('W', 1);
                r.next('X', 10);
                r.say('W', 2);
                r.next('V', 15);
                // Emulated phones send voices only with bluetooth.hfp.software_datapath.enabled set.
                try {
                    System.out.println("  first piece of sound: " + r.next('S', 3).length + " bytes");
                } catch (AssertionError e) {
                    System.out.println("  no sound over the emulated radio");
                }
                send(with(new Wire.CallCommand(), k -> { k.id = c.id; k.act = Wire.CallAct.HangUp; }));
                await(Wire.Call.class, 20, x -> x.state == Wire.CallState.Ended);
                r.next('X', 10);
                r.say('W', 0);
                Thread.sleep(1500);
            }
        });
        newer();
        feature("Disconnect holds until somebody chooses Connect", () -> {
            shell("am start -W -f 0x10008000 -n " + APP + "/.MainActivity");
            tap("Disconnect", 10);
            await(Wire.Device.class, 10, d -> d.link == Wire.LinkState.Parted);
            Thread.sleep(2000);
            if (in.stream().anyMatch(o -> o instanceof Wire.Device && ((Wire.Device) o).link == Wire.LinkState.Connected)) throw new AssertionError("it came back by itself");
            shot("20-disconnected");
            tap("Add a Mac", 10);
            tap("Enter code", 10);
            for (int i = 0; !screen().contains("Scan instead"); i++) if (i == 5) throw new AssertionError("Enter code did nothing");
            // The first closes the keyboard, where there is one.
            if (shell("dumpsys input_method").contains("mInputShown=true")) shell("input keyevent BACK; sleep 1");
            shell("input keyevent BACK");
            tap("Scan code", 10);
            shell("sleep 1; input keyevent BACK; sleep 1");
            tap("Cancel", 10);
            tap("Connect", 10);
            await(Wire.Device.class, 10, d -> d.link == Wire.LinkState.Connected);
            mac.send(0, with(new Wire.Part(), p -> p.on = true));
            tap("Connect", 10);
            await(Wire.Device.class, 10, d -> d.link == Wire.LinkState.Connected);
        });
        feature("no notice while no Mac is connected", () -> {
            String notice = "dumpsys notification --noredact | grep -c 'NotificationRecord.*pkg=" + APP + ".* id=1 '";
            for (int i = 0; shell(notice).trim().equals("0"); i++) {
                if (i == 20) throw new AssertionError("no notice while connected");
                Thread.sleep(500);
            }
            String pid = shell("pidof " + APP).trim();
            shell("input keyevent HOME");
            shell("svc wifi disable; svc data disable");
            Thread.sleep(15_000);
            if (!shell(notice).trim().equals("0")) throw new AssertionError("the notice is still there");
            shell("input keyevent SLEEP");
            // Android ends idle services a minute after an app has left the screen.
            Thread.sleep(100_000);
            if (!shell("pidof " + APP).trim().equals(pid)) throw new AssertionError("Android ended the app");
            in.clear();
            // An emulated phone cannot be called from the Mac, but comes back by itself.
            shell("svc wifi enable; svc data enable");
            await(Wire.StreamStop.class, 60, x -> x.stream == 0);
            Thread.sleep(3000);
            if (shell(notice).trim().equals("0")) throw new AssertionError("the notice did not come back");
            if (!shell("dumpsys activity services " + APP + "/.LinkService").contains("isForeground=true")) throw new AssertionError("not in the foreground");
            shell("input keyevent WAKEUP; wm dismiss-keyguard");
            // Android gives a service that returned from the background less, unless something else speaks for the app.
            send(with(new Wire.CameraStart(), c -> { c.width = 1280; c.height = 720; c.fps = 30; }));
            await(int[].class, 20, u -> u[0] == 3 && u[1] == Engine.KEY);
            send(with(new Wire.StreamStop(), x -> x.stream = 3));
            send(new Wire.MicStart());
            await(int[].class, 20, u -> u[0] == 4 && u[1] == Engine.SOUND);
            send(with(new Wire.StreamStop(), x -> x.stream = 4));
        });
        feature("reconnecting after the phone's Wi-Fi drops", () -> {
            shell("svc wifi disable; svc data disable");
            Thread.sleep(3000);
            long t = System.nanoTime();
            shell("svc wifi enable; svc data enable");
            send(with(new Wire.Settings(), s -> s.torch = false));
            await(Wire.Status.class, 60, s -> true);
            System.out.println("  back after " + (System.nanoTime() - t) / 1_000_000 + " ms, including the phone's own Wi-Fi start");
        });
        extras();
        feature("still running, nothing crashed", () -> {
            String log = adb("logcat", "-d", "-b", "crash");
            if (log.contains(APP)) throw new AssertionError(log.lines().filter(l -> l.contains("AndroidRuntime")).limit(12).reduce("", (x, y) -> x + "\n    " + y));
            if (shell("pidof " + APP).isBlank()) throw new AssertionError("the app is gone");
        });
        shell("am start -W -n " + APP + "/.MainActivity");
        Thread.sleep(1000);
        shot("7-end");
        String own = adb("logcat", "-d", "-s", "AnyPhone");
        System.out.println("--- the app's own log ---\n" + own);
    }
}
