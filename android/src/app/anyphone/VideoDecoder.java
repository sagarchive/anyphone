// android/src/app/anyphone/VideoDecoder.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.util.Log;
import android.view.Surface;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;

/** Shows H.264 pictures the moment they are decoded. */
final class VideoDecoder extends MediaCodec.Callback {
    /** A decoder needs a moment to start; what came meanwhile it works off faster than it is shown. */
    private static final int MOST_WAITING = 4, MOST_AT_START = 45;
    private final Surface surface;
    private final int width, height;
    private final Runnable first, keyWanted;
    private final HandlerThread thread = new HandlerThread("decoder", Process.THREAD_PRIORITY_URGENT_DISPLAY);
    private final Handler handler;
    private final ArrayDeque<byte[]> pictures = new ArrayDeque<>();
    private final ArrayDeque<Integer> room = new ArrayDeque<>();
    private MediaCodec codec;
    private boolean needsKey = true, askedForKey, any, isFastBroken;
    private final ArrayDeque<Long> cameAt = new ArrayDeque<>();
    private final long[] took = new long[256];
    private int shown, lost;
    private long since = System.nanoTime();

    /** {@code first} runs with the first picture, {@code keyWanted} when one was lost. */
    VideoDecoder(Surface surface, int width, int height, Runnable first, Runnable keyWanted) {
        this.surface = surface;
        this.width = width;
        this.height = height;
        this.first = first;
        this.keyWanted = keyWanted;
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(this::open);
    }

    private void open() {
        try {
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);
            // As fast as the chip can, not as fast as the pictures come.
            f.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE);
            String fast = fast();
            codec = fast != null ? MediaCodec.createByCodecName(fast) : MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            if (fast != null) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            // Snapdragon's decoder keeps each picture until the next one has come, whatever the stream says. Measured
            // on a Galaxy S24 Ultra at 60 a second: 27 ms as Android sets it up, 23 with low latency, 7 with these.
            // Other chips do not know the names and ignore them.
            f.setInteger("vendor.qti-ext-dec-picture-order.enable", 1);
            f.setInteger("vendor.qti-ext-dec-low-latency.enable", 1);
            Log.d(LinkService.TAG, "decoder: " + codec.getName());
            codec.setCallback(this, handler);
            codec.configure(f, surface, null, 0);
            codec.start();
        } catch (IOException | IllegalStateException | IllegalArgumentException e) {
            Log.w(LinkService.TAG, "decoder", e);
            close();
            if (isFastBroken || Build.VERSION.SDK_INT < 30) return;
            // Then the usual one.
            isFastBroken = true;
            open();
        }
    }

    /** Many chips come with a second decoder made for this, and Android offers the usual one first. */
    private String fast() {
        if (Build.VERSION.SDK_INT < 30 || isFastBroken) return null;
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (i.isEncoder() || i.isAlias() || !i.isHardwareAccelerated() || !Arrays.asList(i.getSupportedTypes()).contains(MediaFormat.MIMETYPE_VIDEO_AVC)) continue;
            MediaCodecInfo.CodecCapabilities can = i.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
            if (can.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                    && !can.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)
                    && can.getVideoCapabilities().isSizeSupported(width, height)) return i.getName();
        }
        return null;
    }

    void take(boolean complete, byte[] picture) {
        long now = System.nanoTime();
        handler.post(() -> {
            if (codec == null) return;
            if (complete) {
                pictures.clear();
                cameAt.clear();
                needsKey = askedForKey = false;
            } else if (needsKey || pictures.size() >= (any ? MOST_WAITING : MOST_AT_START)) {
                // Too far behind to catch up: start again from a complete one.
                pictures.clear();
                cameAt.clear();
                lost++;
                needsKey = true;
                if (!askedForKey) keyWanted.run();
                askedForKey = true;
                return;
            }
            pictures.add(picture);
            cameAt.add(now);
            feed();
        });
    }

    private void feed() {
        while (codec != null && !pictures.isEmpty() && !room.isEmpty()) {
            byte[] p = pictures.poll();
            int at = room.poll();
            long came = cameAt.poll();
            try {
                ByteBuffer b = codec.getInputBuffer(at);
                if (b == null || b.capacity() < p.length) throw new IllegalStateException("picture of " + p.length);
                b.clear();
                b.put(p);
                codec.queueInputBuffer(at, 0, p.length, came / 1000, 0);
            } catch (IllegalStateException e) {
                Log.w(LinkService.TAG, "decoder", e);
                needsKey = true;
                keyWanted.run();
                return;
            }
        }
    }

    @Override public void onInputBufferAvailable(MediaCodec c, int index) {
        room.add(index);
        feed();
    }

    @Override public void onOutputBufferAvailable(MediaCodec c, int index, MediaCodec.BufferInfo i) {
        if (codec == null) return;
        c.releaseOutputBuffer(index, true);
        measure(System.nanoTime() / 1000 - i.presentationTimeUs);
        if (!any) first.run();
        any = true;
    }

    /** One line a second: how long pictures take from the network to the glass. */
    private void measure(long us) {
        if (shown < took.length) took[shown++] = us;
        long now = System.nanoTime();
        if (now - since < 1_000_000_000L) return;
        java.util.Arrays.sort(took, 0, shown);
        Log.d(LinkService.TAG, "decoder: " + shown + " shown, " + took[shown / 2] / 100 / 10f + "/" + took[shown - 1] / 100 / 10f + " ms, lost " + lost);
        since = now;
        shown = lost = 0;
    }

    @Override public void onError(MediaCodec c, MediaCodec.CodecException e) {
        Log.w(LinkService.TAG, "decoder", e);
        close();
        isFastBroken = !any;
        room.clear();
        needsKey = true;
        if (surface.isValid()) open();
        keyWanted.run();
    }

    @Override public void onOutputFormatChanged(MediaCodec c, MediaFormat f) {}

    private void close() {
        if (codec != null) codec.release();
        codec = null;
    }

    void stop() {
        handler.post(this::close);
        thread.quitSafely();
        try {
            // The surface goes away right after this.
            thread.join(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
