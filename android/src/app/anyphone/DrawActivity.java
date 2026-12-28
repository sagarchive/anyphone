// android/src/app/anyphone/DrawActivity.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Draws a sketch, or on a picture the Mac sent, with a finger or a pen. */
public final class DrawActivity extends Activity {
    private static final int[] COLORS = {0xFF1B1D22, 0xFFC5281C, 0xFF0B5CD6, 0xFF1B7F3B, 0xFFE0A100};
    private static final String[] NAMES = {"Black", "Red", "Blue", "Green", "Yellow"};
    private static final int LONGEST = 2400;
    private Wire.CaptureWanted mine;
    private Look look;
    private Sheet sheet;
    private boolean answered;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        mine = CaptureActivity.takeWanted();
        if (mine == null) {
            finish();
            return;
        }
        look = new Look(this);
        sheet = new Sheet(this, picture());
        LinearLayout all = new LinearLayout(this);
        all.setOrientation(LinearLayout.VERTICAL);
        all.setBackgroundColor(look.paper);
        all.addView(ends());
        all.addView(sheet, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        all.addView(colors());
        all.setOnApplyWindowInsetsListener((v, i) -> {
            android.graphics.Insets edge = Build.VERSION.SDK_INT >= 30
                    ? i.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()) : i.getSystemWindowInsets();
            v.setPadding(edge.left, edge.top, edge.right, edge.bottom);
            return i;
        });
        setContentView(all);
    }

    private Bitmap picture() {
        if (mine.picture == null) return null;
        try {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(mine.picture)), (d, info, s) -> {
                d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                int big = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
                if (big > LONGEST) d.setTargetSampleSize(Math.max(1, Math.round(big / (float) LONGEST)));
            });
        } catch (IOException e) {
            return null;
        }
    }

    /** Undo and Done stay in sight on the narrowest phone, away from the drawing hand. */
    private View ends() {
        LinearLayout row = look.pair(look.button("Undo", Look.Kind.QUIET, sheet::undo), look.button("Done", Look.Kind.SOLID, this::done));
        row.setPadding(look.px(16), look.px(8), look.px(16), look.px(8));
        return row;
    }

    private View colors() {
        LinearLayout row = new LinearLayout(this);
        row.setPadding(look.px(16), look.px(8), look.px(16), look.px(8));
        List<View> dots = new ArrayList<>();
        for (int i = 0; i < COLORS.length; i++) {
            int color = COLORS[i];
            View dot = new View(this);
            dot.setContentDescription(NAMES[i]);
            dot.setOnClickListener(v -> {
                sheet.color = color;
                for (View d : dots) mark(d, d == v);
            });
            dot.setTag(color);
            dots.add(dot);
            row.addView(dot, new LinearLayout.LayoutParams(0, look.px(48), 1));
            mark(dot, i == 0);
        }
        return row;
    }

    /** The chosen one has a ring, so it does not depend on telling colours apart. */
    private void mark(View dot, boolean chosen) {
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setColor(0);
        if (chosen) ring.setStroke(look.px(3), look.ink);
        GradientDrawable fill = new GradientDrawable();
        fill.setShape(GradientDrawable.OVAL);
        fill.setColor((int) dot.getTag());
        LayerDrawable both = new LayerDrawable(new android.graphics.drawable.Drawable[] {ring, fill});
        both.setLayerSize(0, look.px(40), look.px(40));
        both.setLayerSize(1, look.px(28), look.px(28));
        both.setLayerGravity(0, Gravity.CENTER);
        both.setLayerGravity(1, Gravity.CENTER);
        dot.setBackground(both);
        dot.setSelected(chosen);
    }

    private void done() {
        Bitmap b = sheet.result();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, out);
        CaptureActivity.answer(mine, out.toByteArray());
        answered = true;
        finish();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (!answered && !isChangingConfigurations()) CaptureActivity.answer(mine, null);
    }

    private static final class Line {
        final Path path = new Path();
        int color;
        float width;
    }

    /** Lines are kept in the picture's own measure, so turning the phone changes nothing. */
    private static final class Sheet extends View {
        int color = COLORS[0];
        private final Bitmap under;
        private final List<Line> lines = new ArrayList<>();
        private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Matrix toView = new Matrix(), toSheet = new Matrix();
        private float width = 1600, height = 2000, lastX, lastY;

        Sheet(Context c, Bitmap under) {
            super(c);
            this.under = under;
            if (under != null) {
                width = under.getWidth();
                height = under.getHeight();
            }
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeCap(Paint.Cap.ROUND);
            pen.setStrokeJoin(Paint.Join.ROUND);
            setContentDescription(under == null ? "Sheet to draw on" : "Picture to draw on");
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            float edge = 12 * getResources().getDisplayMetrics().density;
            toView.setRectToRect(new RectF(0, 0, width, height), new RectF(edge, edge, w - edge, h - edge), Matrix.ScaleToFit.CENTER);
            toView.invert(toSheet);
        }

        @Override protected void onDraw(Canvas c) {
            c.concat(toView);
            c.clipRect(0, 0, width, height);
            paint(c);
        }

        private void paint(Canvas c) {
            c.drawColor(0xFFFFFFFF);
            if (under != null) c.drawBitmap(under, 0, 0, null);
            for (Line l : lines) {
                pen.setColor(l.color);
                pen.setStrokeWidth(l.width);
                c.drawPath(l.path, pen);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float[] p = {e.getX(), e.getY()};
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    // Otherwise the pen arrives in steps of a whole screen refresh.
                    requestUnbufferedDispatch(e);
                    toSheet.mapPoints(p);
                    Line l = new Line();
                    l.color = color;
                    l.width = Math.max(width, height) / 280;
                    l.path.moveTo(p[0], p[1]);
                    l.path.lineTo(p[0] + 0.1f, p[1]);
                    lines.add(l);
                    lastX = p[0];
                    lastY = p[1];
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (lines.isEmpty()) break;
                    for (int i = 0; i < e.getHistorySize(); i++) add(e.getHistoricalX(i), e.getHistoricalY(i));
                    add(p[0], p[1]);
                    break;
                default:
            }
            invalidate();
            return true;
        }

        /** Through the middle between two points, so a quick line has no corners. */
        private void add(float x, float y) {
            float[] p = {x, y};
            toSheet.mapPoints(p);
            lines.get(lines.size() - 1).path.quadTo(lastX, lastY, (lastX + p[0]) / 2, (lastY + p[1]) / 2);
            lastX = p[0];
            lastY = p[1];
        }

        void undo() {
            if (!lines.isEmpty()) lines.remove(lines.size() - 1);
            invalidate();
        }

        Bitmap result() {
            Bitmap b = Bitmap.createBitmap((int) width, (int) height, Bitmap.Config.ARGB_8888);
            paint(new Canvas(b));
            return b;
        }
    }
}
