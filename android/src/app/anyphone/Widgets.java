// android/src/app/anyphone/Widgets.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.app.Presentation;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.ColorDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseArray;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.FrameLayout;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * This phone's widgets on the Mac's desktop. Each lives on a small display of its own that nobody
 * sees, so it works like on the home screen, lists and all, and only finished pictures travel.
 */
final class Widgets {
    static final int HOST = 4150;
    /** A clock with seconds must not turn into a film. */
    private static final long BETWEEN = 500;
    private final LinkService link;
    private final AppWidgetManager manager;
    private final SparseArray<Slot> slots = new SparseArray<>();
    private Host host;

    Widgets(LinkService link) {
        this.link = link;
        manager = AppWidgetManager.getInstance(link);
    }

    /** Android's default host shows its own error text for widgets that crash; the rest is standard. */
    private static final class Host extends AppWidgetHost {
        Host(Context c) {
            super(c, HOST);
        }
    }

    private static final class Slot {
        int widget;
        VirtualDisplay display;
        Presentation window;
        ImageReader pictures;
        AppWidgetHostView view;
        byte[] last;
        long sentAt;
        boolean isWaiting;
    }

    void list() {
        Wire.Widgets all = new Wire.Widgets();
        float d = link.getResources().getDisplayMetrics().density;
        for (AppWidgetProviderInfo p : manager.getInstalledProviders()) {
            if ((p.widgetCategory & AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN) == 0) continue;
            Wire.Widget w = new Wire.Widget();
            w.id = p.provider.flattenToString();
            w.app = p.provider.getPackageName();
            w.name = p.loadLabel(link.getPackageManager());
            w.width = Math.max(110, Math.round(p.minWidth / d));
            w.height = Math.max(110, Math.round(p.minHeight / d));
            all.all.add(w);
        }
        link.tell(all);
    }

    void show(Wire.WidgetShow w) {
        show(w, 0);
    }

    void refused(int slot) {
        say(slot, "Not allowed on the phone.");
    }

    /** On the main thread. {@code bound}: the number Android's own question was about, or 0. */
    void show(Wire.WidgetShow w, int bound) {
        hide(w.slot);
        try {
            ComponentName name = ComponentName.unflattenFromString(w.id);
            if (name == null) throw new IllegalArgumentException("no such widget");
            if (host == null) {
                host = new Host(link);
                host.startListening();
            }
            Slot s = new Slot();
            s.widget = bound != 0 ? bound : host.allocateAppWidgetId();
            slots.put(w.slot, s);
            Bundle size = new Bundle();
            size.putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, w.width);
            size.putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, w.width);
            size.putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, w.height);
            size.putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, w.height);
            if (bound == 0 && !manager.bindAppWidgetIdIfAllowed(s.widget, name, size)) {
                hide(w.slot);
                say(w.slot, "Allow it on the phone.");
                BindActivity.open(link, w, name);
                return;
            }
            if (bound != 0) manager.updateAppWidgetOptions(bound, size);
            open(w, s, manager.getAppWidgetInfo(s.widget));
        } catch (RuntimeException e) {
            Log.w(LinkService.TAG, "widget", e);
            hide(w.slot);
            say(w.slot, "This widget does not work outside the home screen.");
        }
    }

    private void open(Wire.WidgetShow w, Slot s, AppWidgetProviderInfo about) {
        int scale = Math.max(1, Math.min(4, w.scale)), wide = w.width * scale, high = w.height * scale;
        s.pictures = ImageReader.newInstance(wide, high, PixelFormat.RGBA_8888, 2);
        s.pictures.setOnImageAvailableListener(r -> later(w.slot, s), link.main);
        s.display = link.getSystemService(DisplayManager.class).createVirtualDisplay("AnyPhone widget", wide, high, 160 * scale,
                s.pictures.getSurface(), DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
        s.window = new Presentation(link, s.display.getDisplay());
        s.window.getWindow().setType(WindowManager.LayoutParams.TYPE_PRIVATE_PRESENTATION);
        s.window.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        s.window.getWindow().setFormat(PixelFormat.TRANSLUCENT);
        s.view = host.createView(s.window.getContext(), s.widget, about);
        s.view.setPadding(0, 0, 0, 0);
        FrameLayout all = new FrameLayout(s.window.getContext());
        all.addView(s.view, new FrameLayout.LayoutParams(wide, high));
        s.window.setContentView(all);
        s.window.show();
    }

    private void later(int slot, Slot s) {
        if (s.isWaiting) return;
        s.isWaiting = true;
        link.main.postDelayed(() -> {
            s.isWaiting = false;
            if (slots.get(slot) == s) send(slot, s);
        }, Math.max(60, s.sentAt + BETWEEN - SystemClock.uptimeMillis()));
    }

    private void send(int slot, Slot s) {
        Bitmap b;
        try (Image i = s.pictures.acquireLatestImage()) {
            if (i == null) return;
            Image.Plane p = i.getPlanes()[0];
            int wide = p.getRowStride() / p.getPixelStride();
            Bitmap all = Bitmap.createBitmap(wide, i.getHeight(), Bitmap.Config.ARGB_8888);
            all.copyPixelsFromBuffer(p.getBuffer());
            b = wide == i.getWidth() ? all : Bitmap.createBitmap(all, 0, 0, i.getWidth(), i.getHeight());
        }
        s.sentAt = SystemClock.uptimeMillis();
        link.work.post(() -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
            byte[] png = out.toByteArray();
            if (Arrays.equals(png, s.last)) return;
            s.last = png;
            Wire.WidgetPicture w = new Wire.WidgetPicture();
            w.slot = slot;
            w.png = png;
            link.tell(w);
        });
    }

    private void say(int slot, String problem) {
        Wire.WidgetPicture w = new Wire.WidgetPicture();
        w.slot = slot;
        w.png = new byte[0];
        w.problem = problem;
        link.tell(w);
    }

    void tap(Wire.WidgetTap t) {
        Slot s = slots.get(t.slot);
        if (s == null || s.view == null) return;
        float x = t.x / 65535f * s.view.getWidth(), y = t.y / 65535f * s.view.getHeight();
        long now = SystemClock.uptimeMillis();
        for (int action : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent e = MotionEvent.obtain(now, now + (action == MotionEvent.ACTION_UP ? 40 : 0), action, x, y, 0);
            s.view.dispatchTouchEvent(e);
            e.recycle();
        }
    }

    void hide(int slot) {
        Slot s = slots.get(slot);
        slots.remove(slot);
        if (s == null) return;
        if (s.window != null) s.window.dismiss();
        if (s.display != null) s.display.release();
        if (s.pictures != null) s.pictures.close();
        host.deleteAppWidgetId(s.widget);
    }

    /** The Mac is gone; it asks again when it is back. */
    void hideAll() {
        while (slots.size() > 0) hide(slots.keyAt(0));
        if (host != null) host.stopListening();
        host = null;
    }
}
