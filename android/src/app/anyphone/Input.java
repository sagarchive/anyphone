// android/src/app/anyphone/Input.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Point;
import android.hardware.input.InputManager;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseIntArray;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;

/** Mouse and keyboard as if they were plugged into the phone, on any of its screens. */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi"})
final class Input {
    /** InputEventInjectionSync.NONE: do not wait for the app to react. */
    private static final int NO_WAIT = 0;
    private static final SparseIntArray KEYS = new SparseIntArray();

    static {
        // USB key numbers to Android's.
        for (int i = 0; i < 26; i++) KEYS.put(0x04 + i, KeyEvent.KEYCODE_A + i);
        for (int i = 0; i < 9; i++) KEYS.put(0x1E + i, KeyEvent.KEYCODE_1 + i);
        KEYS.put(0x27, KeyEvent.KEYCODE_0);
        KEYS.put(0x28, KeyEvent.KEYCODE_ENTER);
        KEYS.put(0x29, KeyEvent.KEYCODE_ESCAPE);
        KEYS.put(0x2A, KeyEvent.KEYCODE_DEL);
        KEYS.put(0x2B, KeyEvent.KEYCODE_TAB);
        KEYS.put(0x2C, KeyEvent.KEYCODE_SPACE);
        KEYS.put(0x4C, KeyEvent.KEYCODE_FORWARD_DEL);
        KEYS.put(0x4F, KeyEvent.KEYCODE_DPAD_RIGHT);
        KEYS.put(0x50, KeyEvent.KEYCODE_DPAD_LEFT);
        KEYS.put(0x51, KeyEvent.KEYCODE_DPAD_DOWN);
        KEYS.put(0x52, KeyEvent.KEYCODE_DPAD_UP);
        KEYS.put(0xF001, KeyEvent.KEYCODE_BACK);
        KEYS.put(0xF002, KeyEvent.KEYCODE_HOME);
        KEYS.put(0xF003, KeyEvent.KEYCODE_APP_SWITCH);
        KEYS.put(0xF004, KeyEvent.KEYCODE_NOTIFICATION);
        KEYS.put(0xF005, KeyEvent.KEYCODE_SLEEP);
        KEYS.put(0xF006, KeyEvent.KEYCODE_WAKEUP);
    }

    private final InputManager manager;
    private final Method inject, setDisplay;
    private final KeyCharacterMap letters = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
    private long down;

    Input(Context c) throws ReflectiveOperationException {
        manager = c.getSystemService(InputManager.class);
        inject = InputManager.class.getMethod("injectInputEvent", InputEvent.class, int.class);
        setDisplay = InputEvent.class.getMethod("setDisplayId", int.class);
    }

    void act(Wire.Record r, Panes screens, ShellClips clips) {
        if (r instanceof Wire.Pointer) {
            Wire.Pointer p = (Wire.Pointer) r;
            pointer(p, screens.display(p.stream), screens.size(p.stream));
        } else if (r instanceof Wire.Scroll) {
            Wire.Scroll w = (Wire.Scroll) r;
            scroll(w, screens.display(w.stream), screens.size(w.stream));
        } else if (r instanceof Wire.Key) {
            Wire.Key k = (Wire.Key) r;
            key(k, screens.display(k.stream));
        } else if (r instanceof Wire.Typed) {
            Wire.Typed t = (Wire.Typed) r;
            type(t.text, screens.display(t.stream), clips);
        }
    }

    private static float at(int v, int size) {
        return Math.min(size - 1, v * (float) size / 65535f);
    }

    private void pointer(Wire.Pointer p, int display, Point size) {
        if (display < 0) return;
        long now = SystemClock.uptimeMillis();
        int action;
        switch (p.phase) {
            case Down:
                down = now;
                action = MotionEvent.ACTION_DOWN;
                break;
            case Move: action = MotionEvent.ACTION_MOVE; break;
            case Up: action = MotionEvent.ACTION_UP; break;
            case Cancel: action = MotionEvent.ACTION_CANCEL; break;
            default: return;
        }
        MotionEvent e = MotionEvent.obtain(down, now, action, at(p.x, size.x), at(p.y, size.y),
                p.phase == Wire.PointerPhase.Up ? 0 : 1, 1, 0, 1, 1, 0, 0);
        e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        send(e, display);
        e.recycle();
    }

    private void scroll(Wire.Scroll w, int display, Point size) {
        if (display < 0) return;
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties[] who = {new MotionEvent.PointerProperties()};
        who[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords[] where = {new MotionEvent.PointerCoords()};
        where[0].x = at(w.x, size.x);
        where[0].y = at(w.y, size.y);
        // One wheel step moves about a finger's width.
        where[0].setAxisValue(MotionEvent.AXIS_VSCROLL, w.dy / 100f);
        where[0].setAxisValue(MotionEvent.AXIS_HSCROLL, -w.dx / 100f);
        MotionEvent e = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, who, where, 0, 0, 1, 1, 0, 0,
                InputDevice.SOURCE_MOUSE, 0);
        send(e, display);
        e.recycle();
    }

    private void key(Wire.Key k, int display) {
        int code = KEYS.get(k.usage, 0);
        if (code == 0 || display < 0 || !k.down) return;
        press(code, (k.modifiers & 1) != 0 ? KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON : 0, display);
    }

    /** {@code with}: held at the same time, such as {@link KeyEvent#META_CTRL_ON}. */
    void press(int code, int with, int display) {
        long now = SystemClock.uptimeMillis();
        for (int action : new int[] {KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) {
            send(new KeyEvent(now, now, action, code, 0, with, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD), display);
        }
    }

    private void type(String text, int display, ShellClips clips) {
        if (display < 0) return;
        KeyEvent[] events = letters.getEvents(text.toCharArray());
        if (events == null) {
            // A keyboard has no keys for these: accents, other scripts, emoji.
            clips.paste(text, display, this);
            return;
        }
        for (KeyEvent e : events) send(e, display);
    }

    private void send(InputEvent e, int display) {
        try {
            setDisplay.invoke(e, display);
            inject.invoke(manager, e, NO_WAIT);
            if (Log.isLoggable(LinkService.TAG, Log.DEBUG)) Log.d(LinkService.TAG, "input on display " + display);
        } catch (ReflectiveOperationException x) {
            Log.w(LinkService.TAG, "input", x);
        }
    }
}
