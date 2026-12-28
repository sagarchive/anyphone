// android/src/app/anyphone/ShareActivity.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Log;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** "Share, AnyPhone" from any app. */
public final class ShareActivity extends Activity {
    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinkService l = LinkService.get();
        Wire.Device mac = LinkService.connected();
        if (l == null || mac == null) {
            say("Your Mac is not connected");
        } else if (send(l, getIntent())) {
            say("Sending to " + mac.name);
        } else {
            say("This could not be read");
        }
        finish();
    }

    private void say(String text) {
        Toast.makeText(getApplicationContext(), text, Toast.LENGTH_SHORT).show();
    }

    private boolean send(LinkService l, Intent i) {
        ArrayList<Uri> files = new ArrayList<>();
        if (Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) {
            ArrayList<Uri> many = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (many != null) files.addAll(many);
        } else {
            Uri one = i.getParcelableExtra(Intent.EXTRA_STREAM);
            if (one != null) files.add(one);
        }
        if (!files.isEmpty()) {
            return send(this, l, files);
        }
        String text = i.getStringExtra(Intent.EXTRA_TEXT);
        if (text == null) return false;
        String trimmed = text.trim();
        if (trimmed.matches("https?://\\S+")) {
            Wire.Link w = new Wire.Link();
            w.url = trimmed;
            l.tell(w);
        } else {
            Wire.ClipChanged c = new Wire.ClipChanged();
            c.data = text.getBytes(StandardCharsets.UTF_8);
            l.local(c);
        }
        return true;
    }

    /** False if none could be read. Opened here, while this window still holds the right to read them; copied elsewhere. */
    static boolean send(Activity a, LinkService l, List<Uri> files) {
        boolean any = false;
        for (Uri u : files) {
            try {
                InputStream in = a.getContentResolver().openInputStream(u);
                String name = name(a, u);
                l.work.post(() -> copy(l, in, name));
                any = true;
            } catch (IOException | SecurityException e) {
                Log.w(LinkService.TAG, "share", e);
            }
        }
        return any;
    }

    private static String name(Activity a, Uri u) {
        try (Cursor c = a.getContentResolver().query(u, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (RuntimeException e) {
            // Some apps do not answer this question.
        }
        return u.getLastPathSegment() == null ? "file" : u.getLastPathSegment();
    }

    private static void copy(LinkService l, InputStream in, String name) {
        // A folder of its own, so the file keeps its name even if another has the same.
        File dir = new File(l.getCacheDir(), "share/" + System.nanoTime());
        File f = new File(dir, name.replace('/', '_'));
        if (!dir.mkdirs()) return;
        try (InputStream i = in; OutputStream out = new FileOutputStream(f)) {
            Clips.copy(i, out, Long.MAX_VALUE);
        } catch (IOException e) {
            Log.w(LinkService.TAG, "share", e);
            return;
        }
        l.sendFile(f, true);
    }
}
