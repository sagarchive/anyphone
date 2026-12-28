// android/src/app/anyphone/Eye.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import java.io.IOException;
import java.util.List;

/** The phone's camera for the Mac. */
final class Eye extends CameraDevice.StateCallback {
    static final int VIDEO = 3;
    private final LinkService link;
    private final CameraManager cameras;
    private Wire.CameraStart wanted;
    private CameraDevice camera;
    private VideoEncoder encoder;
    private int rotation;

    Eye(LinkService link) {
        this.link = link;
        cameras = link.getSystemService(CameraManager.class);
    }

    VideoEncoder encoder() {
        return encoder;
    }

    void start(Wire.CameraStart c) {
        wanted = c;
        link.main.post(() -> {
            if (camera != null) begin();
            else link.ask(new Intent(link, LiveActivity.class).putExtra(LiveActivity.WHAT, LiveActivity.CAMERA),
                    "Use this phone as a camera?", "Tap to show the camera on your Mac");
        });
    }

    /** Called while one of our windows is visible; Android gives the camera to no one else. */
    @SuppressLint("MissingPermission")
    void begin() {
        if (wanted == null) return;
        close();
        try {
            int facing = wanted.front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
            for (String id : cameras.getCameraIdList()) {
                CameraCharacteristics about = cameras.getCameraCharacteristics(id);
                Integer f = about.get(CameraCharacteristics.LENS_FACING);
                if (f == null || f != facing) continue;
                Integer turned = about.get(CameraCharacteristics.SENSOR_ORIENTATION);
                rotation = turned == null ? 0 : turned;
                Size s = size(about);
                int fps = Math.min(60, Math.max(15, wanted.fps));
                encoder = new VideoEncoder(link, VIDEO, wanted.codec, s.getWidth(), s.getHeight(), fps, false);
                link.setLive(ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA, true);
                cameras.openCamera(id, link.getMainExecutor(), this);
                return;
            }
        } catch (CameraAccessException | IOException | RuntimeException e) {
            Log.w(LinkService.TAG, "camera", e);
            stop();
        }
    }

    /** The camera's own size closest to what the Mac asked for. */
    private Size size(CameraCharacteristics about) {
        Size best = new Size(1280, 720);
        StreamConfigurationMap map = about.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] all = map == null ? null : map.getOutputSizes(MediaCodec.class);
        long off = Long.MAX_VALUE;
        if (all != null) {
            for (Size s : all) {
                long d = Math.abs(s.getWidth() - wanted.width) + Math.abs(s.getHeight() - wanted.height);
                if (d < off) {
                    off = d;
                    best = s;
                }
            }
        }
        return best;
    }

    @Override public void onOpened(CameraDevice c) {
        camera = c;
        if (encoder == null) {
            close();
            return;
        }
        Wire.StreamInfo i = new Wire.StreamInfo();
        i.stream = VIDEO;
        i.width = encoder.width;
        i.height = encoder.height;
        i.rotation = rotation;
        i.codec = wanted.codec;
        link.tell(i);
        try {
            CaptureRequest.Builder r = c.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            r.addTarget(encoder.surface);
            int fps = Math.min(60, Math.max(15, wanted.fps));
            r.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(fps, fps));
            c.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    List.of(new OutputConfiguration(encoder.surface)), link.getMainExecutor(),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            try {
                                s.setRepeatingRequest(r.build(), null, null);
                            } catch (CameraAccessException | IllegalStateException e) {
                                stop();
                            }
                        }

                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            stop();
                        }
                    }));
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(LinkService.TAG, "camera", e);
            stop();
        }
    }

    @Override public void onDisconnected(CameraDevice c) {
        stop();
    }

    @Override public void onError(CameraDevice c, int error) {
        stop();
    }

    private void close() {
        if (camera != null) camera.close();
        camera = null;
        if (encoder != null) encoder.stop();
        encoder = null;
    }

    void stop() {
        link.main.post(() -> {
            if (camera == null && encoder == null) return;
            close();
            Wire.StreamStop s = new Wire.StreamStop();
            s.stream = VIDEO;
            link.tell(s);
            link.setLive(ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA, false);
        });
    }
}
