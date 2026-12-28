// android/src/app/anyphone/Pages.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.List;
import java.util.Map;

/** Going on with a web page on the other device. Off until the user allows it. */
final class Pages {
    private static final int ID = 4;
    private static final long LOOK = 1500;
    /** Where each browser shows the address. */
    private static final Map<String, String> BROWSERS = Map.of(
            "com.android.chrome", "url_bar",
            "com.sec.android.app.sbrowser", "location_bar_edit_text",
            "org.mozilla.firefox", "mozac_browser_toolbar_url_view",
            "com.microsoft.emmx", "url_bar",
            "com.brave.browser", "url_bar",
            "com.vivaldi.browser", "url_bar",
            "com.opera.browser", "url_field",
            "com.duckduckgo.mobile.android", "omnibarTextInput");
    private final LinkService link;
    private final Runnable look = this::look;
    private String told = "";
    /** What the Mac has open, also while that must not be shown yet. */
    private volatile Wire.Page onMac;

    Pages(LinkService link) {
        this.link = link;
    }

    boolean isAllowed() {
        return link.getSharedPreferences("pages", Context.MODE_PRIVATE).getBoolean("allowed", false);
    }

    void allow(boolean yes) {
        link.getSharedPreferences("pages", Context.MODE_PRIVATE).edit().putBoolean("allowed", yes).apply();
        if (yes) changed();
        else tell("", "");
        if (onMac != null) show(onMac);
    }

    /** Another window is in front, or a Mac connected. On the main thread. */
    void changed() {
        link.main.removeCallbacks(look);
        if (isAllowed() && LinkService.connected() != null) link.main.postDelayed(look, 300);
    }

    private void look() {
        TouchService t = TouchService.get();
        AccessibilityNodeInfo root = t == null || LinkService.connected() == null ? null : t.getRootInActiveWindow();
        String app = root == null || root.getPackageName() == null ? "" : root.getPackageName().toString(), field = BROWSERS.get(app);
        if (field == null) {
            tell("", "");
            return;
        }
        // Following a link opens no window, so look again for as long as the browser is in front.
        link.main.postDelayed(look, LOOK);
        if (isPrivate(root, app)) {
            tell("", "");
            return;
        }
        List<AccessibilityNodeInfo> bar = root.findAccessibilityNodeInfosByViewId(app + ":id/" + field);
        // While it is being typed into, it is not the address of anything yet.
        if (bar.isEmpty() || bar.get(0).isFocused() || bar.get(0).getText() == null) return;
        String url = address(bar.get(0).getText().toString());
        CharSequence title = root.getPaneTitle();
        if (url != null) tell(url, title == null ? "" : title.toString());
    }

    /** Private tabs are nobody's business, not even one's own Mac's. */
    private static boolean isPrivate(AccessibilityNodeInfo root, String app) {
        for (String id : new String[] {"incognito_badge", "incognito_indicator", "secret_mode_icon", "mozac_browser_toolbar_private_indicator"}) {
            if (!root.findAccessibilityNodeInfosByViewId(app + ":id/" + id).isEmpty()) return true;
        }
        // Browsers rename such things. A page that merely mentions the word is held back too, which
        // is the better mistake.
        return !root.findAccessibilityNodeInfosByText("incognito").isEmpty();
    }

    static String address(String shown) {
        String s = shown.trim();
        if (s.isEmpty() || s.contains(" ") || !s.contains(".")) return null;
        if (!s.contains("://")) s = "https://" + s;
        Uri u = Uri.parse(s);
        boolean web = "https".equals(u.getScheme()) || "http".equals(u.getScheme());
        return web && u.getHost() != null && u.getHost().contains(".") ? s : null;
    }

    private void tell(String url, String title) {
        if (url.equals(told)) return;
        told = url;
        Wire.Page p = new Wire.Page();
        p.url = url;
        p.title = title;
        link.tell(p);
    }

    /** After a reconnect the Mac knows nothing. */
    void forget() {
        told = "";
        changed();
    }

    /** What is open on the Mac: a silent notification, which is where Android puts such offers. */
    void show(Wire.Page p) {
        onMac = p;
        NotificationManager n = link.getSystemService(NotificationManager.class);
        Uri u = Uri.parse(p.url);
        if (!isAllowed() || !"https".equals(u.getScheme()) && !"http".equals(u.getScheme())) {
            n.cancel(ID);
            return;
        }
        n.notify(ID, new Notification.Builder(link, LinkService.PAGES)
                .setSmallIcon(R.drawable.ic_link)
                .setContentTitle(p.title.isEmpty() ? u.getHost() : p.title)
                .setContentText("Open on your Mac. Tap to go on here")
                .setContentIntent(PendingIntent.getActivity(link, ID, new Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(30 * 60_000)
                .build());
    }

    void gone() {
        link.main.removeCallbacks(look);
        told = "";
        onMac = null;
        link.getSystemService(NotificationManager.class).cancel(ID);
    }
}
