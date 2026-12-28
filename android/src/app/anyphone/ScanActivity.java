// android/src/app/anyphone/ScanActivity.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads the pairing code from the Mac's screen. Answers with {@link #CODE}, or with {@link #PROBLEM}. */
public final class ScanActivity extends Activity implements TextureView.SurfaceTextureListener {
    static final String CODE = "code", PROBLEM = "problem";
    /** The code itself, also inside the address of the page it leads to. */
    static final Pattern SHAPE = Pattern.compile("ANYPHONE1:[A-Z2-7]+");

    private TextureView preview;
    private StillCamera camera;
    private HandlerThread thread;
    private Handler work;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Look look = new Look(this, true);
        FrameLayout all = new FrameLayout(this);
        all.setBackgroundColor(0xFF000000);
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(this);
        all.addView(preview, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        View frame = new View(this);
        GradientDrawable line = new GradientDrawable();
        line.setCornerRadius(look.px(24));
        line.setStroke(look.px(3), 0xFFFFFFFF);
        frame.setBackground(line);
        frame.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        all.addView(frame, new FrameLayout.LayoutParams(look.px(264), look.px(264), Gravity.CENTER));

        LinearLayout low = look.column();
        GradientDrawable ground = new GradientDrawable();
        ground.setColor(look.module);
        float r = look.px(16);
        ground.setCornerRadii(new float[] {r, r, r, r, 0, 0, 0, 0});
        low.setBackground(ground);
        low.setPadding(look.px(24), look.px(24), look.px(24), look.px(24));
        TextView title = look.heading("Scan the code on your Mac"), words = look.body("In AnyPhone on the Mac, choose Add Phone.");
        title.setGravity(Gravity.CENTER);
        words.setGravity(Gravity.CENTER);
        low.addView(title, Look.wide());
        low.addView(look.gap(4));
        low.addView(words, Look.wide());
        low.addView(look.gap(24));
        low.addView(look.button("Cancel", Look.Kind.QUIET, this::finish));
        all.addView(low, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        low.setOnApplyWindowInsetsListener((v, i) -> {
            int under = android.os.Build.VERSION.SDK_INT >= 30 ? i.getInsets(WindowInsets.Type.systemBars()).bottom : i.getSystemWindowInsetBottom();
            v.setPadding(look.px(24), look.px(24), look.px(24), look.px(24) + under);
            return i;
        });
        setContentView(all);
        if (!isAllowed()) requestPermissions(new String[] {Manifest.permission.CAMERA}, 1);
    }

    private boolean isAllowed() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        if (results.length == 0) return;
        if (isAllowed()) begin();
        else end(PROBLEM, "Without the camera, tap Enter code. Or allow the camera for AnyPhone in Android's settings.");
    }

    private void end(String what, String words) {
        setResult(RESULT_OK, new Intent().putExtra(what, words));
        finish();
    }

    @Override protected void onResume() {
        super.onResume();
        begin();
    }

    @SuppressLint("MissingPermission")
    private void begin() {
        if (camera != null || !preview.isAvailable() || !isAllowed()) return;
        camera = new StillCamera(this, preview, photo -> {}, () -> end(PROBLEM, "The camera did not start. Close other camera apps, or tap Enter code."));
        thread = new HandlerThread("scan");
        thread.start();
        work = new Handler(thread.getLooper());
        preview.postDelayed(this::look, 200);
    }

    /** One picture after the other, never two at once. */
    private void look() {
        Handler h = work;
        if (h == null || !preview.isAvailable()) return;
        int w = 720, tall = Math.max(1, w * preview.getHeight() / Math.max(1, preview.getWidth()));
        Bitmap b = preview.getBitmap(w, tall);
        if (b == null) return;
        h.post(() -> {
            int[] pixels = new int[w * tall];
            b.getPixels(pixels, 0, w, 0, 0, w, tall);
            b.recycle();
            String words = Qr.read(pixels, w, tall);
            Matcher m = SHAPE.matcher(words == null ? "" : words);
            boolean found = m.find();
            preview.post(() -> {
                if (work != h) return;
                if (!found) {
                    preview.postDelayed(this::look, 60);
                    return;
                }
                preview.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                end(CODE, m.group());
            });
        });
    }

    private void stopCamera() {
        work = null;
        if (thread != null) thread.quitSafely();
        thread = null;
        if (camera != null) camera.stop();
        camera = null;
    }

    @Override protected void onPause() {
        super.onPause();
        stopCamera();
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture t, int w, int h) {
        begin();
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) {}

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture t) {
        stopCamera();
        return true;
    }

    @Override public void onSurfaceTextureUpdated(SurfaceTexture t) {}
}
