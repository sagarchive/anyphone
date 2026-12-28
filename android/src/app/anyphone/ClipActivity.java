// android/src/app/anyphone/ClipActivity.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.app.Activity;
import android.widget.Toast;

/** Sends the clipboard without the accessibility service: opened by the Quick Settings tile. */
public final class ClipActivity extends Activity {
    private boolean done;

    @Override public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        if (!has || done) return;
        done = true;
        LinkService l = LinkService.get();
        if (l != null && LinkService.connected() != null) l.clips.read(this);
        else Toast.makeText(this, "Your Mac is not connected", Toast.LENGTH_SHORT).show();
        finish();
    }
}
