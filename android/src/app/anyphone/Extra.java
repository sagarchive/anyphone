// android/src/app/anyphone/Extra.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import java.io.IOException;

/** This app's end of the {@link Helper}: hands it what only it can do, and passes on what it says. */
final class Extra implements Pipe.Listener {
    private final LinkService link;
    private volatile Pipe pipe;
    private volatile Wire.HelperReady ready;

    Extra(LinkService link) {
        this.link = link;
    }

    private SharedPreferences settings() {
        return link.getSharedPreferences("extra", Context.MODE_PRIVATE);
    }

    /** The user can end all this on the phone, whatever a Mac would like. */
    boolean isAllowed() {
        return settings().getBoolean("allowed", true);
    }

    void allow(boolean yes) {
        settings().edit().putBoolean("allowed", yes).apply();
        if (!yes) {
            pass(new Wire.Forget());
        }
        tell();
    }

    void attach(ParcelFileDescriptor f) throws IOException {
        Pipe before = pipe;
        pipe = new Pipe("helper", new ParcelFileDescriptor.AutoCloseInputStream(f),
                new ParcelFileDescriptor.AutoCloseOutputStream(f.dup()), this, () -> close(f));
        if (before != null) before.stop();
    }

    private static void close(ParcelFileDescriptor f) {
        try {
            f.close();
        } catch (IOException alreadyClosed) {
            // Nothing left to do.
        }
    }

    boolean isOn() {
        return pipe != null && ready != null;
    }

    boolean carriesCalls() {
        Wire.HelperReady r = ready;
        return isOn() && r != null && r.calls;
    }

    boolean carriesScreens() {
        Wire.HelperReady r = ready;
        return isOn() && r != null && r.panes;
    }

    /** False: there is no helper, so the app has to manage by itself. */
    boolean pass(Wire.Record r) {
        Pipe p = pipe;
        if (p == null || ready == null) return false;
        p.send(Pipe.EVERYONE, r);
        return true;
    }

    /** The Mac's voice during a call. */
    void live(int stream, int kind, byte[] data) {
        Pipe p = pipe;
        if (p != null) p.sendLive(Pipe.EVERYONE, stream, kind, data, 0, data.length);
    }

    private boolean isTrusted() {
        return link.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    /** What the Mac may offer. */
    void tell() {
        Wire.Extras e = new Wire.Extras();
        e.running = isOn();
        e.trusted = isTrusted() && isAllowed();
        e.calls = carriesCalls();
        e.panes = carriesScreens();
        e.android = Build.VERSION.SDK_INT;
        e.apk = link.getPackageCodePath();
        link.tell(e);
    }

    @Override public void onLive(int device, int stream, int kind, byte[] data) {
        link.live(stream, kind, data, 0, data.length);
    }

    @Override public void onRecord(int device, Wire.Record r) {
        if (r instanceof Wire.HelperReady) {
            ready = (Wire.HelperReady) r;
            link.work.post(this::tell);
        } else if (r instanceof Wire.ClipChanged) {
            Wire.ClipChanged c = (Wire.ClipChanged) r;
            if (c.format == Clips.TEXT) link.local(c);
            else link.main.post(TouchService::pictureCopied);
        } else if (r instanceof Wire.CallSound) {
            link.work.post(() -> link.calls.sound((Wire.CallSound) r));
        } else {
            if (r instanceof Wire.StreamInfo || r instanceof Wire.StreamStop) link.main.post(() -> link.watched(r));
            link.tell(r);
        }
    }

    @Override public void onStopped() {
        pipe = null;
        ready = null;
        link.main.post(() -> link.watched(null));
        link.work.post(() -> {
            link.calls.sound(new Wire.CallSound());
            tell();
        });
    }
}
