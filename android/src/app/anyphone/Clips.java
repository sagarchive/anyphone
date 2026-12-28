// android/src/app/anyphone/Clips.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** The clipboard, both ways. The engine decides what is new; this only reads and writes. */
final class Clips {
    static final int TEXT = 0, PNG = 1, JPEG = 2;
    private static final int MOST = 24 * 1024 * 1024;
    private final LinkService link;

    Clips(LinkService link) {
        this.link = link;
    }

    void arrived(Wire.ClipArrived c) {
        ClipData data;
        if (c.format == TEXT) {
            data = ClipData.newPlainText("From your Mac", new String(c.data, StandardCharsets.UTF_8));
        } else {
            String type = c.format == PNG ? "png" : "jpeg";
            File f = new File(link.getCacheDir(), "clip." + type);
            try {
                Files.write(f.toPath(), c.data);
            } catch (IOException e) {
                Log.w(LinkService.TAG, "clip", e);
                return;
            }
            // A new address each time, or apps show the previous picture from their cache.
            Uri u = Uri.parse("content://" + ClipProvider.AUTHORITY + "/" + System.nanoTime() + "/" + f.getName());
            data = new ClipData("From your Mac", new String[] {"image/" + type}, new ClipData.Item(u));
        }
        link.main.post(() -> link.getSystemService(ClipboardManager.class).setPrimaryClip(data));
    }

    /** Only works while one of our windows has the focus; Android hides the clipboard otherwise. */
    void read(Context focused) {
        ClipboardManager m = focused.getSystemService(ClipboardManager.class);
        ClipData d = m.getPrimaryClip();
        if (d == null || d.getItemCount() == 0) return;
        ClipDescription about = d.getDescription();
        Wire.ClipChanged c = new Wire.ClipChanged();
        c.concealed = isSecret(about);
        ClipData.Item item = d.getItemAt(0);
        if (item.getUri() != null && about.hasMimeType("image/*")) {
            c.format = about.hasMimeType("image/png") ? PNG : JPEG;
            Uri u = item.getUri();
            // Read now: the permission to see the picture ends with this window.
            try (InputStream in = focused.getContentResolver().openInputStream(u)) {
                c.data = readAll(in);
            } catch (IOException | SecurityException e) {
                Log.w(LinkService.TAG, "clip", e);
                return;
            }
        } else {
            CharSequence text = item.coerceToText(focused);
            if (text == null || text.length() == 0) return;
            c.data = text.toString().getBytes(StandardCharsets.UTF_8);
        }
        link.local(c);
    }

    /** Marked by the app that copied it, as password managers do. */
    static boolean isSecret(ClipDescription about) {
        String key = Build.VERSION.SDK_INT >= 33 ? ClipDescription.EXTRA_IS_SENSITIVE
                : "android.content.extra.IS_SENSITIVE";
        return about.getExtras() != null && about.getExtras().getBoolean(key);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        if (in == null) throw new IOException("no picture");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copy(in, out, MOST);
        return out.toByteArray();
    }

    static void copy(InputStream in, OutputStream out, long most) throws IOException {
        byte[] buf = new byte[1 << 16];
        long total = 0;
        for (int n; (n = in.read(buf)) > 0; ) {
            total += n;
            if (total > most) throw new IOException("too large");
            out.write(buf, 0, n);
        }
    }
}
