// android/src/app/anyphone/Panes.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.KeyEvent;
import java.io.IOException;

/**
 * What the Mac shows as windows: the phone's own screen, and apps running on extra screens that
 * exist only for the Mac and work while the phone is locked.
 */
@SuppressLint({"PrivateApi", "MissingPermission", "BlockedPrivateApi"})
final class Panes implements DisplayManager.DisplayListener {
    /** Streams of app windows start here. */
    static final int FIRST = 16;
    // Flags of DisplayManager the public SDK does not list, with the version that added them.
    private static final int TOUCH = 1 << 6, ROTATES = 1 << 7, ENDS_WITH_SCREEN = 1 << 8,
            TRUSTED = 1 << 10, OWN_GROUP = 1 << 11, UNLOCKED = 1 << 12, NO_TOUCH_FEEDBACK = 1 << 13, OWN_FOCUS = 1 << 14;
    private static final int KEYBOARD_HIDDEN = 2;

    private static final class Pane {
        Wire.MirrorStart wanted;
        VirtualDisplay display;
        VideoEncoder encoder;
        Point size;
    }

    private final Context context;
    private final Helper out;
    private final Input input;
    private final DisplayManager displays;
    private final SparseArray<Pane> open = new SparseArray<>();
    private volatile PhoneSound sound;

    Panes(Context context, Helper out, Input input) {
        this.context = context;
        this.out = out;
        this.input = input;
        displays = context.getSystemService(DisplayManager.class);
        displays.registerDisplayListener(this, null);
    }

    /** Before Android 14 the shell user may not copy the screen this way; the app then does it itself. */
    boolean isPossible() {
        return Build.VERSION.SDK_INT >= 34;
    }

    int display(int stream) {
        if (stream == Mirror.VIDEO) return Display.DEFAULT_DISPLAY;
        Pane p = open.get(stream);
        return p == null ? -1 : p.display.getDisplay().getDisplayId();
    }

    Point size(int stream) {
        Pane p = open.get(stream);
        return stream == Mirror.VIDEO || p == null ? screen() : p.size;
    }

    private Point screen() {
        Point p = new Point();
        displays.getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p);
        return p;
    }

    /** Also called for an open one, to give it another size. */
    void open(Wire.MirrorStart m) {
        Pane p = open.get(m.stream);
        if (p == null) p = new Pane();
        p.wanted = m;
        try {
            if (m.stream == Mirror.VIDEO) {
                // Nothing is drawn while the screen is off.
                input.press(KeyEvent.KEYCODE_WAKEUP, 0, Display.DEFAULT_DISPLAY);
                p.size = screen();
            } else {
                p.size = new Point(m.width, m.height);
            }
            open.put(m.stream, p);
            start(p);
            if (m.stream == Mirror.VIDEO && m.sound && sound == null) startSound();
        } catch (IOException | RuntimeException e) {
            Log.w(LinkService.TAG, "window", e);
            close(m.stream);
            Wire.Problem x = new Wire.Problem();
            x.text = "This phone did not open the window. " + (e.getMessage() == null ? "" : e.getMessage());
            out.tell(x);
        }
    }

    private void start(Pane p) throws IOException {
        Wire.MirrorStart m = p.wanted;
        boolean own = m.stream != Mirror.VIDEO;
        int most = Math.max(m.width, m.height), big = Math.max(p.size.x, p.size.y);
        double f = own || most <= 0 ? 1 : Math.min(1.0, most / (double) big);
        VideoEncoder before = p.encoder;
        VideoEncoder next = new VideoEncoder(out, m.stream, m.codec, (int) (p.size.x * f), (int) (p.size.y * f),
                Math.min(120, Math.max(15, m.fps)), true);
        p.encoder = next;
        // The encoder may need another size than asked for; an app's screen then takes that.
        if (own) p.size = new Point(next.width, next.height);
        describe(p);
        int dpi = m.dpi > 0 ? m.dpi : context.getResources().getDisplayMetrics().densityDpi;
        if (p.display == null) {
            p.display = own ? appScreen(next, dpi) : displays.createVirtualDisplay("AnyPhone", next.width, next.height,
                    dpi, next.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR);
            if (own) launch(m.app, p.display.getDisplay().getDisplayId());
        } else {
            p.display.resize(next.width, next.height, dpi);
            p.display.setSurface(next.surface);
        }
        if (before != null) before.stop();
    }

    private VirtualDisplay appScreen(VideoEncoder e, int dpi) {
        int basic = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY | TOUCH | ROTATES | ENDS_WITH_SCREEN;
        int full = basic | TRUSTED | OWN_GROUP | UNLOCKED | NO_TOUCH_FEEDBACK | OWN_FOCUS;
        VirtualDisplay d;
        try {
            d = displays.createVirtualDisplay("AnyPhone app", e.width, e.height, dpi, e.surface, full);
        } catch (SecurityException noLongerAllowed) {
            // Newer Android versions take the right to unlocked screens away from the shell user.
            Log.w(LinkService.TAG, "plain app screen", noLongerAllowed);
            d = displays.createVirtualDisplay("AnyPhone app", e.width, e.height, dpi, e.surface, basic);
        }
        hideKeyboard(d.getDisplay().getDisplayId());
        return d;
    }

    /** The Mac has a keyboard; without this, the phone's would open on the phone. */
    private static void hideKeyboard(int display) {
        try {
            Object windows = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
            Shell.call(windows, "setDisplayImePolicy", new Class<?>[] {int.class, int.class}, display, KEYBOARD_HIDDEN);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(LinkService.TAG, "keyboard", e);
        }
    }

    private void launch(String app, int display) throws IOException {
        Intent i = context.getPackageManager().getLaunchIntentForPackage(app);
        if (i == null) throw new IOException("The app is gone.");
        ComponentName c = i.getComponent();
        new ProcessBuilder("cmd", "activity", "start-activity", "--display", "" + display,
                "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER, "-f", "0x10000000",
                "-n", c.flattenToShortString()).redirectErrorStream(true).redirectOutput(new java.io.File("/dev/null")).start();
    }

    private void describe(Pane p) {
        Wire.StreamInfo i = new Wire.StreamInfo();
        i.stream = p.wanted.stream;
        i.width = p.encoder.width;
        i.height = p.encoder.height;
        i.codec = p.wanted.codec;
        out.tell(i);
    }

    private void startSound() {
        PhoneSound s = new PhoneSound(context);
        sound = s;
        Mic.pump(out, s, Mirror.SOUND, 48000 / 100 * 4, () -> sound == s);
    }

    void keyPicture(int stream, boolean linkIsSlow) {
        Pane p = open.get(stream);
        if (p != null) p.encoder.keyPicture(linkIsSlow);
    }

    void close(int stream) {
        Pane p = open.get(stream);
        open.remove(stream);
        if (stream == Mirror.VIDEO && sound != null) {
            sound.close();
            sound = null;
        }
        if (p == null) return;
        if (p.display != null) p.display.release();
        if (p.encoder != null) p.encoder.stop();
        Wire.StreamStop s = new Wire.StreamStop();
        s.stream = stream;
        out.tell(s);
    }

    void closeAll() {
        while (open.size() > 0) close(open.keyAt(0));
    }

    @Override public void onDisplayChanged(int id) {
        Pane p = open.get(Mirror.VIDEO);
        if (id != Display.DEFAULT_DISPLAY || p == null || screen().equals(p.size)) return;
        p.size = screen();
        try {
            start(p);
        } catch (IOException e) {
            Log.w(LinkService.TAG, "turned", e);
            close(Mirror.VIDEO);
        }
    }

    @Override public void onDisplayAdded(int id) {}

    @Override public void onDisplayRemoved(int id) {}
}
