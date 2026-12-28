// android/src/app/anyphone/BindActivity.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.app.Activity;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;

/**
 * Lets Android ask whether AnyPhone may show a widget. Nothing of its own to see: Android answers
 * only activities, and needs to know who asks.
 */
public final class BindActivity extends Activity {
    private static Wire.WidgetShow wanted;
    private static ComponentName provider;
    private Wire.WidgetShow mine;
    private int widget;

    static void open(LinkService link, Wire.WidgetShow w, ComponentName name) {
        wanted = w;
        provider = name;
        link.ask(new Intent(link, BindActivity.class), "Show widgets on your Mac?", "Tap to allow it");
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        mine = wanted;
        wanted = null;
        if (mine == null) {
            finish();
            return;
        }
        widget = new AppWidgetHost(this, Widgets.HOST).allocateAppWidgetId();
        startActivityForResult(new Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widget)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, provider), 1);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        LinkService l = LinkService.get();
        if (l != null && result == RESULT_OK) l.widgets.show(mine, widget);
        else new AppWidgetHost(this, Widgets.HOST).deleteAppWidgetId(widget);
        if (l != null && result != RESULT_OK) l.widgets.refused(mine.slot);
        finish();
    }
}
