// android/src/app/anyphone/Mms.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.content.ContentResolver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.provider.Telephony;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

/** Messages with pictures and messages to groups, which Android keeps apart from plain ones. */
final class Mms {
    /** Both kinds are numbered from 1. */
    private static final long APART = 1L << 40;
    private static final int LONGEST_SIDE = 960, MOST_PICTURES = 10, FROM = 137;
    private static final String[] COLUMNS = {Telephony.Mms._ID, Telephony.Mms.THREAD_ID, Telephony.Mms.DATE,
            Telephony.Mms.MESSAGE_BOX, Telephony.Mms.SUBSCRIPTION_ID};
    /** Sent, or received with everything in it. Android also lists the notice that one is waiting. */
    private static final String COMPLETE = Telephony.Mms.MESSAGE_TYPE + " IN (128,132)";
    private final ContentResolver from;
    private final UnaryOperator<String> nameOf;

    Mms(ContentResolver from, UnaryOperator<String> nameOf) {
        this.from = from;
        this.nameOf = nameOf;
    }

    static boolean is(Wire.Sms s) {
        return s.id >= APART;
    }

    static long idOf(Wire.Sms s) {
        return s.id - APART;
    }

    long newest() {
        try (Cursor c = from.query(Telephony.Mms.CONTENT_URI, COLUMNS, COMPLETE, null, Telephony.Mms._ID + " DESC")) {
            return c != null && c.moveToFirst() ? c.getLong(0) : 0;
        }
    }

    /** Without their contents, which {@link #fill} adds. */
    List<Wire.Sms> after(long id) {
        return list(Telephony.Mms._ID + ">" + id, Telephony.Mms._ID, Integer.MAX_VALUE);
    }

    /** The newest first, also without their contents. */
    List<Wire.Sms> before(long ms, Long thread, int most) {
        // Whole seconds here, unlike plain messages.
        long s = ms / 1000 + (ms % 1000 == 0 ? 0 : 1);
        return list(Telephony.Mms.DATE + "<" + s + (thread == null ? "" : " AND " + Telephony.Mms.THREAD_ID + "=" + thread),
                Telephony.Mms.DATE + " DESC", most);
    }

    private List<Wire.Sms> list(String where, String order, int most) {
        List<Wire.Sms> all = new ArrayList<>();
        try (Cursor c = from.query(Telephony.Mms.CONTENT_URI, COLUMNS, COMPLETE + " AND " + where, null, order)) {
            while (c != null && all.size() < most && c.moveToNext()) {
                Wire.Sms s = new Wire.Sms();
                s.id = APART + c.getLong(0);
                s.thread = c.getLong(1);
                s.whenMs = c.getLong(2) * 1000;
                int box = c.getInt(3);
                s.outgoing = box != Telephony.Mms.MESSAGE_BOX_INBOX;
                s.state = !s.outgoing ? Wire.SmsState.Received : box == Telephony.Mms.MESSAGE_BOX_SENT ? Wire.SmsState.Sent
                        : box == Telephony.Mms.MESSAGE_BOX_FAILED ? Wire.SmsState.Failed : Wire.SmsState.Sending;
                s.sim = c.getInt(4) < 0 ? null : c.getInt(4);
                all.add(s);
            }
        }
        return all;
    }

    Wire.Sms fill(Wire.Sms s, boolean withPictures) {
        long id = idOf(s);
        members(s);
        String sender = s.outgoing ? "" : sender(id);
        if (s.with.isEmpty()) s.with.add(sender);
        StringBuilder text = new StringBuilder();
        try (Cursor c = from.query(Uri.parse("content://mms/" + id + "/part"), new String[] {"_id", "ct", "text", "_data"}, null, null, "seq")) {
            while (c != null && c.moveToNext()) {
                Uri part = Uri.parse("content://mms/part/" + c.getLong(0));
                String type = c.getString(1) == null ? "" : c.getString(1);
                if (type.equals("application/smil")) continue;
                if (type.equals("text/plain")) {
                    line(text, c.getString(3) == null ? c.getString(2) : read(part));
                } else if (type.startsWith("image/")) {
                    byte[] p = withPictures && s.pictures.size() < MOST_PICTURES ? picture(part) : null;
                    if (p != null) s.pictures.add(p);
                    else if (!withPictures) line(text, "Picture");
                } else {
                    line(text, type.startsWith("video/") ? "Video, on the phone" : type.startsWith("audio/") ? "Sound, on the phone" : "Attachment, on the phone");
                }
            }
        }
        s.body = text.toString();
        if (s.with.size() > 1 && !sender.isEmpty()) {
            String name = nameOf.apply(sender);
            s.body = (name.isEmpty() ? sender : name) + ": " + s.body;
        }
        return s;
    }

    private static void line(StringBuilder text, String more) {
        if (more == null || more.isEmpty()) return;
        if (text.length() > 0) text.append('\n');
        text.append(more);
    }

    /** Everyone else in the conversation. */
    private void members(Wire.Sms s) {
        try (Cursor c = from.query(Uri.parse("content://mms-sms/conversations?simple=true"), new String[] {"recipient_ids"},
                "_id=" + s.thread, null, null)) {
            if (c == null || !c.moveToFirst() || c.getString(0) == null) return;
            for (String r : c.getString(0).trim().split(" +")) {
                try (Cursor a = from.query(Uri.parse("content://mms-sms/canonical-address/" + r), null, null, null, null)) {
                    int at = a == null ? -1 : a.getColumnIndex("address");
                    if (at >= 0 && a.moveToFirst() && a.getString(at) != null) s.with.add(a.getString(at));
                }
            }
        } catch (RuntimeException e) {
            // Not part of the public interface, so a maker may have left it out. The sender remains.
            Log.w(LinkService.TAG, "members of a conversation", e);
        }
    }

    private String sender(long id) {
        try (Cursor c = from.query(Uri.parse("content://mms/" + id + "/addr"), new String[] {"address"}, "type=" + FROM, null, null)) {
            return c != null && c.moveToFirst() && c.getString(0) != null ? c.getString(0) : "";
        }
    }

    private String read(Uri part) {
        try (InputStream in = from.openInputStream(part)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Clips.copy(in, out, 1024 * 1024);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    /** Smaller and coarser until the network takes it; null for something that is no picture. */
    static byte[] fit(byte[] picture, int most) {
        for (int side = 2048; side >= 320; side = side * 3 / 4) {
            int longest = side;
            try {
                Bitmap b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(picture)), (d, info, source) -> {
                    int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                    double f = Math.min(1, longest / (double) Math.max(w, h));
                    d.setTargetSize(Math.max(1, (int) (w * f)), Math.max(1, (int) (h * f)));
                    d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                });
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                b.compress(Bitmap.CompressFormat.JPEG, 82, out);
                b.recycle();
                if (out.size() <= most) return out.toByteArray();
            } catch (IOException | RuntimeException e) {
                return null;
            }
        }
        return null;
    }

    /** Made small enough that a long conversation still arrives at once. */
    private byte[] picture(Uri part) {
        try {
            Bitmap b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(from, part), (d, info, source) -> {
                int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                double f = Math.min(1, LONGEST_SIDE / (double) Math.max(w, h));
                d.setTargetSize(Math.max(1, (int) (w * f)), Math.max(1, (int) (h * f)));
                d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            });
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            b.compress(Bitmap.CompressFormat.JPEG, 80, out);
            b.recycle();
            return out.toByteArray();
        } catch (IOException | RuntimeException e) {
            Log.w(LinkService.TAG, "picture in a message", e);
            return null;
        }
    }
}
