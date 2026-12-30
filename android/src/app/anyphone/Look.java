// android/src/app/anyphone/Look.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.animation.PathInterpolator;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

/** The rules of DESIGN.md: colours, type, and the pieces every screen is made of. */
final class Look {
    static final PathInterpolator OUT = new PathInterpolator(0.23f, 1, 0.32f, 1);
    static final int SIGNAL = 0xFFC8181E;
    private static Typeface bold, regular, mono;
    final int ink, onInk, soft, paper, module, inset, line, edge, signalText;
    final Activity a;
    private final float dp;

    Look(Activity a) {
        this(a, (a.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES);
    }

    /** {@code dark}: also by day, for what lies on a camera picture or on black. */
    Look(Activity a, boolean dark) {
        this.a = a;
        dp = a.getResources().getDisplayMetrics().density;
        ink = dark ? 0xFFF5F3EE : 0xFF12110F;
        onInk = dark ? 0xFF000000 : 0xFFF3F0E9;
        soft = dark ? 0xFFA8A49B : 0xFF5C5850;
        paper = dark ? 0xFF000000 : 0xFFF3F0E9;
        module = dark ? 0xFF151514 : 0xFFFCFAF6;
        inset = dark ? 0xFF262523 : 0xFFE6E2D8;
        line = dark ? 0xFF2B2A28 : 0xFFD5D0C4;
        edge = dark ? 0xFF7C786F : 0xFF7E796E;
        signalText = dark ? 0xFFFF6B63 : 0xFFB8141A;
        type(a);
    }

    private static void type(Context c) {
        if (bold != null) return;
        regular = Typeface.createFromAsset(c.getAssets(), "fonts/SpaceGrotesk-Regular.ttf");
        mono = Typeface.createFromAsset(c.getAssets(), "fonts/SpaceMono-Regular.ttf");
        bold = Typeface.createFromAsset(c.getAssets(), "fonts/SpaceGrotesk-Bold.ttf");
    }

    int px(float v) {
        return Math.round(v * dp);
    }

    // ---- words ----------------------------------------------------------------------------------

    private TextView words(String s, Typeface face, float size, int color) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTypeface(face);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        return t;
    }

    TextView display(String s) {
        TextView t = words(s, bold, 28, ink);
        t.setAccessibilityHeading(true);
        return t;
    }

    /** Names a group, or asks the question on a sheet. */
    TextView heading(String s) {
        TextView t = words(s, bold, 20, ink);
        t.setAccessibilityHeading(true);
        return t;
    }

    TextView readout(String s, float size) {
        TextView t = words(s, bold, size, ink);
        t.setFontFeatureSettings("tnum");
        return t;
    }

    TextView name(String s) {
        return words(s, bold, 16, ink);
    }

    TextView body(String s) {
        TextView t = words(s, regular, 16, soft);
        t.setLineSpacing(px(3), 1);
        return t;
    }

    TextView label(String s) {
        return words(s, regular, 14, ink);
    }

    TextView meta(String s) {
        return words(s, mono, 13, soft);
    }

    // ---- grounds --------------------------------------------------------------------------------

    private GradientDrawable shape(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius * dp);
        return d;
    }

    private static int mix(int a, int b, float f) {
        int r = 0xFF;
        for (int s = 16; s >= 0; s -= 8) r = r << 8 | Math.round((a >> s & 255) * (1 - f) + (b >> s & 255) * f);
        return r;
    }

    /** Default, pressed, and with the keyboard on it: a ring in the colour of the words. */
    Drawable ground(int fill, int words, float radius) {
        GradientDrawable d = shape(fill, radius);
        d.setColor(new ColorStateList(new int[][] {{android.R.attr.state_pressed}, {android.R.attr.state_hovered}, {}},
                new int[] {mix(fill, words, 0.15f), mix(fill, words, 0.08f), fill}));
        GradientDrawable ring = shape(0, Math.max(0, radius - 3));
        ring.setStroke(px(2), new ColorStateList(new int[][] {{android.R.attr.state_focused}, {}}, new int[] {words, 0}));
        LayerDrawable both = new LayerDrawable(new Drawable[] {d, ring});
        both.setLayerInset(1, px(3), px(3), px(3), px(3));
        return both;
    }

    static LinearLayout.LayoutParams wide() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    LinearLayout column() {
        LinearLayout l = new LinearLayout(a);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    LinearLayout row() {
        LinearLayout l = new LinearLayout(a);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    /** What stands in a module, 16 inside. */
    LinearLayout module() {
        LinearLayout l = column();
        l.setBackground(shape(module, 16));
        l.setPadding(px(16), px(16), px(16), px(16));
        return l;
    }

    View gap(float height) {
        View v = new View(a);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, px(height)));
        return v;
    }

    /** Takes the height that is left, so that nothing below it hangs in the middle. */
    View rest() {
        View v = new View(a);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, 0, 1));
        return v;
    }

    // ---- to press -------------------------------------------------------------------------------

    enum Kind { SOLID, QUIET, CRITICAL }

    /** 56 high, which a thumb hits without aiming; round, as wide as it is given. */
    Button button(String label, Kind kind, Runnable press) {
        int fill = kind == Kind.SOLID ? ink : kind == Kind.CRITICAL ? SIGNAL : inset, words = kind == Kind.SOLID ? onInk : kind == Kind.CRITICAL ? 0xFFFFFFFF : ink;
        Button b = new Button(a);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTypeface(bold);
        b.setLetterSpacing(0);
        b.setTextColor(words);
        b.setBackground(ground(fill, words, 12));
        b.setStateListAnimator(null);
        b.setDefaultFocusHighlightEnabled(false);
        b.setMinHeight(px(56));
        b.setMinimumHeight(px(56));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(px(20), px(12), px(20), px(12));
        b.setOnClickListener(v -> press.run());
        springs(b);
        b.setLayoutParams(wide());
        return b;
    }

    /** Side by side, each as wide as the other. */
    LinearLayout pair(View left, View right) {
        LinearLayout r = row();
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1), g = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
        g.leftMargin = px(8);
        r.addView(left, l);
        r.addView(right, g);
        return r;
    }

    /**
     * Gives way under the finger at once and follows it back. Starts from wherever it is, so a
     * quick second tap turns it round instead of waiting.
     */
    @SuppressLint("ClickableViewAccessibility")
    void springs(View v) {
        v.setOnTouchListener((w, e) -> {
            int what = e.getActionMasked();
            if (what == MotionEvent.ACTION_DOWN) w.animate().scaleX(0.97f).scaleY(0.97f).setDuration(100).setInterpolator(OUT);
            else if (what == MotionEvent.ACTION_UP || what == MotionEvent.ACTION_CANCEL) w.animate().scaleX(1).scaleY(1).setDuration(200).setInterpolator(OUT);
            return false;
        });
    }

    private void pressable(View v, String description, Class<?> kind, Boolean checked, Runnable press) {
        v.setFocusable(true);
        v.setDefaultFocusHighlightEnabled(false);
        v.setContentDescription(description);
        v.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View w, AccessibilityNodeInfo n) {
                super.onInitializeAccessibilityNodeInfo(w, n);
                n.setClassName(kind.getName());
                if (checked != null) {
                    n.setCheckable(true);
                    n.setChecked(checked);
                }
            }
        });
        v.setOnClickListener(w -> press.run());
        springs(v);
    }

    ImageView symbol(int id, int color) {
        ImageView i = new ImageView(a);
        i.setImageResource(id);
        i.setImageTintList(ColorStateList.valueOf(color));
        return i;
    }

    private static LinearLayout.LayoutParams square(int side) {
        return new LinearLayout.LayoutParams(side, side);
    }

    /** One tile: symbol over name, both in the middle. Red while something runs because of it. */
    View action(int id, String label, String hint, boolean live, boolean enabled, Runnable press) {
        int fill = live ? SIGNAL : module, words = live ? 0xFFFFFFFF : ink;
        LinearLayout t = column();
        t.setGravity(Gravity.CENTER);
        t.setPadding(px(8), px(12), px(8), px(12));
        t.setBackground(ground(fill, words, 16));
        t.addView(symbol(id, words), square(px(24)));
        t.addView(gap(8));
        TextView n = label(label);
        n.setTextColor(words);
        n.setGravity(Gravity.CENTER);
        t.addView(n, wide());
        TextView what = meta(hint);
        what.setTypeface(n.getTypeface());
        what.setTextColor(live ? words : soft);
        what.setGravity(Gravity.CENTER);
        t.addView(gap(2));
        t.addView(what, wide());
        pressable(t, label, Button.class, null, press);
        t.setEnabled(enabled);
        t.setAlpha(enabled ? 1 : 0.38f);
        return t;
    }

    /** Name and one line on the left, whatever belongs to it at the right end. */
    private LinearLayout line(View front, View name, View detail, View end) {
        LinearLayout r = row();
        r.setMinimumHeight(px(64));
        r.setPadding(px(8), px(10), px(8), px(10));
        r.setBackground(ground(module, ink, 8));
        if (front != null) {
            LinearLayout.LayoutParams f = square(px(48));
            f.setMarginEnd(px(12));
            r.addView(front, f);
        }
        LinearLayout both = column();
        both.addView(name, wide());
        both.addView(gap(2));
        both.addView(detail, wide());
        r.addView(both, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        r.addView(end);
        return r;
    }

    /** What the Mac may use, and whether it does. */
    View setting(String title, String what, boolean on, Runnable press) {
        View knob = new View(a), track = new View(a);
        track.setBackground(on ? shape(ink, 12) : outline());
        knob.setBackground(shape(on ? onInk : edge, 8));
        FrameLayout both = new FrameLayout(a);
        both.addView(track, new FrameLayout.LayoutParams(px(44), px(24)));
        FrameLayout.LayoutParams k = new FrameLayout.LayoutParams(px(16), px(16), Gravity.CENTER_VERTICAL);
        k.leftMargin = px(on ? 24 : 4);
        both.addView(knob, k);
        LinearLayout.LayoutParams e = new LinearLayout.LayoutParams(px(44), px(24));
        e.setMarginStart(px(16));
        both.setLayoutParams(e);
        TextView detail = label(what);
        detail.setTextColor(soft);
        View r = line(null, name(title), detail, both);
        pressable(r, title, Switch.class, on, press);
        return r;
    }

    /** A Mac: its picture, its name, and whether it is there. */
    View device(int id, String name, String state, boolean here, Runnable press) {
        ImageView picture = symbol(id, here ? ink : edge);
        picture.setBackground(shape(inset, 8));
        picture.setPadding(px(12), px(12), px(12), px(12));
        ImageView next = symbol(R.drawable.ic_next, soft);
        LinearLayout.LayoutParams e = square(px(24));
        e.setMarginStart(px(12));
        next.setLayoutParams(e);
        TextView n = name(name), detail = label(state);
        n.setMaxLines(2);
        detail.setTextColor(soft);
        View r = line(picture, n, detail, next);
        pressable(r, name + ", " + state, Button.class, null, press);
        return r;
    }

    /** Rows of one group on one ground, with hairlines between them. */
    LinearLayout group(java.util.List<View> rows) {
        LinearLayout m = column();
        m.setBackground(shape(module, 16));
        m.setPadding(px(8), px(8), px(8), px(8));
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) {
                View l = new View(a);
                l.setBackgroundColor(line);
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(px(1), 1));
                p.setMargins(px(8), 0, px(8), 0);
                m.addView(l, p);
            }
            m.addView(rows.get(i), wide());
        }
        return m;
    }

    private Drawable outline() {
        GradientDrawable d = shape(0, 12);
        d.setStroke(Math.max(px(1.5f), 1), edge);
        return d;
    }

    /** Room for a code, in two groups of four. {@code done} gets it with the last digit. */
    EditText digits(String hint, java.util.function.Consumer<String> done) {
        EditText e = field(hint);
        e.setInputType(android.text.InputType.TYPE_CLASS_PHONE);
        e.setTypeface(bold);
        e.setTextSize(32);
        e.setFontFeatureSettings("tnum");
        e.setGravity(Gravity.CENTER);
        e.setMinHeight(px(80));
        e.setHintTextColor(edge);
        e.addTextChangedListener(new android.text.TextWatcher() {
            private boolean mine;

            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override public void afterTextChanged(android.text.Editable s) {
                if (mine) return;
                String d = s.toString().replaceAll("\\D", "");
                if (d.length() > 8) d = d.substring(0, 8);
                mine = true;
                s.replace(0, s.length(), d.length() > 4 ? d.substring(0, 4) + " " + d.substring(4) : d);
                mine = false;
                if (d.length() == 8) done.accept(d);
            }
        });
        return e;
    }

    EditText field(String hint) {
        EditText e = new EditText(a);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setTextSize(16);
        e.setTypeface(regular);
        e.setTextColor(ink);
        e.setHintTextColor(soft);
        GradientDrawable d = shape(module, 16);
        d.setStroke(px(1.5f), new ColorStateList(new int[][] {{android.R.attr.state_focused}, {}}, new int[] {ink, edge}));
        e.setBackground(d);
        e.setMinHeight(px(56));
        e.setPadding(px(16), px(12), px(16), px(12));
        e.setLayoutParams(wide());
        return e;
    }
}
