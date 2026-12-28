// android/src/app/anyphone/Texts.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.Telephony;
import android.telephony.SmsManager;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Text messages, contacts and the call list. */
final class Texts extends BroadcastReceiver {
    private static final String SENT = "app.anyphone.SMS_SENT";
    private static final int THREADS = 100;
    private static final String[] COLUMNS = {Telephony.Sms._ID, Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.SUBSCRIPTION_ID};
    private final LinkService link;
    private final Map<String, String> names = new HashMap<>();
    private final Mms mms;
    private long newest = -1, newestMms = -1;
    private boolean watching, watchingCalls;
    /** What was allowed when the Mac was last told everything. */
    private int told;

    Texts(LinkService link) {
        this.link = link;
        mms = new Mms(link.getContentResolver(), this::nameOf);
        link.registerReceiver(this, new IntentFilter(SENT), null, link.work, Context.RECEIVER_NOT_EXPORTED);
    }

    private boolean may(String permission) {
        return link.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private int allowed() {
        return (may(Manifest.permission.READ_CONTACTS) ? 1 : 0) | (may(Manifest.permission.READ_SMS) ? 2 : 0)
                | (may(Manifest.permission.READ_CALL_LOG) ? 4 : 0);
    }

    /** Permissions can also be given in Android's settings, which tells the app nothing. */
    void look() {
        if (allowed() != told && LinkService.connected() != null) sendRecent();
    }

    /** On connecting: contacts, the newest message of each conversation, and recent calls. */
    void sendRecent() {
        told = allowed();
        names.clear();
        sendContacts();
        if (may(Manifest.permission.READ_SMS)) {
            watch();
            Wire.SmsHistory threads = new Wire.SmsHistory();
            threads.limit = THREADS;
            history(threads);
        }
        if (may(Manifest.permission.READ_CALL_LOG)) {
            if (!watchingCalls) {
                watchingCalls = true;
                watch(CallLog.Calls.CONTENT_URI, this::sendCallLog, 500);
            }
            sendCallLog();
        }
    }

    private void watch() {
        if (watching) return;
        watching = true;
        newest = newestId();
        newestMms = mms.newest();
        watch(Telephony.Sms.CONTENT_URI, this::sendNew, 100);
        // Written in several steps, so give the phone time to finish.
        watch(Telephony.MmsSms.CONTENT_URI, this::sendNewMms, 1000);
    }

    /** Android often reports one change several times; waiting a moment makes it one. */
    private void watch(Uri what, Runnable then, int afterMs) {
        link.getContentResolver().registerContentObserver(what, true, new ContentObserver(link.work) {
            @Override public void onChange(boolean self) {
                link.work.removeCallbacks(then);
                link.work.postDelayed(then, afterMs);
            }
        });
    }

    private long newestId() {
        try (Cursor c = link.getContentResolver().query(Telephony.Sms.CONTENT_URI,
                new String[] {"MAX(" + Telephony.Sms._ID + ")"}, null, null, null)) {
            return c != null && c.moveToFirst() ? c.getLong(0) : 0;
        }
    }

    private void sendNew() {
        try (Cursor c = link.getContentResolver().query(Telephony.Sms.CONTENT_URI, COLUMNS,
                Telephony.Sms._ID + ">?", new String[] {"" + newest}, Telephony.Sms._ID)) {
            while (c != null && c.moveToNext()) {
                newest = c.getLong(0);
                link.tell(read(c));
            }
        }
    }

    private void sendNewMms() {
        for (Wire.Sms s : mms.after(newestMms)) {
            mms.fill(s, true);
            // Its contents are still being written; the next change brings us back here.
            if (s.body.isEmpty() && s.pictures.isEmpty() && System.currentTimeMillis() - s.whenMs < 60_000) return;
            newestMms = Mms.idOf(s);
            link.tell(s);
        }
    }

    void history(Wire.SmsHistory h) {
        String where = Telephony.Sms.DATE + "<?" + (h.thread == null ? "" : " AND " + Telephony.Sms.THREAD_ID + "=" + h.thread);
        long before = h.beforeMs == 0 ? Long.MAX_VALUE : h.beforeMs;
        int limit = Math.min(500, Math.max(1, h.limit));
        ArrayList<Wire.Sms> found = new ArrayList<>(mms.before(before, h.thread, limit));
        Set<Long> threads = new HashSet<>();
        int all = found.size() + limit;
        try (Cursor c = link.getContentResolver().query(Telephony.Sms.CONTENT_URI, COLUMNS, where,
                new String[] {"" + before}, Telephony.Sms.DATE + " DESC")) {
            while (c != null && found.size() < all && c.moveToNext()) {
                if (h.thread == null && !threads.add(c.getLong(1))) continue;
                found.add(read(c));
            }
        }
        found.sort(Comparator.comparingLong(s -> -s.whenMs));
        threads.clear();
        if (h.thread == null) found.removeIf(s -> !threads.add(s.thread));
        for (int i = Math.min(limit, found.size()) - 1; i >= 0; i--) {
            Wire.Sms s = found.get(i);
            // The list of conversations shows only words.
            link.tell(Mms.is(s) ? mms.fill(s, h.thread != null) : s);
        }
    }

    private static Wire.Sms read(Cursor c) {
        Wire.Sms s = new Wire.Sms();
        s.id = c.getLong(0);
        s.thread = c.getLong(1);
        s.with.add(c.getString(2) == null ? "" : c.getString(2));
        s.body = c.getString(3) == null ? "" : c.getString(3);
        s.whenMs = c.getLong(4);
        int type = c.getInt(5);
        s.outgoing = type != Telephony.Sms.MESSAGE_TYPE_INBOX;
        s.state = type == Telephony.Sms.MESSAGE_TYPE_INBOX ? Wire.SmsState.Received
                : type == Telephony.Sms.MESSAGE_TYPE_SENT ? Wire.SmsState.Sent
                : type == Telephony.Sms.MESSAGE_TYPE_FAILED ? Wire.SmsState.Failed : Wire.SmsState.Sending;
        s.sim = c.getInt(6) < 0 ? null : c.getInt(6);
        return s;
    }

    void send(Wire.SmsSend s) {
        SmsManager m = link.getSystemService(SmsManager.class);
        if (m == null) m = SmsManager.getDefault();
        if (s.sim != null) m = android.os.Build.VERSION.SDK_INT >= 31 ? m.createForSubscriptionId(s.sim) : SmsManager.getSmsManagerForSubscriptionId(s.sim);
        if (s.picture != null) {
            sendPicture(m, s);
            return;
        }
        for (String to : s.to) {
            ArrayList<String> parts = m.divideMessage(s.body);
            ArrayList<PendingIntent> reports = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) {
                Intent report = new Intent(SENT).setPackage(link.getPackageName()).putExtra("token", s.token);
                // Only the last part reports, so one message gives one result.
                reports.add(i < parts.size() - 1 ? null : PendingIntent.getBroadcast(link, (int) s.token, report,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
            }
            m.sendMultipartTextMessage(to, null, parts, reports, null);
        }
    }

    private void sendPicture(SmsManager m, Wire.SmsSend s) {
        Wire.SmsResult failed = new Wire.SmsResult();
        failed.token = s.token;
        failed.state = Wire.SmsState.Failed;
        int most = m.getCarrierConfigValues().getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, 300 * 1024);
        byte[] jpeg = Mms.fit(s.picture, most - s.body.length() * 3 - 2048);
        if (jpeg == null) {
            link.tell(failed);
            return;
        }
        File f = new File(link.getCacheDir(), ClipProvider.MESSAGE);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(MmsWriter.write("T" + Long.toHexString(s.token), s.to, s.body, jpeg));
        } catch (IOException e) {
            Log.w(LinkService.TAG, "picture message", e);
            link.tell(failed);
            return;
        }
        Uri u = Uri.parse("content://app.anyphone.clip/" + ClipProvider.MESSAGE);
        // Android's own sender runs as one of these, depending on its version.
        for (String app : new String[] {"com.android.phone", "com.android.mms.service"}) {
            link.grantUriPermission(app, u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        m.sendMultimediaMessage(link, u, null, null, PendingIntent.getBroadcast(link, (int) s.token,
                new Intent(SENT).setPackage(link.getPackageName()).putExtra("token", s.token),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
    }

    @Override public void onReceive(Context c, Intent i) {
        Wire.SmsResult r = new Wire.SmsResult();
        r.token = i.getLongExtra("token", 0);
        r.state = getResultCode() == Activity.RESULT_OK ? Wire.SmsState.Sent : Wire.SmsState.Failed;
        link.tell(r);
    }

    private void sendContacts() {
        if (!may(Manifest.permission.READ_CONTACTS)) return;
        LinkedHashMap<Long, Wire.Contact> all = new LinkedHashMap<>();
        String[] columns = {Phone.CONTACT_ID, Phone.DISPLAY_NAME, Phone.NUMBER, Phone.PHOTO_THUMBNAIL_URI};
        try (Cursor c = link.getContentResolver().query(Phone.CONTENT_URI, columns, null, null, Phone.SORT_KEY_PRIMARY)) {
            while (c != null && c.moveToNext()) {
                Wire.Contact k = all.get(c.getLong(0));
                if (k == null) {
                    k = new Wire.Contact();
                    k.id = c.getLong(0);
                    k.name = c.getString(1) == null ? "" : c.getString(1);
                    if (c.getString(3) != null) k.photo = photo(Uri.parse(c.getString(3)));
                    all.put(k.id, k);
                }
                String number = c.getString(2);
                if (number != null && !k.numbers.contains(number)) k.numbers.add(number);
            }
        }
        Wire.Contacts w = new Wire.Contacts();
        w.all.addAll(all.values());
        link.tell(w);
    }

    private byte[] photo(Uri u) {
        try (InputStream in = link.getContentResolver().openInputStream(u)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Clips.copy(in, out, 64 * 1024);
            return out.toByteArray();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    String nameOf(String number) {
        if (!may(Manifest.permission.READ_CONTACTS)) return "";
        String known = names.get(number);
        if (known != null) return known;
        Uri u = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
        String name = "";
        try (Cursor c = link.getContentResolver().query(u,
                new String[] {ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) name = c.getString(0);
        }
        names.put(number, name);
        return name;
    }

    private void sendCallLog() {
        Wire.CallLog l = new Wire.CallLog();
        String[] columns = {CallLog.Calls.CACHED_NAME, CallLog.Calls.NUMBER, CallLog.Calls.DATE,
                CallLog.Calls.DURATION, CallLog.Calls.TYPE};
        try (Cursor c = link.getContentResolver().query(CallLog.Calls.CONTENT_URI, columns, null, null,
                CallLog.Calls.DATE + " DESC")) {
            while (c != null && l.entries.size() < 100 && c.moveToNext()) {
                Wire.CallLogEntry e = new Wire.CallLogEntry();
                e.name = c.getString(0) == null ? "" : c.getString(0);
                e.number = c.getString(1) == null ? "" : c.getString(1);
                e.whenMs = c.getLong(2);
                e.seconds = c.getInt(3);
                e.outgoing = c.getInt(4) == CallLog.Calls.OUTGOING_TYPE;
                e.missed = c.getInt(4) == CallLog.Calls.MISSED_TYPE || c.getInt(4) == CallLog.Calls.REJECTED_TYPE;
                l.entries.add(e);
            }
        }
        link.tell(l);
    }
}
