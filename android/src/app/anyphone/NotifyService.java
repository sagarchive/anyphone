// android/src/app/anyphone/NotifyService.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.app.ActivityOptions;
import android.os.Build;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Parcelable;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Notifications to the Mac, and what the user does with them there back to the phone. */
public final class NotifyService extends NotificationListenerService {
    private static volatile NotifyService running;
    /** Four to eight digits near a word that announces a code. */
    private static final Pattern CODE = Pattern.compile("(?<![\\d.,/-])(\\d{3}[- ]?\\d{3}|\\d{4,8})(?![\\d,/-])");
    private static final Pattern HINT = Pattern.compile(
            "(?i)\\b(otp|code|passcode|pin|verification|verify|one[- ]time|kod|codice|código)\\b|कोड|ओटीपी|કોડ|ઓટીપી");
    /** What was last sent for each notification, to skip updates that change nothing visible. */
    private final Map<String, Integer> sent = new HashMap<>();

    static NotifyService get() {
        return running;
    }

    static ComponentName name(Context c) {
        return new ComponentName(c, NotifyService.class);
    }

    static void reconnect(Context c) {
        requestRebind(name(c));
    }

    @Override public void onListenerConnected() {
        running = this;
        LinkService l = LinkService.get();
        if (l == null) {
            LinkService.start(this);
            return;
        }
        l.work.post(this::sendAll);
        l.main.post(l.media::watch);
        l.main.post(() -> l.show(0));
    }

    @Override public void onListenerDisconnected() {
        running = null;
        LinkService l = LinkService.get();
        if (l != null) l.main.post(() -> l.show(0));
    }

    void sendAll() {
        synchronized (sent) {
            sent.clear();
        }
        for (StatusBarNotification n : active(null)) onNotificationPosted(n);
    }

    /** All, or those with these keys. Android can take the access away at any moment, and refuses before it says so. */
    private StatusBarNotification[] active(String[] keys) {
        try {
            StatusBarNotification[] all = getActiveNotifications(keys);
            if (all != null) return all;
        } catch (SecurityException e) {
            Log.w(LinkService.TAG, "notifications", e);
        }
        return new StatusBarNotification[0];
    }

    @Override public void onNotificationPosted(StatusBarNotification s) {
        LinkService l = LinkService.get();
        if (l == null || s.getPackageName().equals(getPackageName())) return;
        l.work.post(() -> {
            try {
                post(l, s);
            } catch (RuntimeException e) {
                Log.w(LinkService.TAG, "notification", e);
            }
        });
    }

    private void post(LinkService l, StatusBarNotification s) {
        Notification n = s.getNotification();
        if (Notification.CATEGORY_CALL.equals(n.category) && l.calls.fromNotification(s)) return;
        // Some apps turn the notification of a call into another one when it ends.
        l.calls.notificationGone(s.getKey());
        boolean summary = (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0;
        boolean media = n.extras.get(Notification.EXTRA_MEDIA_SESSION) != null;
        boolean ongoing = (n.flags & (Notification.FLAG_ONGOING_EVENT | Notification.FLAG_FOREGROUND_SERVICE)) != 0;
        int most = n.extras.getInt(Notification.EXTRA_PROGRESS_MAX);
        // Of the ongoing ones only those with progress or a clock say something; the rest are
        // "app is running" notes.
        // Android 16 lets apps name the few characters that matter most: "4 min", "Gate B7".
        String brief = text(n.extras, "android.shortCriticalText");
        boolean lively = most > 0 || !brief.isEmpty() || n.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER);
        if (summary || media || (ongoing && !lively)) return;
        Wire.Notification w = new Wire.Notification();
        w.key = s.getKey();
        w.app = s.getPackageName();
        w.appName = appName(this, w.app);
        w.title = text(n.extras, Notification.EXTRA_TITLE);
        String big = text(n.extras, Notification.EXTRA_BIG_TEXT);
        w.text = big.isEmpty() ? text(n.extras, Notification.EXTRA_TEXT) : big;
        if (w.title.isEmpty() && w.text.isEmpty()) return;
        w.whenMs = s.getPostTime();
        w.ongoing = ongoing;
        if (!brief.isEmpty()) w.brief = brief;
        if (most > 0) w.progress = Math.min(100, Math.max(0, n.extras.getInt(Notification.EXTRA_PROGRESS) * 100 / most));
        if (n.actions != null) {
            for (Notification.Action a : n.actions) {
                Wire.Action x = new Wire.Action();
                x.title = a.title == null ? "" : a.title.toString();
                x.reply = replyInput(a) != null;
                w.actions.add(x);
            }
        }
        w.code = code(w.title + "\n" + w.text);
        int print = java.util.Objects.hash(w.title, w.text, w.progress, w.brief, w.actions.size());
        synchronized (sent) {
            Integer before = sent.put(w.key, print);
            if (before != null && before == print) return;
        }
        Icon large = n.getLargeIcon();
        if (large != null) w.picture = png(large.loadDrawable(this), 128);
        l.tell(w);
    }

    static String code(String text) {
        if (!HINT.matcher(text).find()) return null;
        Matcher m = CODE.matcher(text);
        return m.find() ? m.group(1).replaceAll("[- ]", "") : null;
    }

    private static String text(Bundle b, String key) {
        CharSequence c = b.getCharSequence(key);
        return c == null ? "" : c.toString();
    }

    private static RemoteInput replyInput(Notification.Action a) {
        if (a.getRemoteInputs() != null) {
            for (RemoteInput r : a.getRemoteInputs()) if (r.getAllowFreeFormInput()) return r;
        }
        return null;
    }

    @Override public void onNotificationRemoved(StatusBarNotification s) {
        synchronized (sent) {
            if (sent.remove(s.getKey()) == null) return;
        }
        LinkService l = LinkService.get();
        if (l == null) return;
        l.calls.notificationGone(s.getKey());
        Wire.Removed r = new Wire.Removed();
        r.key = s.getKey();
        l.tell(r);
    }

    private StatusBarNotification find(String key) {
        StatusBarNotification[] all = active(new String[] {key});
        return all.length == 0 ? null : all[0];
    }

    static void dismiss(Wire.Removed r) {
        NotifyService s = running;
        if (s != null) s.cancelNotification(r.key);
    }

    /** Not one of the buttons but the notification itself. */
    static final int OPEN = 1000;

    /** Opens an app on the phone and the phone's screen on the Mac. */
    private static void show(NotifyService s, PendingIntent app) throws PendingIntent.CanceledException {
        Bundle may = null;
        if (Build.VERSION.SDK_INT >= 34) {
            may = ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle();
        }
        app.send(s, 0, null, null, null, null, may);
        ShowTile.show(Mirror.VIDEO);
    }

    static void act(Wire.Acted a) {
        NotifyService s = running;
        StatusBarNotification n = s == null ? null : s.find(a.key);
        if (n == null) return;
        if (a.action == OPEN) {
            PendingIntent whole = n.getNotification().contentIntent;
            if (whole == null) return;
            try {
                show(s, whole);
                if ((n.getNotification().flags & Notification.FLAG_AUTO_CANCEL) != 0) s.cancelNotification(a.key);
            } catch (PendingIntent.CanceledException gone) {
                Log.w(LinkService.TAG, "open", gone);
            }
            return;
        }
        if (n.getNotification().actions == null || a.action >= n.getNotification().actions.length) return;
        Notification.Action action = n.getNotification().actions[a.action];
        try {
            RemoteInput input = replyInput(action);
            if (a.reply == null || input == null) {
                // "Mark as read" happens unseen; "Go to community" opens an app, and is wanted on the Mac.
                if (Build.VERSION.SDK_INT >= 31 && action.actionIntent.isActivity()) show(s, action.actionIntent);
                else action.actionIntent.send();
                return;
            }
            Bundle results = new Bundle();
            results.putCharSequence(input.getResultKey(), a.reply);
            Intent fill = new Intent();
            RemoteInput.addResultsToIntent(action.getRemoteInputs(), fill, results);
            action.actionIntent.send(s, 0, fill);
        } catch (PendingIntent.CanceledException gone) {
            Log.w(LinkService.TAG, "action", gone);
        }
    }

    /** Runs one of the buttons of a call notification. */
    static boolean press(String key, String extra) {
        NotifyService s = running;
        StatusBarNotification n = s == null ? null : s.find(key);
        Parcelable p = n == null ? null : n.getNotification().extras.getParcelable(extra);
        if (!(p instanceof PendingIntent)) return false;
        try {
            ((PendingIntent) p).send();
            return true;
        } catch (PendingIntent.CanceledException gone) {
            return false;
        }
    }

    static String appName(Context c, String app) {
        PackageManager p = c.getPackageManager();
        try {
            return p.getApplicationLabel(p.getApplicationInfo(app, 0)).toString();
        } catch (PackageManager.NameNotFoundException hidden) {
            return app;
        }
    }

    static void sendIcon(LinkService l, String app) {
        Wire.AppIcon i = new Wire.AppIcon();
        i.app = app;
        try {
            i.png = png(l.getPackageManager().getApplicationIcon(app), 128);
        } catch (PackageManager.NameNotFoundException e) {
            return;
        }
        if (i.png != null) l.tell(i);
    }

    static byte[] png(Drawable d, int size) {
        if (d == null) return null;
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        d.setBounds(0, 0, size, size);
        d.draw(new Canvas(b));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, out);
        b.recycle();
        return out.toByteArray();
    }
}
