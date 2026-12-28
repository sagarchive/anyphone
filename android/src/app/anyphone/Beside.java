// android/src/app/anyphone/Beside.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/** The Mac's mouse and keyboard while its pointer is on this phone's screen. */
final class Beside {
    static final int STREAM = 8;
    private static final int BACK = 0xF001, WAKE = 0xF006, RIGHT_BUTTON = 2;
    private final LinkService link;
    private View arrow;
    private WindowManager.LayoutParams place;

    Beside(LinkService link) {
        this.link = link;
    }

    static boolean is(Wire.Record r) {
        return r instanceof Wire.Pointer && ((Wire.Pointer) r).stream == STREAM || r instanceof Wire.Scroll && ((Wire.Scroll) r).stream == STREAM
                || r instanceof Wire.Key && ((Wire.Key) r).stream == STREAM || r instanceof Wire.Typed && ((Wire.Typed) r).stream == STREAM;
    }

    /** On the main thread. The rest of the way is the same as for the mirrored screen. */
    void act(Wire.Record r) {
        if (r instanceof Wire.Pointer) {
            Wire.Pointer p = (Wire.Pointer) r;
            if (p.phase == Wire.PointerPhase.Cancel) {
                hide();
                return;
            }
            show(p.x, p.y);
            if (p.phase == Wire.PointerPhase.Hover) return;
            if (p.buttons == RIGHT_BUTTON) {
                if (p.phase == Wire.PointerPhase.Down) press(BACK);
                return;
            }
            p.stream = Mirror.VIDEO;
        } else if (r instanceof Wire.Scroll) {
            ((Wire.Scroll) r).stream = Mirror.VIDEO;
        } else if (r instanceof Wire.Key) {
            ((Wire.Key) r).stream = Mirror.VIDEO;
        } else if (r instanceof Wire.Typed) {
            ((Wire.Typed) r).stream = Mirror.VIDEO;
        }
        pass(r);
    }

    private void press(int usage) {
        Wire.Key k = new Wire.Key();
        k.stream = Mirror.VIDEO;
        k.usage = usage;
        k.down = true;
        pass(k);
    }

    private void pass(Wire.Record r) {
        TouchService t = TouchService.get();
        if (!link.extra.pass(r) && t != null) t.act(r);
    }

    private void show(int x, int y) {
        TouchService t = TouchService.get();
        if (t == null) return;
        WindowManager w = (WindowManager) t.getSystemService(Context.WINDOW_SERVICE);
        Point s = new Point();
        t.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(s);
        boolean isNew = arrow == null;
        if (isNew) {
            press(WAKE);
            arrow = new Arrow(t);
            int size = Math.round(28 * t.getResources().getDisplayMetrics().density);
            place = new WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                            | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON, PixelFormat.TRANSLUCENT);
            place.gravity = Gravity.TOP | Gravity.LEFT;
            place.setTitle("AnyPhone pointer");
            place.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            if (Build.VERSION.SDK_INT >= 30) {
                place.setFitInsetsTypes(0);
                place.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            }
        }
        place.x = Math.round(x * (s.x - 1) / 65535f);
        place.y = Math.round(y * (s.y - 1) / 65535f);
        if (isNew) w.addView(arrow, place);
        else w.updateViewLayout(arrow, place);
    }

    /** The pointer went back, or the Mac is gone. */
    void hide() {
        if (arrow == null) return;
        if (arrow.isAttachedToWindow()) ((WindowManager) arrow.getContext().getSystemService(Context.WINDOW_SERVICE)).removeView(arrow);
        arrow = null;
    }

    private static final class Arrow extends View {
        private final Path shape = new Path();
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), edge = new Paint(Paint.ANTI_ALIAS_FLAG);

        Arrow(Context c) {
            super(c);
            float d = c.getResources().getDisplayMetrics().density;
            float[] corners = {1, 1, 1, 18, 5.5f, 14, 8.5f, 21, 11.5f, 19.7f, 8.6f, 13, 14.5f, 13};
            shape.moveTo(corners[0] * d, corners[1] * d);
            for (int i = 2; i < corners.length; i += 2) shape.lineTo(corners[i] * d, corners[i + 1] * d);
            shape.close();
            fill.setColor(Color.BLACK);
            edge.setColor(Color.WHITE);
            edge.setStyle(Paint.Style.STROKE);
            edge.setStrokeJoin(Paint.Join.ROUND);
            edge.setStrokeWidth(2.4f * d);
        }

        @Override protected void onDraw(Canvas c) {
            c.drawPath(shape, edge);
            c.drawPath(shape, fill);
        }
    }
}
