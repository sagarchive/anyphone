// android/src/app/anyphone/Mic.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import java.util.function.BooleanSupplier;

/** The phone's microphone for the Mac: plain samples, because encoding would only add delay. */
final class Mic {
    static final int SOUND = 4;
    private static final int TRIES = 10;
    private final LinkService link;
    private int rate = 48000;
    private volatile boolean on;

    Mic(LinkService link) {
        this.link = link;
    }

    void start(Wire.MicStart m) {
        if (on) return;
        rate = m.sampleRate == 0 ? 48000 : m.sampleRate;
        link.main.post(() -> link.ask(
                new Intent(link, LiveActivity.class).putExtra(LiveActivity.WHAT, LiveActivity.MIC),
                "Use this phone as a microphone?", "Tap to allow your Mac to listen"));
    }

    @SuppressLint("MissingPermission")
    void begin() {
        if (on) return;
        link.setLive(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, true);
        int smallest = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        on = true;
        pump(link, () -> new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(smallest, rate / 10)), SOUND, rate / 100 * 2, () -> on);
    }

    void stop() {
        if (!on) return;
        on = false;
        link.main.post(() -> link.setLive(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, false));
    }

    /** Something to listen to, made again whenever Android's audio service loses it. */
    interface Source {
        AudioRecord open();
    }

    /** Sends {@code piece} bytes, 10 ms, at a time. */
    /** Pieces of complete silence that are still sent, so that a sound fades out as it was made. */
    private static final int ENOUGH = 20;

    static void pump(VideoEncoder.Out out, Source source, int stream, int piece, BooleanSupplier on) {
        new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            byte[] b = new byte[piece], silence = new byte[piece];
            int quiet = 0;
            for (int failed = 0; on.getAsBoolean() && failed < TRIES; failed++) {
                if (failed > 0) SystemClock.sleep(200L * failed);
                AudioRecord r = null;
                try {
                    r = source.open();
                    r.startRecording();
                    for (int n; on.getAsBoolean(); ) {
                        if ((n = r.read(b, 0, b.length)) < 0) throw new IllegalStateException("read " + n);
                        if (n == 0) continue;
                        failed = 0;
                        // Nothing plays most of the time. Sending that would keep the radio awake for good.
                        quiet = java.util.Arrays.equals(b, silence) ? quiet + 1 : 0;
                        if (quiet > ENOUGH) continue;
                        out.live(stream, Engine.SOUND, b, 0, n);
                    }
                } catch (IllegalStateException | UnsupportedOperationException | SecurityException e) {
                    Log.w(LinkService.TAG, "sound " + stream + ", try " + (failed + 1), e);
                }
                if (r != null) r.release();
            }
        }, "sound").start();
    }
}
