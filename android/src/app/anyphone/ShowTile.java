// android/src/app/anyphone/ShowTile.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** A tile in the quick settings: shows this screen on the Mac. */
public final class ShowTile extends TileService {
    @Override public void onStartListening() {
        Tile t = getQsTile();
        if (t == null) return;
        t.setState(LinkService.connected() == null ? Tile.STATE_UNAVAILABLE : Tile.STATE_INACTIVE);
        t.updateTile();
    }

    @Override public void onClick() {
        show(Mirror.VIDEO);
    }

    /** The Mac opens its window, which then asks for the pictures as always. */
    static void show(int stream) {
        LinkService l = LinkService.get();
        if (l == null) return;
        Wire.Show s = new Wire.Show();
        s.stream = stream;
        l.tell(s);
    }
}
