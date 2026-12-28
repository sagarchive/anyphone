// android/src/app/anyphone/TouchService.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Display;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.Locale;

/** Mouse and keyboard from the Mac, and noticing when something was copied. */
public final class TouchService extends AccessibilityService {
    /** Beyond the standard USB key numbers. */
    private static final int BACK = 0xF001, HOME = 0xF002, RECENTS = 0xF003, SHADE = 0xF004, LOCK = 0xF005;
    private static final int ENTER = 0x28, ESCAPE = 0x29, BACKSPACE = 0x2A, TAB = 0x2B, DELETE = 0x4C,
            RIGHT = 0x4F, LEFT = 0x50, DOWN = 0x51, UP = 0x52;
    private static final String SYSTEM_UI = "com.android.systemui";
    private static volatile TouchService running;

    private GestureDescription.StrokeDescription stroke;
    private float x, y, nextX, nextY;
    private boolean busy, lift, moved;
    private long copiedAt;
    private String bubble;

    static TouchService get() {
        return running;
    }

    @Override protected void onServiceConnected() {
        running = this;
        LinkService l = LinkService.get();
        if (l == null) LinkService.start(this);
        else l.sendScreen();
    }

    @Override public void onDestroy() {
        // Android may start the next one before it ends this one.
        if (running == this) running = null;
        LinkService l = LinkService.get();
        if (l != null) l.sendScreen();
        super.onDestroy();
    }

    @Override public void onInterrupt() {}

    // ---- input --------------------------------------------------------------------------------

    void act(Wire.Record r) {
        if (r instanceof Wire.Pointer) pointer((Wire.Pointer) r);
        else if (r instanceof Wire.Scroll) scroll((Wire.Scroll) r);
        else if (r instanceof Wire.Typed) type(((Wire.Typed) r).text);
        else if (r instanceof Wire.Key && ((Wire.Key) r).down) key((Wire.Key) r);
    }

    private Point screen() {
        Point p = new Point();
        getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p);
        return p;
    }

    private static float at(int v, int size) {
        return Math.min(size - 1, v * (float) size / 65535f);
    }

    /**
     * Android takes finished pieces of a movement, one after another. While one is under way, only
     * the newest position is kept, so the finger never lags behind the mouse.
     */
    private void pointer(Wire.Pointer p) {
        Point s = screen();
        nextX = at(p.x, s.x);
        nextY = at(p.y, s.y);
        switch (p.phase) {
            case Down:
                x = nextX;
                y = nextY;
                lift = moved = false;
                stroke = null;
                piece(true);
                break;
            case Move:
                moved = true;
                if (!busy) piece(false);
                break;
            case Up:
            case Cancel:
                lift = true;
                if (!busy) piece(false);
                break;
            default:
        }
    }

    private void piece(boolean first) {
        if (!first && stroke == null) return;
        Path path = new Path();
        path.moveTo(x, y);
        if (nextX != x || nextY != y) path.lineTo(nextX, nextY);
        boolean more = !lift;
        long time = first ? 1 : 12;
        stroke = first ? new GestureDescription.StrokeDescription(path, 0, time, more)
                : stroke.continueStroke(path, 0, time, more);
        x = nextX;
        y = nextY;
        moved = false;
        busy = dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(), new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription g) {
                busy = false;
                if (!more) stroke = null;
                else if (lift || moved) piece(false);
            }

            @Override public void onCancelled(GestureDescription g) {
                busy = false;
                stroke = null;
            }
        }, null);
        if (!busy) stroke = null;
    }

    private void scroll(Wire.Scroll w) {
        if (stroke != null || busy) return;
        Point s = screen();
        float sx = at(w.x, s.x), sy = at(w.y, s.y);
        Path path = new Path();
        path.moveTo(sx, sy);
        path.lineTo(clamp(sx + w.dx, s.x), clamp(sy + w.dy, s.y));
        busy = dispatchGesture(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 60)).build(), new GestureResultCallback() {
                    @Override public void onCompleted(GestureDescription g) {
                        busy = false;
                    }

                    @Override public void onCancelled(GestureDescription g) {
                        busy = false;
                    }
                }, null);
    }

    private static float clamp(float v, int size) {
        return Math.max(0, Math.min(size - 1, v));
    }

    private void type(String text) {
        if (Build.VERSION.SDK_INT >= 33 && getInputMethod() != null
                && getInputMethod().getCurrentInputConnection() != null) {
            getInputMethod().getCurrentInputConnection().commitText(text, 1, null);
            return;
        }
        edit(text, 0);
    }

    /** Before Android 13: replaces the text around the cursor. */
    private void edit(String insert, int remove) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        AccessibilityNodeInfo f = root == null ? null : root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f == null || !f.isEditable()) return;
        String now = f.isShowingHintText() || f.getText() == null ? "" : f.getText().toString();
        int from = f.getTextSelectionStart(), to = f.getTextSelectionEnd();
        if (from < 0 || to < from || to > now.length()) from = to = now.length();
        if (from == to) from = Math.max(0, from - remove);
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                now.substring(0, from) + insert + now.substring(to));
        f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
        Bundle cursor = new Bundle();
        cursor.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, from + insert.length());
        cursor.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, from + insert.length());
        f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, cursor);
    }

    private void key(Wire.Key k) {
        switch (k.usage) {
            case BACK:
            case ESCAPE: performGlobalAction(GLOBAL_ACTION_BACK); return;
            case HOME: performGlobalAction(GLOBAL_ACTION_HOME); return;
            case RECENTS: performGlobalAction(GLOBAL_ACTION_RECENTS); return;
            case SHADE: performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS); return;
            case LOCK: performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN); return;
            default:
        }
        int code = k.usage == ENTER ? KeyEvent.KEYCODE_ENTER : k.usage == BACKSPACE ? KeyEvent.KEYCODE_DEL
                : k.usage == TAB ? KeyEvent.KEYCODE_TAB : k.usage == DELETE ? KeyEvent.KEYCODE_FORWARD_DEL
                : k.usage == LEFT ? KeyEvent.KEYCODE_DPAD_LEFT : k.usage == RIGHT ? KeyEvent.KEYCODE_DPAD_RIGHT
                : k.usage == UP ? KeyEvent.KEYCODE_DPAD_UP : k.usage == DOWN ? KeyEvent.KEYCODE_DPAD_DOWN : 0;
        if (code == 0) return;
        if (Build.VERSION.SDK_INT >= 33 && getInputMethod() != null
                && getInputMethod().getCurrentInputConnection() != null) {
            getInputMethod().getCurrentInputConnection().sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
            getInputMethod().getCurrentInputConnection().sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
        } else if (code == KeyEvent.KEYCODE_DEL) {
            edit("", 1);
        } else if (code == KeyEvent.KEYCODE_ENTER) {
            edit("\n", 0);
        }
    }

    // ---- clipboard ----------------------------------------------------------------------------

    /**
     * Android does not tell background apps that something was copied, so look for the signs of
     * it: a press on Copy or Cut, or the system's own "copied" bubble.
     */
    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        boolean copied = false;
        switch (e.getEventType()) {
            case AccessibilityEvent.TYPE_VIEW_CLICKED:
                copied = isCopy(e.getContentDescription());
                for (CharSequence t : e.getText()) copied |= isCopy(t);
                break;
            case AccessibilityEvent.TYPE_WINDOWS_CHANGED:
                copied = bubbleSaysMore();
                LinkService l = LinkService.get();
                if (l != null) l.pages.changed();
                break;
            case AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED:
                copied = SYSTEM_UI.contentEquals("" + e.getPackageName()) && bubbleSaysMore();
                break;
            default:
                // Phones without the bubble say it in a short message instead.
                for (CharSequence t : e.getText()) copied |= saysCopied(t);
        }
        if (copied) noteCopied(150);
    }

    /**
     * Android 13 and later show what was copied in a corner of the screen. Something copied while
     * that is still up only changes its text, so its text is watched, but only for so long.
     */
    private boolean bubbleSaysMore() {
        String now = bubble();
        if (now == null ? bubble == null : now.equals(bubble)) return false;
        if (now == null || bubble == null) {
            AccessibilityServiceInfo i = getServiceInfo();
            i.eventTypes = now == null ? i.eventTypes & ~AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                    : i.eventTypes | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;
            setServiceInfo(i);
        }
        bubble = now;
        return now != null;
    }

    /** What the bubble says; null without one. */
    private String bubble() {
        for (AccessibilityWindowInfo w : getWindows()) {
            if (w.getType() != AccessibilityWindowInfo.TYPE_SYSTEM) continue;
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null || root.findAccessibilityNodeInfosByViewId(SYSTEM_UI + ":id/clipboard_ui").isEmpty()) continue;
            StringBuilder b = new StringBuilder();
            for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByViewId(SYSTEM_UI + ":id/text_preview")) b.append(n.getText());
            return b.toString();
        }
        return null;
    }

    private boolean saysCopied(CharSequence t) {
        if (t == null || t.length() > 80) return false;
        String s = t.toString().toLowerCase(Locale.ROOT);
        // Not "clipboard": Android's own "AnyPhone pasted from your clipboard" follows each reading.
        return s.contains("copied");
    }

    /** Also "Copy link", "Copy text" and the like. */
    private boolean isCopy(CharSequence t) {
        if (t == null || t.length() > 40) return false;
        String s = t.toString().trim().toLowerCase();
        return s.startsWith(getString(android.R.string.copy).toLowerCase())
                || s.equals(getString(android.R.string.cut).toLowerCase());
    }

    /** The helper noticed a picture, which only a window of ours may read. */
    static void pictureCopied() {
        TouchService t = running;
        LinkService l = LinkService.get();
        if (t != null && l != null) t.glance(l);
    }

    private void noteCopied(long after) {
        LinkService link = LinkService.get();
        // The helper is told by Android itself and disturbs nothing.
        if (link != null && link.extra.isOn()) return;
        long now = System.currentTimeMillis();
        // One copy shows up as a press, a bubble and a message. Reading takes the focus from what
        // is being typed into, so once has to do.
        if (now - copiedAt < 1500) return;
        copiedAt = now;
        LinkService l = LinkService.get();
        if (l != null) l.main.postDelayed(() -> glance(l), after);
    }

    /**
     * Only a focused window may read the clipboard: take the focus with an invisible one, read,
     * and give it back, all within a few hundredths of a second.
     */
    private void glance(LinkService l) {
        WindowManager w = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(1, 1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
                PixelFormat.TRANSLUCENT);
        View v = new View(this) {
            boolean done;

            @Override public void onWindowFocusChanged(boolean has) {
                super.onWindowFocusChanged(has);
                if (!has || done) return;
                done = true;
                l.clips.read(getContext());
                post(() -> remove(w, this));
            }
        };
        v.setFocusable(true);
        w.addView(v, p);
        // Normally a few hundredths of a second; a busy phone may take far longer to hand over.
        l.main.postDelayed(() -> remove(w, v), 2500);
    }

    private static void remove(WindowManager w, View v) {
        if (v.isAttachedToWindow()) w.removeView(v);
    }
}
