// android/src/app/anyphone/HelperProvider.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.util.Log;
import java.io.IOException;

/**
 * The door for our own helper. Android itself says who is calling, so no password is needed, and it
 * lets the two share a socket only when one hands it to the other like this.
 */
public final class HelperProvider extends ContentProvider {
    static final String AUTHORITY = "app.anyphone.helper", LINK = "link", SETUP = "setup";

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (Binder.getCallingUid() != Process.SHELL_UID) throw new SecurityException("only for the helper");
        LinkService l = LinkService.get();
        if (l == null || !LINK.equals(method)) return null;
        // Starting it takes the setup, and the setup is something the user does.
        if (extras == null) return null;
        if (extras.getBoolean(SETUP)) l.extra.allow(true);
        if (!l.extra.isAllowed()) return null;
        // The helper makes the connection and keeps no copy of our end, so that it closes the moment
        // the helper is gone.
        extras.setClassLoader(ParcelFileDescriptor.class.getClassLoader());
        ParcelFileDescriptor ours = extras.getParcelable(LINK);
        if (ours == null) return null;
        try {
            l.extra.attach(ours);
            return new Bundle();
        } catch (IOException e) {
            Log.w(LinkService.TAG, "helper", e);
            return null;
        }
    }

    @Override public boolean onCreate() {
        return true;
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) {
        return null;
    }

    @Override public String getType(Uri u) {
        return null;
    }

    @Override public Uri insert(Uri u, ContentValues v) {
        return null;
    }

    @Override public int delete(Uri u, String s, String[] a) {
        return 0;
    }

    @Override public int update(Uri u, ContentValues v, String s, String[] a) {
        return 0;
    }
}
