// android/src/app/anyphone/Sheet.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.annotation.SuppressLint;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;

/**
 * Comes up from below, within reach of the thumb, with one question. It follows the finger, and
 * wherever it is let go it carries on from there: back up, or away.
 */
final class Sheet extends FrameLayout {
    private final LinearLayout body;
    private final View scrim, card;
    private final Runnable closed;
    private final Look look;
    private boolean isLeaving;
    private final int slop;
    private boolean isOnCard;
    private float from, began;
    private VelocityTracker speed;

    /** {@code buttons}: the strong one second; a third gets a line of its own. {@code closed}: called when it is gone, however that came. */
    Sheet(Look look, String over, String title, String words, Runnable closed, View... buttons) {
        super(look.a);
        this.look = look;
        this.closed = closed;
        slop = android.view.ViewConfiguration.get(look.a).getScaledTouchSlop();
        scrim = new View(look.a);
        scrim.setBackgroundColor(0x99000000);
        scrim.setAlpha(0);
        scrim.setOnClickListener(v -> close());
        scrim.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(scrim, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        body = look.column();
        body.setPadding(look.px(24), look.px(12), look.px(24), look.px(24));
        // What shows that it can be pulled.
        View handle = new View(look.a);
        GradientDrawable bar = new GradientDrawable();
        bar.setColor(look.edge);
        bar.setCornerRadius(look.px(2));
        handle.setBackground(bar);
        LinearLayout.LayoutParams middle = new LinearLayout.LayoutParams(look.px(32), look.px(4));
        middle.gravity = Gravity.CENTER_HORIZONTAL;
        middle.bottomMargin = look.px(16);
        body.addView(handle, middle);
        body.addView(look.heading(title));
        body.addView(look.gap(4));
        if (over != null) {
            android.widget.TextView t = look.label(over);
            t.setTextColor(look.soft);
            body.addView(t);
        }
        body.addView(look.gap(12));
        body.addView(look.body(words));
        body.addView(look.gap(24));
        body.addView(buttons.length >= 2 ? look.pair(buttons[0], buttons[1]) : buttons[0], Look.wide());
        if (buttons.length == 3) {
            body.addView(look.gap(8));
            body.addView(buttons[2], Look.wide());
        }
        ScrollView scroll = new ScrollView(look.a);
        scroll.addView(body);
        scroll.setVerticalScrollBarEnabled(false);
        GradientDrawable d = new GradientDrawable();
        d.setColor(look.paper == 0xFF000000 ? look.module : look.paper);
        float r = look.px(16);
        d.setCornerRadii(new float[] {r, r, r, r, 0, 0, 0, 0});
        scroll.setBackground(d);
        scroll.setClickable(true);
        scroll.setAccessibilityPaneTitle(title);
        card = scroll;
        addView(card, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
    }

    /** Over everything on the screen; {@code bottom}: what the navigation bar takes. */
    void open(FrameLayout in, int bottom) {
        body.setPadding(body.getPaddingLeft(), body.getPaddingTop(), body.getPaddingRight(), look.px(24) + bottom);
        in.addView(this, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        card.setVisibility(INVISIBLE);
        post(() -> {
            // No wider than a hand needs, on a tablet or a phone lying down.
            if (getWidth() > look.px(560)) {
                card.getLayoutParams().width = look.px(560);
                card.requestLayout();
            }
            card.setTranslationY(card.getHeight());
            card.setVisibility(VISIBLE);
            settle(0, 200);
        });
    }

    private void settle(float to, long time) {
        float whole = Math.max(card.getHeight(), 1);
        scrim.animate().alpha(1 - to / whole).setDuration(time).setInterpolator(Look.OUT);
        card.animate().translationY(to).setDuration(time).setInterpolator(Look.OUT).withEndAction(isLeaving ? this::gone : null);
    }

    private void gone() {
        if (getParent() != null) ((ViewGroup) getParent()).removeView(this);
        closed.run();
    }

    void close() {
        if (isLeaving) return;
        isLeaving = true;
        settle(card.getHeight(), 120);
    }

    /** Pulled down by more than a tremble, anywhere on it, also on a button: from here on it follows. */
    @Override public boolean onInterceptTouchEvent(MotionEvent e) {
        int what = e.getActionMasked();
        if (what == MotionEvent.ACTION_DOWN) {
            began = e.getY();
            isOnCard = began >= card.getTop() + card.getTranslationY() && e.getX() >= card.getLeft() && e.getX() < card.getRight();
            if (speed != null) speed.recycle();
            speed = VelocityTracker.obtain();
        }
        if (speed != null) speed.addMovement(e);
        if (what != MotionEvent.ACTION_MOVE || isLeaving || !isOnCard || card.getScrollY() > 0 || e.getY() - began <= slop) return false;
        card.animate().cancel();
        scrim.animate().cancel();
        from = began + slop - card.getTranslationY();
        follow(e);
        return true;
    }

    private void follow(MotionEvent e) {
        float y = Math.max(0, e.getY() - from);
        card.setTranslationY(y);
        scrim.setAlpha(1 - Math.min(y / Math.max(card.getHeight(), 1), 1));
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent e) {
        if (isLeaving || speed == null) return true;
        speed.addMovement(e);
        int what = e.getActionMasked();
        if (what == MotionEvent.ACTION_MOVE) {
            follow(e);
        } else if (what == MotionEvent.ACTION_UP || what == MotionEvent.ACTION_CANCEL) {
            if (what == MotionEvent.ACTION_UP) follow(e);
            speed.computeCurrentVelocity(1000);
            float v = what == MotionEvent.ACTION_UP ? speed.getYVelocity() : 0;
            // Where it was thrown counts, not only where it was let go.
            if (card.getTranslationY() + v * 0.15f > card.getHeight() * 0.4f) close();
            else settle(0, 200);
        }
        return true;
    }
}
