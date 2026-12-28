// android/src/app/anyphone/Segments.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** One block for each thing, filled for each that is done. */
final class Segments extends View {
    private final int done, all, color;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    Segments(Context c, int done, int all, int color) {
        super(c);
        this.done = done;
        this.all = all;
        this.color = color;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override protected void onDraw(Canvas c) {
        float dp = getResources().getDisplayMetrics().density, gap = 2 * dp, step = (getWidth() + gap) / all;
        for (int i = 0; i < all; i++) {
            paint.setColor(i < done ? color : color & 0xFFFFFF | 0x29000000);
            c.drawRoundRect(i * step, 0, (i + 1) * step - gap, getHeight(), 2 * dp, 2 * dp, paint);
        }
    }
}
