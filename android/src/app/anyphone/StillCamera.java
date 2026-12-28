// android/src/app/anyphone/StillCamera.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.app.Activity;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.Size;
import android.view.OrientationEventListener;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.function.Consumer;

/** The back camera with a preview, for one good photo at a time. The window stands upright. */
final class StillCamera extends CameraDevice.StateCallback {
    /** Enough to print, small enough to be on the Mac within a moment. */
    private static final long LARGEST = 12_600_000;
    private final Activity activity;
    private final TextureView preview;
    private final Consumer<byte[]> took;
    private final Runnable failed;
    private final OrientationEventListener hand;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader photo;
    private Surface screen;
    private int turned, held;
    private boolean stopped;

    @SuppressWarnings("MissingPermission")
    StillCamera(Activity activity, TextureView preview, Consumer<byte[]> took, Runnable failed) {
        this.activity = activity;
        this.preview = preview;
        this.took = took;
        this.failed = failed;
        hand = new OrientationEventListener(activity) {
            @Override public void onOrientationChanged(int degrees) {
                if (degrees != ORIENTATION_UNKNOWN) held = (degrees + 45) / 90 * 90 % 360;
            }
        };
        hand.enable();
        CameraManager all = activity.getSystemService(CameraManager.class);
        try {
            for (String id : all.getCameraIdList()) {
                CameraCharacteristics about = all.getCameraCharacteristics(id);
                Integer facing = about.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                prepare(about);
                all.openCamera(id, activity.getMainExecutor(), this);
                return;
            }
            fail(new IllegalStateException("no camera"));
        } catch (CameraAccessException | RuntimeException e) {
            fail(e);
        }
    }

    private void prepare(CameraCharacteristics about) {
        Integer t = about.get(CameraCharacteristics.SENSOR_ORIENTATION);
        turned = t == null ? 90 : t;
        StreamConfigurationMap map = about.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) throw new IllegalStateException("no sizes");
        Size big = best(map.getOutputSizes(ImageFormat.JPEG), LARGEST, 0);
        double shape = big.getWidth() / (double) big.getHeight();
        Size small = best(map.getOutputSizes(SurfaceTexture.class), 1920 * 1440, shape);
        photo = ImageReader.newInstance(big.getWidth(), big.getHeight(), ImageFormat.JPEG, 1);
        photo.setOnImageAvailableListener(this::arrived, new Handler(Looper.getMainLooper()));
        SurfaceTexture s = preview.getSurfaceTexture();
        s.setDefaultBufferSize(small.getWidth(), small.getHeight());
        screen = new Surface(s);
        // Sensors lie on their side in a phone, so width and height change places.
        View parent = (View) preview.getParent();
        double w = small.getHeight(), h = small.getWidth(), f = Math.min(parent.getWidth() / w, parent.getHeight() / h);
        preview.getLayoutParams().width = (int) (w * f);
        preview.getLayoutParams().height = (int) (h * f);
        preview.requestLayout();
    }

    /** The largest with at most {@code most} pixels, and with this shape if one has it. */
    private static Size best(Size[] all, long most, double shape) {
        Size best = null;
        boolean bestFits = false;
        for (Size s : all) {
            long pixels = (long) s.getWidth() * s.getHeight();
            boolean fits = shape == 0 || Math.abs(s.getWidth() / (double) s.getHeight() - shape) < 0.02;
            if (pixels > most) continue;
            if (best == null || fits && !bestFits || fits == bestFits && pixels > (long) best.getWidth() * best.getHeight()) {
                best = s;
                bestFits = fits;
            }
        }
        return best == null ? all[all.length - 1] : best;
    }

    @Override public void onOpened(CameraDevice c) {
        camera = c;
        if (stopped) {
            stop();
            return;
        }
        try {
            CaptureRequest.Builder r = c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            r.addTarget(screen);
            c.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    List.of(new OutputConfiguration(screen), new OutputConfiguration(photo.getSurface())),
                    activity.getMainExecutor(), new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            session = s;
                            try {
                                s.setRepeatingRequest(r.build(), null, null);
                            } catch (CameraAccessException | IllegalStateException e) {
                                fail(e);
                            }
                        }

                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            fail(new IllegalStateException("not configured"));
                        }
                    }));
        } catch (CameraAccessException | RuntimeException e) {
            fail(e);
        }
    }

    void shoot() {
        if (session == null) return;
        try {
            CaptureRequest.Builder r = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            r.addTarget(photo.getSurface());
            r.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            r.set(CaptureRequest.JPEG_ORIENTATION, (turned + held) % 360);
            r.set(CaptureRequest.JPEG_QUALITY, (byte) 92);
            session.capture(r.build(), null, null);
        } catch (CameraAccessException | IllegalStateException e) {
            fail(e);
        }
    }

    private void arrived(ImageReader r) {
        try (Image i = r.acquireLatestImage()) {
            if (i == null || stopped) return;
            ByteBuffer b = i.getPlanes()[0].getBuffer();
            byte[] jpeg = new byte[b.remaining()];
            b.get(jpeg);
            took.accept(jpeg);
        }
    }

    @Override public void onDisconnected(CameraDevice c) {
        fail(new IllegalStateException("disconnected"));
    }

    @Override public void onError(CameraDevice c, int error) {
        fail(new IllegalStateException("camera error " + error));
    }

    private void fail(Exception why) {
        Log.w(LinkService.TAG, "photo", why);
        if (stopped) return;
        stop();
        failed.run();
    }

    void stop() {
        stopped = true;
        hand.disable();
        if (camera != null) camera.close();
        camera = null;
        session = null;
        if (photo != null) photo.close();
        if (screen != null) screen.release();
    }
}
