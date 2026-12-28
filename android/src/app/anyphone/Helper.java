// android/src/app/anyphone/Helper.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import java.io.File;
import java.io.IOException;

/**
 * Does what Android allows its {@code shell} user but no app: carry the sound of a phone call, show
 * apps on screens of their own, and press keys without a detour. Started over a cable; ends when AnyPhone is updated or removed.
 */
public final class Helper implements Pipe.Listener, VideoEncoder.Out {
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final String app;
    private final CallSound calls;
    private final Input input;
    private final Panes panes;
    private final ShellClips clips;
    private volatile Pipe pipe;
    private int tries;
    /** The user just did the setup, which also takes back an earlier Turn off. */
    private boolean wasSetUp;

    public static void main(String[] args) {
        Looper.prepareMainLooper();
        try {
            new Helper(args.length > 0 && args[0].equals("all")).connect();
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.e(LinkService.TAG, "helper", e);
            System.exit(1);
        }
        Looper.loop();
    }

    private Helper(boolean wasSetUp) throws ReflectiveOperationException {
        this.wasSetUp = wasSetUp;
        context = Shell.context();
        app = System.getenv("CLASSPATH");
        calls = new CallSound(context, this);
        input = new Input(context);
        panes = new Panes(context, this, input);
        clips = new ShellClips(context, main, this);
    }

    private void connect() {
        // An update puts the app somewhere else; the Mac then starts the new helper.
        if (app == null || !new File(app).exists() || tries++ > 60) System.exit(0);
        try {
            ParcelFileDescriptor[] pair = ParcelFileDescriptor.createReliableSocketPair();
            Bundle how = new Bundle();
            how.putBoolean(HelperProvider.SETUP, wasSetUp);
            how.putParcelable(HelperProvider.LINK, pair[1]);
            Bundle taken = Shell.callProvider(HelperProvider.AUTHORITY, HelperProvider.LINK, how);
            pair[1].close();
            if (taken != null) {
                wasSetUp = false;
                tries = 0;
                ParcelFileDescriptor f = pair[0];
                pipe = new Pipe("app", new ParcelFileDescriptor.AutoCloseInputStream(f),
                        new ParcelFileDescriptor.AutoCloseOutputStream(f.dup()), this, () -> close(f));
                hello();
                return;
            }
            pair[0].close();
        } catch (ReflectiveOperationException | RuntimeException | IOException e) {
            Log.w(LinkService.TAG, "helper waits for the app", e);
        }
        main.postDelayed(this::connect, 2000);
    }

    private static void close(ParcelFileDescriptor f) {
        try {
            f.close();
        } catch (IOException alreadyClosed) {
            // Nothing left to do.
        }
    }

    private void hello() {
        Wire.HelperReady r = new Wire.HelperReady();
        r.calls = calls.isPossible();
        r.panes = panes.isPossible();
        tell(r);
        main.post(clips::start);
    }

    void tell(Wire.Record r) {
        Pipe p = pipe;
        if (p != null) p.send(Pipe.EVERYONE, r);
    }

    @Override public void live(int stream, int kind, byte[] data, int from, int length) {
        Pipe p = pipe;
        if (p != null) p.sendLive(Pipe.EVERYONE, stream, kind, data, from, length);
    }

    @Override public void onLive(int device, int stream, int kind, byte[] data) {
        if (stream == CallSound.TO_CALL) calls.say(data);
    }

    @Override public void onRecord(int device, Wire.Record r) {
        main.post(() -> {
            try {
                handle(r);
            } catch (RuntimeException e) {
                // One feature a maker changed must not take the others down.
                Log.w(LinkService.TAG, r.getClass().getSimpleName(), e);
            }
        });
    }

    private void handle(Wire.Record r) {
        if (r instanceof Wire.CallCommand) calls.act(((Wire.CallCommand) r).act);
        else if (r instanceof Wire.MirrorStart) panes.open((Wire.MirrorStart) r);
        else if (r instanceof Wire.Forget) System.exit(0);
        else if (r instanceof Wire.StreamStop) panes.close(((Wire.StreamStop) r).stream);
        else if (r instanceof Wire.KeyPictureWanted) panes.keyPicture(((Wire.KeyPictureWanted) r).stream, true);
        else if (r instanceof Wire.KeyframeWanted) panes.keyPicture(((Wire.KeyframeWanted) r).stream, false);
        else input.act(r, panes, clips);
    }

    @Override public void onStopped() {
        pipe = null;
        main.post(() -> {
            calls.act(Wire.CallAct.SpeakOnPhone);
            panes.closeAll();
            connect();
        });
    }
}
