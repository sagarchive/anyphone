// android/src/app/anyphone/LiveActivity.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

/**
 * An empty window that exists only for a moment: Android gives the screen, camera and microphone
 * only to an app the user can see.
 */
public final class LiveActivity extends Activity {
    static final String WHAT = "what";
    static final int SCREEN = 1, CAMERA = 2, MIC = 3;
    static final String NUMBER = "number";
    /** The number of the latest question that has been in front. Main thread only. */
    static int came;
    private int what;
    private boolean asked, askedAgain;
    private long since;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        what = getIntent().getIntExtra(WHAT, 0);
    }

    @Override protected void onResume() {
        super.onResume();
        came = Math.max(came, getIntent().getIntExtra(NUMBER, 0));
        if (asked) return;
        asked = true;
        if (what == SCREEN) {
            askForScreen();
            return;
        }
        String need = what == CAMERA ? Manifest.permission.CAMERA : Manifest.permission.RECORD_AUDIO;
        if (checkSelfPermission(need) == PackageManager.PERMISSION_GRANTED) begin();
        else requestPermissions(new String[] {need}, what);
    }

    private void askForScreen() {
        since = SystemClock.elapsedRealtime();
        MediaProjectionManager m = getSystemService(MediaProjectionManager.class);
        startActivityForResult(Build.VERSION.SDK_INT >= 34
                ? m.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : m.createScreenCaptureIntent(), SCREEN);
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) begin();
        else finish();
    }

    private void begin() {
        LinkService l = LinkService.get();
        if (l != null && what == CAMERA) l.eye.begin();
        if (l != null && what == MIC) l.mic.begin();
        finish();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        // Home closes Android's question too, and that looks like a No. Nobody says No this quickly.
        if (result != RESULT_OK && !askedAgain && SystemClock.elapsedRealtime() - since < 1000) {
            askedAgain = true;
            Log.i(LinkService.TAG, "opens Show this screen on your Mac? again, it was closed at once");
            askForScreen();
            return;
        }
        LinkService l = LinkService.get();
        if (l != null && result == RESULT_OK && data != null) l.mirror.begin(result, data);
        finish();
    }
}
