// android/src/app/anyphone/Mirror.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.util.Log;
import android.view.Display;
import java.io.IOException;

/**
 * Shows this screen on the Mac without the {@link Helper}. Android asks the user first. The answer
 * is kept while the Mac's window is closed, so that opening it again is instant; it ends when the
 * phone is locked, or with the button in the status bar.
 */
final class Mirror extends MediaProjection.Callback implements DisplayManager.DisplayListener {
    static final int VIDEO = 1, SOUND = 2;
    private final LinkService link;
    private final DisplayManager displays;
    private Wire.MirrorStart wanted;
    private MediaProjection projection;
    private VirtualDisplay display;
    private VideoEncoder encoder;
    private Point size;
    private volatile boolean sound;

    Mirror(LinkService link) {
        this.link = link;
        displays = link.getSystemService(DisplayManager.class);
    }

    VideoEncoder encoder() {
        return encoder;
    }

    void ask(Wire.MirrorStart m) {
        wanted = m;
        if (projection != null) {
            try {
                if (encoder == null) {
                    startEncoder();
                    if (wanted.sound) startSound();
                } else {
                    describe();
                    encoder.keyPicture(false);
                }
            } catch (IOException | RuntimeException e) {
                Log.w(LinkService.TAG, "mirror", e);
                end();
            }
            return;
        }
        link.ask(new Intent(link, LiveActivity.class).putExtra(LiveActivity.WHAT, LiveActivity.SCREEN),
                "Show this screen on your Mac?", "Tap, then choose Start");
    }

    /** The user agreed. */
    void begin(int result, Intent data) {
        if (wanted == null || projection != null) return;
        try {
            link.setLive(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, true);
            projection = link.getSystemService(MediaProjectionManager.class).getMediaProjection(result, data);
            projection.registerCallback(this, link.main);
            startEncoder();
            displays.registerDisplayListener(this, link.main);
            if (wanted.sound) startSound();
        } catch (IOException | RuntimeException e) {
            Log.w(LinkService.TAG, "mirror", e);
            end();
        }
    }

    private Point screen() {
        Point p = new Point();
        displays.getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p);
        return p;
    }

    private void startEncoder() throws IOException {
        size = screen();
        int most = Math.max(wanted.width, wanted.height);
        double f = most <= 0 ? 1 : Math.min(1.0, most / (double) Math.max(size.x, size.y));
        int fps = Math.min(120, Math.max(15, wanted.fps));
        VideoEncoder next = new VideoEncoder(link, VIDEO, wanted.codec, (int) (size.x * f), (int) (size.y * f), fps, true);
        VideoEncoder before = encoder;
        encoder = next;
        describe();
        int dpi = link.getResources().getDisplayMetrics().densityDpi;
        if (display == null) {
            display = projection.createVirtualDisplay("AnyPhone", next.width, next.height, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, next.surface, null, link.main);
        } else {
            // Android 14 allows one display per consent, so it is changed, not replaced.
            display.resize(next.width, next.height, dpi);
            display.setSurface(next.surface);
        }
        if (before != null) before.stop();
    }

    private void describe() {
        Wire.StreamInfo i = new Wire.StreamInfo();
        i.stream = VIDEO;
        i.width = encoder.width;
        i.height = encoder.height;
        i.codec = wanted.codec;
        link.tell(i);
    }

    @Override public void onDisplayChanged(int id) {
        if (id != Display.DEFAULT_DISPLAY || encoder == null || screen().equals(size)) return;
        try {
            startEncoder();
        } catch (IOException e) {
            Log.w(LinkService.TAG, "turned", e);
            end();
        }
    }

    @Override public void onDisplayAdded(int id) {}

    @Override public void onDisplayRemoved(int id) {}

    /** What apps play. Apps can forbid it, and calls are never included. */
    @SuppressLint("MissingPermission")
    private void startSound() {
        if (link.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
        AudioFormat f = new AudioFormat.Builder()
                .setSampleRate(48000)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        AudioPlaybackCaptureConfiguration what = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build();
        sound = true;
        Mic.pump(link, () -> new AudioRecord.Builder().setAudioFormat(f).setAudioPlaybackCaptureConfig(what).build(), SOUND, 48000 / 100 * 4, () -> sound);
    }

    /** Stopped from Android's side: the status bar button, or the screen lock. */
    @Override public void onStop() {
        end();
    }

    /** The Mac closed its window. Nothing is recorded any more; only the user's answer is kept. */
    void stop() {
        sound = false;
        if (encoder == null) return;
        if (display != null) display.setSurface(null);
        encoder.stop();
        encoder = null;
        Wire.StreamStop s = new Wire.StreamStop();
        s.stream = VIDEO;
        link.tell(s);
    }

    /** Gives the user's answer back as well. */
    void end() {
        stop();
        MediaProjection p = projection;
        if (p == null) return;
        projection = null;
        displays.unregisterDisplayListener(this);
        if (display != null) display.release();
        display = null;
        p.unregisterCallback(this);
        p.stop();
        link.setLive(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, false);
    }
}
