// android/src/app/anyphone/ClipTile.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

public final class ClipTile extends TileService {
    @Override public void onStartListening() {
        Tile t = getQsTile();
        t.setState(LinkService.connected() == null ? Tile.STATE_UNAVAILABLE : Tile.STATE_INACTIVE);
        t.updateTile();
    }

    @Override public void onClick() {
        Intent i = new Intent(this, ClipActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE));
        } else {
            startActivityAndCollapse(i);
        }
    }
}
