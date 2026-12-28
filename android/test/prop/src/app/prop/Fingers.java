// android/test/prop/src/app/prop/Fingers.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.prop;

import android.hardware.input.InputManager;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;

/**
 * Two fingers, which Android's own `input` command cannot do. Run by the shell:
 * CLASSPATH=... app_process / app.prop.Fingers x1 y1 x2 y2 toX1 toY1 toX2 toY2 milliseconds
 */
public final class Fingers {
    public static void main(String[] a) throws Exception {
        float[] n = new float[8];
        for (int i = 0; i < 8; i++) n[i] = Float.parseFloat(a[i]);
        int steps = Math.max(1, Integer.parseInt(a[8]) / 8);
        // The same call the `input` command makes; its class has moved over the years.
        Object manager;
        Method inject;
        try {
            Class<?> c = Class.forName("android.hardware.input.InputManagerGlobal");
            manager = c.getMethod("getInstance").invoke(null);
            inject = c.getMethod("injectInputEvent", InputEvent.class, int.class);
        } catch (ReflectiveOperationException older) {
            manager = InputManager.class.getMethod("getInstance").invoke(null);
            inject = InputManager.class.getMethod("injectInputEvent", InputEvent.class, int.class);
        }
        long down = SystemClock.uptimeMillis();
        int second = 1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT;
        for (int i = -2; i <= steps + 2; i++) {
            float at = Math.min(1, Math.max(0, i / (float) steps));
            int fingers = i == -2 || i == steps + 2 ? 1 : 2;
            int action = i == -2 ? MotionEvent.ACTION_DOWN : i == -1 ? MotionEvent.ACTION_POINTER_DOWN | second
                    : i == steps + 1 ? MotionEvent.ACTION_POINTER_UP | second : i == steps + 2 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            MotionEvent.PointerProperties[] who = new MotionEvent.PointerProperties[fingers];
            MotionEvent.PointerCoords[] where = new MotionEvent.PointerCoords[fingers];
            for (int f = 0; f < fingers; f++) {
                who[f] = new MotionEvent.PointerProperties();
                who[f].id = f;
                who[f].toolType = MotionEvent.TOOL_TYPE_FINGER;
                where[f] = new MotionEvent.PointerCoords();
                where[f].x = n[2 * f] + (n[4 + 2 * f] - n[2 * f]) * at;
                where[f].y = n[2 * f + 1] + (n[5 + 2 * f] - n[2 * f + 1]) * at;
                where[f].pressure = where[f].size = 1;
            }
            MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, fingers, who, where, 0, 0, 1, 1, 0, 0,
                    InputDevice.SOURCE_TOUCHSCREEN, 0);
            inject.invoke(manager, e, 0);
            e.recycle();
            if (i >= 0 && i < steps) Thread.sleep(8);
        }
    }
}
