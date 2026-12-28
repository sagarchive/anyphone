// android/test/prop/src/app/prop/Cue.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.prop;

import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

/** Buttons of the message. */
public final class Cue extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        Bundle r = RemoteInput.getResultsFromIntent(i);
        Log.i(Stage.TAG, i.getStringExtra("what") + (r == null ? "" : ": " + r.getCharSequence("answer")));
    }
}
