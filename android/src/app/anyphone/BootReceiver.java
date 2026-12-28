// android/src/app/anyphone/BootReceiver.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Back in touch after a restart or an update, without opening the app. */
public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        LinkService.start(c);
    }
}
