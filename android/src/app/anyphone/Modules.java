// android/src/app/anyphone/Modules.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

/**
 * Equal tiles in rows, 8 apart: as many beside each other as have room for their names, always a
 * whole fraction of them, so that every row is full.
 */
final class Modules extends ViewGroup {
    private static final int GAP = 8, LEAST = 120, HIGH = 88;
    private int columns = 1, rowHeight;

    Modules(Context c) {
        super(c);
    }

    private int px(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private int edge(int column, int width) {
        return Math.round((width + px(GAP)) * column / (float) columns);
    }

    @Override protected void onMeasure(int w, int h) {
        int width = MeasureSpec.getSize(w), gap = px(GAP), n = getChildCount();
        // Large text needs wider tiles, and so fewer of them.
        float least = px(LEAST) * getResources().getConfiguration().fontScale - 1;
        columns = 1;
        for (int c = 2; c <= n; c++) if (n % c == 0 && (width + gap) / (float) c - gap >= least) columns = c;
        rowHeight = px(HIGH);
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < n; i++) {
                int wide = edge(i % columns + 1, width) - edge(i % columns, width) - gap;
                getChildAt(i).measure(MeasureSpec.makeMeasureSpec(wide, MeasureSpec.EXACTLY),
                        pass == 0 ? MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED) : MeasureSpec.makeMeasureSpec(rowHeight, MeasureSpec.EXACTLY));
                if (pass == 0) rowHeight = Math.max(rowHeight, getChildAt(i).getMeasuredHeight());
            }
        }
        int rows = (n + columns - 1) / columns;
        setMeasuredDimension(width, rowHeight * rows + gap * Math.max(rows - 1, 0));
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        for (int i = 0; i < getChildCount(); i++) {
            View v = getChildAt(i);
            int x = edge(i % columns, r - l), y = i / columns * (rowHeight + px(GAP));
            v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight());
        }
    }
}
