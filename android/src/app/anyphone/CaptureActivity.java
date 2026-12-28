// android/src/app/anyphone/CaptureActivity.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Takes one photo, or a photo of a sheet of paper, for whatever the user is writing on the Mac. */
public final class CaptureActivity extends Activity implements TextureView.SurfaceTextureListener {
    /** Pictures are too large to travel in an Intent. */
    private static Wire.CaptureWanted wanted;

    private Wire.CaptureWanted mine;
    private Look look;
    private TextureView preview;
    private ImageView taken;
    private LinearLayout buttons;
    private View shutter;
    private StillCamera camera;
    private byte[] photo;
    private boolean answered;

    static void open(LinkService link, Wire.CaptureWanted w) {
        wanted = w;
        boolean draws = w.kind == Wire.CaptureKind.Sketch || w.kind == Wire.CaptureKind.Markup;
        String what = w.kind == Wire.CaptureKind.Photo ? "Take a photo for your Mac?" : w.kind == Wire.CaptureKind.Scan ? "Scan a page for your Mac?" : "Draw for your Mac?";
        link.ask(new Intent(link, draws ? DrawActivity.class : CaptureActivity.class), what, "Tap to start. It appears where you are writing.");
    }

    static Wire.CaptureWanted takeWanted() {
        Wire.CaptureWanted w = wanted;
        wanted = null;
        return w;
    }

    static void answer(Wire.CaptureWanted w, byte[] picture) {
        LinkService l = LinkService.get();
        if (l == null || w == null) return;
        Wire.Captured c = new Wire.Captured();
        c.request = w.request;
        c.picture = picture;
        l.tell(c);
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        mine = takeWanted();
        if (mine == null) {
            finish();
            return;
        }
        look = new Look(this, true);
        FrameLayout all = new FrameLayout(this);
        all.setBackgroundColor(0xFF000000);
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(this);
        all.addView(preview, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        taken = new ImageView(this);
        taken.setContentDescription("The photo you took");
        taken.setVisibility(View.GONE);
        all.addView(taken, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        shutter = shutter();
        FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(look.px(76), look.px(76), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        at.bottomMargin = look.px(56);
        all.addView(shutter, at);
        buttons = look.pair(look.button("Retake", Look.Kind.QUIET, this::retake),
                look.button(mine.kind == Wire.CaptureKind.Scan ? "Use scan" : "Use photo", Look.Kind.SOLID, this::use));
        buttons.setVisibility(View.GONE);
        FrameLayout.LayoutParams low = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        low.setMargins(look.px(16), 0, look.px(16), look.px(64));
        all.addView(buttons, low);
        setContentView(all);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.CAMERA}, 1);
        }
    }

    private View shutter() {
        View v = new View(this);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(0xFFFFFFFF);
        d.setStroke(look.px(5), 0x66000000);
        v.setBackground(d);
        v.setContentDescription("Take photo");
        v.setOnClickListener(x -> {
            if (camera != null) camera.shoot();
        });
        look.springs(v);
        return v;
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) begin();
        else finish();
    }

    @Override protected void onResume() {
        super.onResume();
        begin();
    }

    @SuppressLint("MissingPermission")
    private void begin() {
        if (mine == null || photo != null || camera != null || !preview.isAvailable()
                || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        camera = new StillCamera(this, preview, this::took, this::finish);
    }

    private void took(byte[] jpeg) {
        photo = jpeg;
        stopCamera();
        try {
            Bitmap b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(jpeg)), (d, info, s) -> {
                d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                d.setTargetSampleSize(Math.max(1, info.getSize().getWidth() / 1600));
            });
            taken.setImageBitmap(b);
        } catch (IOException e) {
            retake();
            return;
        }
        taken.setVisibility(View.VISIBLE);
        buttons.setVisibility(View.VISIBLE);
        shutter.setVisibility(View.GONE);
    }

    private void retake() {
        photo = null;
        taken.setVisibility(View.GONE);
        buttons.setVisibility(View.GONE);
        shutter.setVisibility(View.VISIBLE);
        begin();
    }

    private void use() {
        answer(mine, photo);
        answered = true;
        finish();
    }

    private void stopCamera() {
        if (camera != null) camera.stop();
        camera = null;
    }

    @Override protected void onPause() {
        super.onPause();
        stopCamera();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        // The Mac is waiting for an answer, also for a no.
        if (!answered) answer(mine, null);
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
