// android/src/app/anyphone/ClipProvider.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;

/** Hands the picture on the clipboard to the app it is pasted into. */
public final class ClipProvider extends ContentProvider {
    static final String AUTHORITY = "app.anyphone.clip";

    /** A picture message on its way out, for Android's own sender. */
    static final String MESSAGE = "message.pdu";

    @Override public boolean onCreate() {
        return true;
    }

    @Override public String getType(Uri u) {
        return "clip.png".equals(u.getLastPathSegment()) ? "image/png" : "image/jpeg";
    }

    @Override public ParcelFileDescriptor openFile(Uri u, String mode) throws FileNotFoundException {
        String name = u.getLastPathSegment();
        if (!"r".equals(mode) || !("clip.png".equals(name) || "clip.jpeg".equals(name) || MESSAGE.equals(name))) {
            throw new FileNotFoundException();
        }
        return ParcelFileDescriptor.open(new File(getContext().getCacheDir(), name),
                ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) {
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
