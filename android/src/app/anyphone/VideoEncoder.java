// android/src/app/anyphone/VideoEncoder.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/** The phone's hardware encoder, set for delay rather than file size. */
final class VideoEncoder extends MediaCodec.Callback {
    private static final int LEAST = 600_000;
    private static final long CALM = 3000;
    /** Where the pictures go. */
    interface Out {
        void live(int stream, int kind, byte[] data, int from, int length);
    }

    private final Out out;
    private final int stream, best;
    // Pictures must not wait behind the phone's background work.
    private final HandlerThread thread = new HandlerThread("encoder", Process.THREAD_PRIORITY_URGENT_DISPLAY);
    private final MediaCodec codec;
    private final Surface input;
    /** Where to put the pictures. */
    final Surface surface;
    private final Painter painter;
    private final Pace pace;
    private Handler handler;
    private final Runnable paint = this::paint;
    final int width, height;
    private int rate;
    private long lastTrouble, lastRaise;
    private byte[] buffer = new byte[256 * 1024];
    private volatile boolean stopped;
    /** Says when each picture leaves, after {@code setprop log.tag.AnyPhone DEBUG}. */
    private final boolean measured = Log.isLoggable(LinkService.TAG, Log.DEBUG);

    /**
     * Fits {@code width} x {@code height} into what this phone's encoder accepts. {@code paced} is for
     * screens, which change at any speed or not at all; a camera keeps its own time.
     */
    VideoEncoder(Out out, int stream, Wire.Codec wanted, int width, int height, int fps, boolean paced) throws IOException {
        int pacedFps = paced ? fps : 0;
        this.out = out;
        this.stream = stream;
        String type = wanted == Wire.Codec.H265 ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        codec = MediaCodec.createEncoderByType(type);
        MediaCodecInfo.VideoCapabilities can = codec.getCodecInfo().getCapabilitiesForType(type).getVideoCapabilities();
        double scale = 1;
        // Limits are given for landscape; some encoders swap them for portrait, some do not.
        while (scale > 0.2 && !can.isSizeSupported(fit(width * scale, can.getWidthAlignment()), fit(height * scale, can.getHeightAlignment()))) {
            scale *= 0.9;
        }
        this.width = fit(width * scale, can.getWidthAlignment());
        this.height = fit(height * scale, can.getHeightAlignment());
        // About 0.1 bit per pixel looks clean for screens. A camera's picture has noise and hair
        // everywhere, and other apps compress it once more.
        double bits = stream == Eye.VIDEO ? 0.2 : 0.1;
        best = (int) Math.min(30_000_000L, Math.max(2_000_000L, (long) (this.width * (double) this.height * fps * bits)));
        rate = best;
        MediaFormat f = MediaFormat.createVideoFormat(type, this.width, this.height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, rate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        // Nothing is lost on the way, so complete pictures are only made on request.
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3600);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        f.setInteger(MediaFormat.KEY_LATENCY, 1);
        // Without this the encoder's clock only just keeps up, and each picture spends most of a
        // frame in it. Twice the speed was measured with crates/netlab; it rests while nothing moves.
        f.setInteger(MediaFormat.KEY_OPERATING_RATE, fps * 2);
        // Snapdragon's own switch for handing out each picture at once. Other makers ignore the name.
        f.setInteger("vendor.qti-ext-enc-low-latency.enable", 1);
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        thread.start();
        codec.setCallback(this, new Handler(thread.getLooper()));
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        input = codec.createInputSurface();
        Painter p = null;
        if (pacedFps > 0) {
            Handler h = new Handler(thread.getLooper());
            FutureTask<Painter> made = new FutureTask<>(() -> new Painter(input, this.width, this.height, h, this::changed));
            h.post(made);
            try {
                p = made.get();
            } catch (ExecutionException | InterruptedException e) {
                Log.w(LinkService.TAG, "pictures go in unpaced", e);
            }
            handler = h;
        }
        painter = p;
        surface = p == null ? input : p.surface;
        pace = p == null ? null : new Pace(pacedFps);
        codec.start();
    }

    /** On the encoder's own thread, like everything that touches {@link #pace}. */
    private void changed() {
        if (stopped) return;
        painter.takeNewest();
        pace.changed();
        paint();
    }

    private void paint() {
        if (stopped) return;
        handler.removeCallbacks(paint);
        long now = System.nanoTime() / 1000, wait = pace.delay(now);
        if (wait == Pace.NEVER) return;
        if (wait > 0) {
            handler.postDelayed(paint, (wait + 999) / 1000);
        } else if (painter.paint(now * 1000)) {
            pace.drew(now);
            // Once more, in case it holds this one back.
            paint();
        }
    }

    private static int fit(double v, int to) {
        int step = Math.max(2, to);
        return Math.max(step, (int) Math.round(v / step) * step);
    }

    @Override public void onOutputBufferAvailable(MediaCodec c, int index, MediaCodec.BufferInfo i) {
        if (stopped) return;
        ByteBuffer b = c.getOutputBuffer(index);
        if (b != null && i.size > 0) {
            if (buffer.length < i.size) buffer = new byte[i.size * 2];
            b.position(i.offset);
            b.get(buffer, 0, i.size);
            int kind = (i.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 ? Engine.SETUP
                    : (i.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 ? Engine.KEY : Engine.DELTA;
            out.live(stream, kind, buffer, 0, i.size);
            if (measured) Log.d(LinkService.TAG, "picture " + stream + ": " + i.size + " bytes, " + (System.nanoTime() / 1000 - i.presentationTimeUs) / 1000 + " ms after it was drawn");
        }
        c.releaseOutputBuffer(index, false);
        if (pace != null && (i.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
            pace.came(i.presentationTimeUs, (i.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0, System.nanoTime() / 1000);
            paint();
        }
        long now = SystemClock.elapsedRealtime();
        if (rate < best && now - lastTrouble > CALM && now - lastRaise > 1000) {
            lastRaise = now;
            setRate((int) Math.min(best, rate * 1.15));
        }
    }

    /** {@code linkIsSlow}: pictures had to be dropped, so also make them smaller. */
    synchronized void keyPicture(boolean linkIsSlow) {
        if (stopped) return;
        if (linkIsSlow) {
            lastTrouble = SystemClock.elapsedRealtime();
            setRate(Math.max(LEAST, (int) (rate * 0.7)));
        }
        set(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
        // Nothing may be moving on the screen, so the picture has to go in once more.
        if (pace != null) handler.post(() -> {
            pace.keyWanted();
            paint();
        });
    }

    private void setRate(int to) {
        rate = to;
        set(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, to);
    }

    private void set(String key, int value) {
        Bundle b = new Bundle();
        b.putInt(key, value);
        try {
            codec.setParameters(b);
        } catch (IllegalStateException stopping) {
            // Stopped on another thread at this very moment.
        }
    }

    @Override public void onInputBufferAvailable(MediaCodec c, int index) {}

    @Override public void onOutputFormatChanged(MediaCodec c, MediaFormat f) {}

    @Override public void onError(MediaCodec c, MediaCodec.CodecException e) {
        Log.w(LinkService.TAG, "encoder", e);
    }

    synchronized void stop() {
        if (stopped) return;
        stopped = true;
        try {
            codec.stop();
        } catch (IllegalStateException alreadyFailed) {
            // Released below either way.
        }
        codec.release();
        if (painter != null) handler.post(painter::release);
        thread.quitSafely();
        input.release();
    }
}
