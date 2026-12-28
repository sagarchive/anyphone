// android/src/app/anyphone/Storage.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.ContentUris;
import android.content.Intent;
import android.app.DownloadManager;
import android.app.PendingIntent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Size;
import java.io.File;
import java.io.IOException;

/** The phone's folders and photos, for browsing on the Mac. */
final class Storage {
    /** Asks for recent photos and videos instead of a folder. */
    private static final String PHOTOS = "photos:";
    private static final int MOST_PHOTOS = 2000;
    private final LinkService link;
    private final File root = Environment.getExternalStorageDirectory();

    Storage(LinkService link) {
        this.link = link;
    }

    /** Refuses anything that leads outside shared storage, such as "../../data". */
    private File inside(String path) throws IOException {
        File f = new File(root, path).getCanonicalFile();
        String base = root.getCanonicalPath();
        if (!f.getPath().equals(base) && !f.getPath().startsWith(base + "/")) throw new IOException("not allowed");
        return f;
    }

    void list(Wire.ListWanted w) {
        Wire.Listing l = new Wire.Listing();
        l.request = w.request;
        try {
            if (PHOTOS.equals(w.path)) photos(l); else folder(l, inside(w.path));
        } catch (IOException | SecurityException e) {
            l.error = e.getMessage();
        }
        link.tell(l);
    }

    /** Android 10 does not know "all files" yet and has the older permission instead. */
    static boolean isAllowed(android.content.Context c) {
        return android.os.Build.VERSION.SDK_INT >= 30 ? Environment.isExternalStorageManager()
                : c.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private void folder(Wire.Listing l, File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            l.error = isAllowed(link) ? "This folder cannot be opened"
                    : "Allow file access in AnyPhone on the phone";
            return;
        }
        for (File f : files) {
            if (f.isHidden()) continue;
            Wire.Entry e = new Wire.Entry();
            e.name = f.getName();
            e.folder = f.isDirectory();
            e.size = e.folder ? 0 : f.length();
            e.modifiedMs = f.lastModified();
            l.entries.add(e);
        }
    }

    private void photos(Wire.Listing l) {
        String[] columns = {MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED};
        String where = MediaStore.Files.FileColumns.MEDIA_TYPE + " IN (1,3)";
        String base = root.getPath() + "/";
        try (Cursor c = link.getContentResolver().query(MediaStore.Files.getContentUri("external"), columns, where,
                null, MediaStore.MediaColumns.DATE_MODIFIED + " DESC")) {
            while (c != null && l.entries.size() < MOST_PHOTOS && c.moveToNext()) {
                String path = c.getString(0);
                if (path == null || !path.startsWith(base)) continue;
                Wire.Entry e = new Wire.Entry();
                e.name = path.substring(base.length());
                e.size = c.getLong(1);
                e.modifiedMs = c.getLong(2) * 1000;
                l.entries.add(e);
            }
        }
    }

    void fetch(Wire.Fetch f) {
        try {
            link.sendFile(inside(f.path), false);
        } catch (IOException e) {
            // Only a damaged request gets here; there is nothing to send.
        }
    }

    void remove(Wire.Remove r) {
        try {
            File f = inside(r.path);
            // Never a whole folder: one mistaken click on the Mac must not cost a photo library.
            if (f.isFile() && f.delete()) scan(f);
        } catch (IOException e) {
            // As above.
        }
    }

    void thumbnail(Wire.ThumbnailWanted w) {
        Wire.Thumbnail t = new Wire.Thumbnail();
        t.request = w.request;
        try {
            File f = inside(w.path);
            int px = Math.min(1024, Math.max(32, w.pixels));
            Bitmap b = load(f, new Size(px, px));
            if (b != null) t.jpeg = Media.jpeg(b, px);
        } catch (IOException | SecurityException e) {
            // An empty picture tells the Mac to show a plain icon.
        }
        link.tell(t);
    }

    private Bitmap load(File f, Size size) throws IOException {
        Uri files = MediaStore.Files.getContentUri("external");
        try (Cursor c = link.getContentResolver().query(files, new String[] {"_id", "media_type"},
                "_data=?", new String[] {f.getPath()}, null)) {
            if (c == null || !c.moveToFirst()) return null;
            boolean video = c.getInt(1) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
            Uri table = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            return link.getContentResolver().loadThumbnail(ContentUris.withAppendedId(table, c.getLong(0)), size, null);
        }
    }

    private void scan(File f) {
        MediaScannerConnection.scanFile(link, new String[] {f.getPath()}, null, null);
    }

    void arrived(Wire.FileDone d) {
        if (!d.incoming || d.error != null) return;
        scan(new File(d.path));
        PendingIntent open = PendingIntent.getActivity(link, 0,
                new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS), PendingIntent.FLAG_IMMUTABLE);
        link.getSystemService(NotificationManager.class).notify(d.path.hashCode(),
                new Notification.Builder(link, LinkService.ALERTS)
                        .setSmallIcon(R.drawable.ic_link)
                        .setContentTitle(d.name)
                        .setContentText("Received from your Mac")
                        .setContentIntent(open)
                        .setAutoCancel(true)
                        .build());
    }
}
