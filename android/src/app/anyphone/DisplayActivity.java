// android/src/app/anyphone/DisplayActivity.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewGroup;
import android.os.Build;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

/** This phone as the Mac's second display. */
public final class DisplayActivity extends Activity implements SurfaceHolder.Callback {
    static final int STREAM = 7;
    private static final int LARGEST = 2560, STILL = 8, HOLD = 500, SETTLE = 70, RIGHT_BUTTON = 2;
    private static volatile DisplayActivity shown;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable hold = this::rightClick, settle = this::press, ready = this::ready;
    private SurfaceHolder holder;
    private int wide, tall;
    private VideoDecoder decoder;
    private View words;
    private float startX, startY, lastX, lastY;
    private boolean pressed, isScrolling, isOver;
    /** What two fingers do is settled by their first movement: along together, or apart. */
    private boolean isSettled, isPinch;
    private float span;
    private VelocityTracker speed;
    private boolean endedByMac;

    /** From the engine's own thread. */
    static void take(int kind, byte[] data) {
        DisplayActivity a = shown;
        VideoDecoder d = a == null ? null : a.decoder;
        if (d != null) d.take(kind == Pipe.KEY, data);
    }

    static void end() {
        DisplayActivity a = shown;
        if (a == null) return;
        a.main.post(() -> {
            a.endedByMac = true;
            a.finish();
        });
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // The whole glass from the start, or the display would change its size after a moment.
        getWindow().getAttributes().layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        FrameLayout all = new FrameLayout(this);
        all.setBackgroundColor(0xFF000000);
        SurfaceView picture = new SurfaceView(this);
        picture.setContentDescription("Your Mac's second display");
        picture.getHolder().addCallback(this);
        all.addView(picture);
        Look look = new Look(this, true);
        boolean here = LinkService.connected() != null;
        LinearLayout wait = look.column();
        wait.setGravity(Gravity.CENTER);
        wait.addView(look.symbol(R.drawable.ic_display, look.soft), new LinearLayout.LayoutParams(look.px(48), look.px(48)));
        wait.addView(look.gap(24));
        wait.addView(look.display(here ? "Waiting for your Mac" : "Not connected"), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        wait.addView(look.gap(8));
        wait.addView(look.body(here ? "This phone becomes another display in a moment." : "Connect to your Mac first, then try again."),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        words = wait;
        all.addView(words);
        setContentView(all);
        hideBars();
        shown = this;
    }

    @Override public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        if (has) hideBars();
    }

    private void hideBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c == null) return;
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            c.hide(WindowInsets.Type.systemBars());
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    @Override public void surfaceCreated(SurfaceHolder h) {}

    @Override public void surfaceChanged(SurfaceHolder h, int format, int width, int height) {
        holder = h;
        wide = width;
        tall = height;
        // A phone being turned reports several sizes; the Mac should hear the last one only.
        main.removeCallbacks(ready);
        if (width >= height) main.postDelayed(ready, 150);
    }

    /** The best this screen can do at the size it has now, and asks for it. */
    private float fastest() {
        Display d = getWindowManager().getDefaultDisplay();
        Display.Mode best = d.getMode();
        for (Display.Mode m : d.getSupportedModes()) {
            if (m.getPhysicalWidth() == best.getPhysicalWidth() && m.getPhysicalHeight() == best.getPhysicalHeight()
                    && m.getRefreshRate() > best.getRefreshRate()) best = m;
        }
        WindowManager.LayoutParams p = getWindow().getAttributes();
        p.preferredDisplayModeId = best.getModeId();
        getWindow().setAttributes(p);
        return best.getRefreshRate();
    }

    private void ready() {
        int width = wide, height = tall;
        SurfaceHolder h = holder;
        float f = Math.min(1, LARGEST / (float) width);
        int w = (int) (width * f) & ~1, high = (int) (height * f) & ~1;
        if (decoder != null) decoder.stop();
        // Or the phone saves power by showing half of the pictures.
        float fps = fastest();
        if (Build.VERSION.SDK_INT >= 30) h.getSurface().setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
        decoder = new VideoDecoder(h.getSurface(), w, high, () -> main.post(() -> words.setVisibility(View.GONE)), () -> {
            Wire.KeyframeWanted k = new Wire.KeyframeWanted();
            k.stream = STREAM;
            tell(k);
        });
        Wire.DisplayReady r = new Wire.DisplayReady();
        r.width = w;
        r.height = high;
        r.dpi = Math.round(getResources().getDisplayMetrics().densityDpi * f);
        r.fps = Math.min(120, Math.round(fps));
        tell(r);
    }

    @Override public void surfaceDestroyed(SurfaceHolder h) {
        main.removeCallbacks(ready);
        if (decoder != null) decoder.stop();
        decoder = null;
    }

    @Override protected void onStop() {
        super.onStop();
        // Out of sight, the Mac must not keep windows on a display nobody sees.
        if (!isFinishing()) finish();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (shown != this) return;
        shown = null;
        if (endedByMac) return;
        Wire.StreamStop s = new Wire.StreamStop();
        s.stream = STREAM;
        tell(s);
    }

    private static void tell(Wire.Record r) {
        LinkService l = LinkService.get();
        if (l != null) l.tell(r);
    }

    // ---- touch: one finger is the mouse, two scroll or pinch, holding still is the right button ----------

    @Override public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                // Each touch as it happens, not gathered up for the next picture.
                getWindow().getDecorView().requestUnbufferedDispatch(e);
                startX = lastX = e.getX();
                startY = lastY = e.getY();
                pressed = isScrolling = isOver = isSettled = isPinch = false;
                send(Wire.PointerPhase.Hover, 0);
                // Long enough for a second finger to arrive.
                main.postDelayed(settle, SETTLE);
                main.postDelayed(hold, HOLD);
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                cancelWaiting();
                if (pressed || isOver || isSettled) break;
                isScrolling = true;
                lastX = middle(e, true);
                lastY = middle(e, false);
                span = span(e);
                if (speed == null) speed = VelocityTracker.obtain();
                speed.clear();
                speed.addMovement(e);
                break;
            case MotionEvent.ACTION_POINTER_UP:
                // The middle of the fingers left would be somewhere else.
                lift(e);
                break;
            case MotionEvent.ACTION_MOVE:
                move(e);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                boolean tap = main.hasCallbacks(settle);
                cancelWaiting();
                lift(e);
                if (tap) press();
                if (pressed) send(Wire.PointerPhase.Up, 1);
                pressed = false;
                break;
            default:
        }
        return true;
    }

    private void move(MotionEvent e) {
        if (isOver) return;
        if (isScrolling) {
            speed.addMovement(e);
            fingers(e);
            return;
        }
        lastX = e.getX();
        lastY = e.getY();
        float far = STILL * getResources().getDisplayMetrics().density;
        if (Math.hypot(lastX - startX, lastY - startY) > far) {
            main.removeCallbacks(hold);
            if (!pressed) press();
        }
        if (pressed) send(Wire.PointerPhase.Move, 1);
    }

    /** Two fingers have moved. */
    private void fingers(MotionEvent e) {
        float x = middle(e, true), y = middle(e, false), apart = span(e);
        Wire.TouchStage stage = Wire.TouchStage.Move;
        if (!isSettled) {
            float along = (float) Math.hypot(x - lastX, y - lastY), wider = Math.abs(apart - span) / 2;
            if (Math.max(along, wider) < STILL * getResources().getDisplayMetrics().density) return;
            isSettled = true;
            isPinch = wider > along;
            stage = Wire.TouchStage.Begin;
        }
        Wire.Scroll s = twoFingers(stage);
        if (isPinch) {
            s.zoom = Math.round((apart / Math.max(1, span) - 1) * 10000);
            if (s.zoom == 0 && stage == Wire.TouchStage.Move) return;
            span = apart;
        } else {
            s.dx = Math.round(x - lastX);
            s.dy = Math.round(y - lastY);
            if (s.dx == 0 && s.dy == 0) return;
            // What was rounded off counts next time.
            lastX += s.dx;
            lastY += s.dy;
        }
        tell(s);
    }

    /** The first finger that leaves ends it. The Mac lets the page glide on at the speed they had. */
    private void lift(MotionEvent e) {
        if (!isScrolling || isOver) return;
        isOver = true;
        if (!isSettled) return;
        Wire.Scroll s = twoFingers(Wire.TouchStage.Lift);
        if (isPinch) s.zoom = 0;
        else if (e.getActionMasked() != MotionEvent.ACTION_CANCEL) {
            speed.addMovement(e);
            speed.computeCurrentVelocity(1000);
            float across = 0, down = 0;
            int n = e.getPointerCount();
            for (int i = 0; i < n; i++) {
                across += speed.getXVelocity(e.getPointerId(i)) / n;
                down += speed.getYVelocity(e.getPointerId(i)) / n;
            }
            s.speedX = Math.round(across);
            s.speedY = Math.round(down);
        }
        tell(s);
    }

    private Wire.Scroll twoFingers(Wire.TouchStage stage) {
        Wire.Scroll s = new Wire.Scroll();
        s.stream = STREAM;
        s.x = share(startX, width());
        s.y = share(startY, height());
        s.stage = stage;
        return s;
    }

    private void press() {
        main.removeCallbacks(settle);
        if (pressed || isScrolling || isOver) return;
        pressed = true;
        send(Wire.PointerPhase.Down, 1);
    }

    private void rightClick() {
        if (isScrolling) return;
        if (pressed) send(Wire.PointerPhase.Cancel, 1);
        pressed = false;
        isOver = true;
        send(Wire.PointerPhase.Down, RIGHT_BUTTON);
        send(Wire.PointerPhase.Up, RIGHT_BUTTON);
        getWindow().getDecorView().performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
    }

    private void cancelWaiting() {
        main.removeCallbacks(settle);
        main.removeCallbacks(hold);
    }

    private static float span(MotionEvent e) {
        return e.getPointerCount() < 2 ? 1 : (float) Math.hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0));
    }

    private static float middle(MotionEvent e, boolean across) {
        float sum = 0;
        for (int i = 0; i < e.getPointerCount(); i++) sum += across ? e.getX(i) : e.getY(i);
        return sum / e.getPointerCount();
    }

    private int width() {
        return getWindow().getDecorView().getWidth();
    }

    private int height() {
        return getWindow().getDecorView().getHeight();
    }

    private static int share(float v, int size) {
        return Math.round(Math.max(0, Math.min(1, v / Math.max(1, size))) * 65535);
    }

    private void send(Wire.PointerPhase phase, int button) {
        Wire.Pointer p = new Wire.Pointer();
        p.stream = STREAM;
        p.phase = phase;
        p.x = share(lastX, width());
        p.y = share(lastY, height());
        p.buttons = button;
        tell(p);
    }
}
