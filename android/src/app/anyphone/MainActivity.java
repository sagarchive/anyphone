// android/src/app/anyphone/MainActivity.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** The app's one screen: is the Mac connected, and what may it do. */
public final class MainActivity extends Activity {
    private Look look;
    private FrameLayout root;
    private LinearLayout page;
    private boolean fromFile, isRinging;
    private int bottom;
    private Sheet sheet;
    private static final int SCAN = 71;
    private boolean isTyping;
    /** Another Mac is to be paired although there is one already. */
    private boolean isAdding;
    private EditText field;
    /** Walking through what is still off; what was asked once is not asked again. */
    private boolean isGuiding;
    /** The walk that starts by itself after pairing. It leaves out what needs a cable. */
    private boolean isFirst;
    private final Set<String> asked = new HashSet<>();

    /** One feature the user can switch on, and what Android needs for it. */
    private static final class Feature {
        final String title, what, why;
        final BooleanSupplier on;
        final Runnable ask, end;

        Feature(String title, String what, String why, BooleanSupplier on, Runnable ask) {
            this(title, what, why, on, ask, null);
        }

        /** {@code end}: for what Android's settings offer no switch for. */
        Feature(String title, String what, String why, BooleanSupplier on, Runnable ask, Runnable end) {
            this.end = end;
            this.title = title;
            this.what = what;
            this.why = why;
            this.on = on;
            this.ask = ask;
        }
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        look = new Look(this);
        page = look.column();
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.addView(page);
        root = new FrameLayout(this);
        root.setBackgroundColor(look.paper);
        root.addView(scroll);
        scroll.setPadding(look.px(16), 0, look.px(16), look.px(16));
        FrameLayout.LayoutParams at = (FrameLayout.LayoutParams) scroll.getLayoutParams();
        // The whole glass is ours on every version, not only where Android 15 insists on it.
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        else root.setSystemUiVisibility(root.getSystemUiVisibility() | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        root.setOnApplyWindowInsetsListener((v, i) -> {
            android.graphics.Insets edge = Build.VERSION.SDK_INT >= 30
                    ? i.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime())
                    : i.getSystemWindowInsets();
            bottom = edge.bottom;
            // Nothing runs through the clock; below, the page may be seen under the navigation bar.
            at.topMargin = edge.top;
            scroll.setLayoutParams(at);
            scroll.setPadding(edge.left + look.px(16), 0, edge.right + look.px(16), edge.bottom + look.px(16));
            return i;
        });
        setContentView(root);
        fromFile = !fromStore();
        LinkService.start(this);
        if (saved == null) take(getIntent());
    }

    /** Android blocks two permissions for apps installed from a file until the user lifts that. */
    private boolean fromStore() {
        if (Build.VERSION.SDK_INT < 33) return true;
        try {
            return getPackageManager().getInstallSourceInfo(getPackageName()).getPackageSource()
                    == android.content.pm.PackageInstaller.PACKAGE_SOURCE_STORE;
        } catch (PackageManager.NameNotFoundException e) {
            return true;
        }
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        take(i);
    }

    /** anyphone://pair?code=... from the page the phone's camera opened. */
    private void take(Intent i) {
        Uri u = i.getData();
        String code = u == null || !"anyphone".equals(u.getScheme()) ? null : u.getQueryParameter("code");
        if (code == null) return;
        i.setData(null);
        // Any web page can open this address, so nothing happens without a yes.
        Button yes = look.button("Pair", Look.Kind.SOLID, () -> {
            dismiss();
            join(code);
        });
        yes.setContentDescription("Pair with this Mac");
        // One above the other: the likely answer first and as wide as the thumb reaches.
        LinearLayout answers = look.column();
        answers.addView(yes);
        answers.addView(look.gap(8));
        answers.addView(look.button("Cancel", Look.Kind.QUIET, this::dismiss));
        ask(null, "Pair with this Mac?", "Only continue if you just scanned the code on your own Mac.", null, answers);
    }

    private void join(String code) {
        LinkService l = LinkService.get();
        if (l != null) l.join(code.trim());
        else page.postDelayed(() -> join(code), 100);
    }

    @Override protected void onResume() {
        super.onResume();
        isTouched = isStale = false;
        LinkService.changed = () -> {
            if (isTouched) isStale = true;
            else draw();
        };
        draw();
        LinkService l = LinkService.get();
        if (l != null) {
            l.work.post(l.texts::look);
            l.nearby.tell();
        }
        // Back from Android's settings.
        if (isGuiding && sheet == null) page.postDelayed(this::guide, 300);
    }

    /** One question at a time. */
    private void ask(String over, String title, String words, Runnable closed, View... buttons) {
        if (sheet != null) sheet.close();
        Sheet[] mine = new Sheet[1];
        mine[0] = new Sheet(look, over, title, words, () -> {
            if (sheet == mine[0]) sheet = null;
            cover(sheet != null);
            if (closed != null) closed.run();
        }, buttons);
        sheet = mine[0];
        cover(true);
        sheet.open(root, bottom);
    }

    /** While there is a question, neither the keyboard nor a screen reader gets to what lies below it. */
    private void cover(boolean yes) {
        page.setImportantForAccessibility(yes ? View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS : View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        page.setDescendantFocusability(yes ? ViewGroup.FOCUS_BLOCK_DESCENDANTS : ViewGroup.FOCUS_AFTER_DESCENDANTS);
    }

    private void dismiss() {
        if (sheet != null) sheet.close();
        sheet = null;
        cover(false);
    }

    @Override public void onBackPressed() {
        if (sheet == null) {
            LinkService l = LinkService.get();
            if (l != null && (LinkService.joining != null || LinkService.check != null)) {
                l.cancelJoin();
            } else if (isTyping || isAdding) {
                if (isTyping) isTyping = false;
                else isAdding = false;
                LinkService.problem = null;
                draw();
            } else {
                super.onBackPressed();
            }
            return;
        }
        isGuiding = false;
        dismiss();
    }

    private boolean isTouched, isStale;

    /** A page drawn anew under the finger would lose the tap, so news waits until it has been let go. */
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent e) {
        int what = e.getActionMasked();
        if (what == android.view.MotionEvent.ACTION_DOWN) isTouched = true;
        boolean isTaken = super.dispatchTouchEvent(e);
        // Android posts the click itself as well; this comes after it.
        if (what == android.view.MotionEvent.ACTION_UP || what == android.view.MotionEvent.ACTION_CANCEL) page.post(() -> {
            isTouched = false;
            if (isStale) draw();
            isStale = false;
        });
        return isTaken;
    }

    @Override protected void onPause() {
        super.onPause();
        LinkService.changed = null;
    }

    @Override public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        LinkService l = LinkService.get();
        // Opening the app is a chance to pick up what was copied elsewhere.
        if (has && l != null && LinkService.connected() != null) l.clips.read(this);
    }

    private void draw() {
        // What is typed so far outlives a new drawing.
        String typed = isTyping && field != null ? field.getText().toString() : "";
        field = null;
        page.removeAllViews();
        if (LinkService.hasJoined) {
            isTyping = isAdding = LinkService.hasJoined = false;
            getPreferences(MODE_PRIVATE).edit().remove(GUIDED).apply();
        }
        Wire.Device on = LinkService.connected();
        List<Map.Entry<Integer, Wire.Device>> macs;
        synchronized (LinkService.devices) {
            macs = new ArrayList<>(LinkService.devices.entrySet());
        }
        TextView title = look.display("AnyPhone");
        title.setPadding(0, look.px(12), 0, look.px(12));
        page.addView(title);
        boolean isPairing = macs.isEmpty() || isAdding, isSubject = isPairing && failure() != null;
        if (LinkService.problem != null && !isSubject) {
            page.addView(notice(LinkService.problem));
            page.addView(look.gap(8));
        }
        if (LinkService.check != null) drawCheck();
        else if (LinkService.joining != null) drawJoining();
        else if (isPairing) drawPairing(typed);
        else {
            drawAll(on, macs);
            if (on != null) guideOnce();
        }
    }

    /** Everything Android has to be asked for, one after the other, as soon as there is a Mac to use it. */
    private void guideOnce() {
        android.content.SharedPreferences kept = getPreferences(MODE_PRIVATE);
        if (sheet != null || isGuiding || kept.getBoolean(GUIDED, false)) return;
        kept.edit().putBoolean(GUIDED, true).apply();
        isGuiding = isFirst = true;
        asked.clear();
        guide();
    }

    /** What went wrong, with the only colour there is. */
    private View notice(String words) {
        LinearLayout m = look.module();
        m.setOrientation(LinearLayout.HORIZONTAL);
        m.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(look.px(24), look.px(24));
        at.setMarginEnd(look.px(12));
        android.widget.ImageView sign = look.symbol(R.drawable.ic_alert, look.signalText);
        sign.setContentDescription("Problem");
        m.addView(sign, at);
        TextView t = look.body(words);
        t.setTextColor(look.ink);
        m.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return m;
    }

    /** One thing in the middle of the screen: a picture or a number, what it is, what to do. */
    private void drawHero(View picture, String title, String words) {
        LinearLayout m = look.column();
        m.setGravity(Gravity.CENTER);
        m.setPadding(look.px(8), look.px(24), look.px(8), look.px(24));
        m.addView(picture);
        m.addView(look.gap(24));
        TextView t = look.display(title), w = look.body(words);
        t.setGravity(Gravity.CENTER);
        w.setGravity(Gravity.CENTER);
        w.setMaxWidth(look.px(400));
        m.addView(t, Look.wide());
        m.addView(look.gap(8));
        m.addView(w, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(m, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
    }

    private void drawCheck() {
        String n = LinkService.check;
        TextView digits = look.readout(n.substring(0, 3) + " " + n.substring(3), 56);
        digits.setAutoSizeTextTypeUniformWithConfiguration(28, 56, 1, TypedValue.COMPLEX_UNIT_SP);
        digits.setMaxLines(1);
        digits.setGravity(Gravity.CENTER);
        digits.setLayoutParams(Look.wide());
        digits.setContentDescription(n.replaceAll("(.)", "$1 "));
        drawHero(digits, "Does your Mac show this number?", "If it does, click Allow on the Mac. If the numbers differ, tap Cancel.");
        page.addView(cancel());
    }

    private void drawJoining() {
        drawHero(picture(R.drawable.ic_laptop, look.soft), "Connecting to your Mac", "This takes a few seconds.");
        page.addView(cancel());
    }

    private Button cancel() {
        return look.button("Cancel", Look.Kind.QUIET, () -> {
            LinkService l = LinkService.get();
            if (l != null) l.cancelJoin();
        });
    }

    private View picture(int symbol, int color) {
        View v = look.symbol(symbol, color);
        v.setLayoutParams(new LinearLayout.LayoutParams(look.px(56), look.px(56)));
        return v;
    }

    /** Why pairing failed, or null. With no Mac yet it is the page's subject, not a note above it. */
    private static String failure() {
        String p = LinkService.problem, start = "Pairing failed: ";
        return p != null && p.startsWith(start) && p.length() > start.length() ? p.substring(start.length()) : null;
    }

    private void drawPairing(String typed) {
        String why = failure();
        if (why != null) why = Character.toUpperCase(why.charAt(0)) + why.substring(1);
        if (isTyping) {
            drawTyping(why, typed);
            return;
        }
        if (why == null) {
            drawHero(picture(R.drawable.ic_laptop, look.soft), isAdding ? "Add a Mac" : "Connect your Mac",
                    "On your Mac, open AnyPhone and choose Add Phone. Then scan the code there.");
        } else {
            // The engine cannot tell a no from a request that ran out: both hang up.
            String what = why.contains("did not allow") ? "The Mac said no, or the request ran out." : why.split("\\. ")[0] + ".";
            drawHero(picture(R.drawable.ic_alert, look.signalText), "Not connected",
                    what + " Choose Add Phone on your Mac and use the new code.");
        }
        page.addView(look.button("Scan code", Look.Kind.SOLID, this::scan));
        page.addView(look.gap(8));
        page.addView(look.button("Enter code", Look.Kind.QUIET, () -> {
            isTyping = true;
            LinkService.problem = null;
            draw();
        }));
        if (isAdding) {
            page.addView(look.gap(8));
            page.addView(look.button("Cancel", Look.Kind.QUIET, this::onBackPressed));
        }
    }

    /** The eight digits under the QR code. The last one sends them. */
    private void drawTyping(String why, String typed) {
        field = look.digits("0000 0000", code -> {
            getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(page.getWindowToken(), 0);
            join(code);
        });
        field.setContentDescription("Code, eight digits");
        // A whole code would be sent again.
        if (typed.length() < 9) field.append(typed);
        drawHero(field, why == null ? "Enter the code" : "Not connected",
                why == null ? "On your Mac, open AnyPhone and choose Add Phone. The code is below the picture." : why.endsWith(".") ? why : why + ".");
        page.addView(look.button("Scan instead", Look.Kind.QUIET, this::scan));
        EditText shown = field;
        shown.requestFocus();
        shown.postDelayed(() -> getSystemService(android.view.inputmethod.InputMethodManager.class).showSoftInput(shown, 0), 200);
    }

    private void scan() {
        isTyping = false;
        startActivityForResult(new Intent(this, ScanActivity.class), SCAN);
    }

    private void scanned(Intent i) {
        String code = i.getStringExtra(ScanActivity.CODE);
        // Scanned here, by hand, from a screen: no need to ask again. The digits are still compared.
        if (code != null) join(code);
        else LinkService.problem = i.getStringExtra(ScanActivity.PROBLEM);
        draw();
    }

    /** The Mac and what to do with it, then what it may use. Side by side where there is room. */
    private void drawAll(Wire.Device on, List<Map.Entry<Integer, Wire.Device>> macs) {
        LinkService l = LinkService.get();
        boolean here = on != null && l != null;
        // Without the Mac nothing rings any more.
        isRinging &= here;
        List<Feature> all = features();
        int done = 0;
        for (Feature f : all) if (f.on.getAsBoolean()) done++;

        LinearLayout first = look.column(), second = look.column();
        List<View> rows = new ArrayList<>();
        for (Map.Entry<Integer, Wire.Device> m : macs) rows.add(mac(m));
        rows.add(look.device(R.drawable.ic_add, "Add a Mac", "Scan or enter its code", false, () -> {
            isAdding = true;
            LinkService.problem = null;
            draw();
        }));
        LinearLayout top = look.group(rows);
        top.addView(look.gap(8));
        int parted = LinkService.parted();
        // One solid button: what is most wanted now.
        if (on == null && parted >= 0 && l != null) {
            LinearLayout.LayoutParams in = Look.wide();
            in.setMargins(look.px(8), 0, look.px(8), look.px(8));
            String name = macs.size() > 1 ? "Connect to " + LinkService.name(parted) : "Connect";
            top.addView(look.button(name, Look.Kind.SOLID, () -> l.part(parted, false)), in);
        }
        Button show = look.button("Show on Mac", done == 0 ? Look.Kind.QUIET : Look.Kind.SOLID, () -> ShowTile.show(Mirror.VIDEO));
        show.setContentDescription("Show on Mac");
        show.setEnabled(here);
        show.setAlpha(here ? 1 : 0.38f);
        LinearLayout.LayoutParams in = Look.wide();
        in.setMargins(look.px(8), 0, look.px(8), look.px(8));
        if (here) {
            top.addView(show, in);
            LinearLayout.LayoutParams below = Look.wide();
            below.setMargins(look.px(8), 0, look.px(8), look.px(8));
            top.addView(look.button("Disconnect", Look.Kind.QUIET, l::partAll), below);
        }
        first.addView(top, Look.wide());
        first.addView(look.gap(8));

        Modules tiles = new Modules(this);
        tiles.addView(look.action(R.drawable.ic_send, "Send files", "From here to your Mac", false, here, this::choose));
        tiles.addView(look.action(R.drawable.ic_display, "Second display", "This phone as a screen", false, here, () -> startActivity(new Intent(this, DisplayActivity.class))));
        tiles.addView(look.action(R.drawable.ic_clip, "Clipboard", "Send what you copied", false, here, () -> l.clips.read(this)));
        tiles.addView(look.action(R.drawable.ic_find, isRinging ? "Stop the sound" : "Find my Mac", isRinging ? "Your Mac is ringing" : "Let it make a sound", isRinging, here, () -> {
            isRinging = !isRinging;
            Wire.Ring r = new Wire.Ring();
            r.on = isRinging;
            l.tell(r);
            draw();
        }));
        first.addView(tiles, Look.wide());
        if (done < all.size()) {
            first.addView(look.gap(24));
            first.addView(progress(done, all.size()), Look.wide());
        }
        for (Object[] g : GROUPS) {
            if (second.getChildCount() > 0) second.addView(look.gap(24));
            View name = look.heading((String) g[0]);
            // Where the words below it begin.
            name.setPadding(look.px(16), 0, look.px(16), 0);
            second.addView(name);
            second.addView(look.gap(8));
            List<View> each = new ArrayList<>();
            for (Feature f : all) if (List.of(g).indexOf(f.title) > 0) each.add(look.setting(f.title, f.what, f.on.getAsBoolean(), () -> explain(f, null)));
            if (g == GROUPS[0]) each.add(look.setting("Hide the connection notice", "The one shown while connected", isHidden(), this::explainNotice));
            second.addView(look.group(each), Look.wide());
        }

        android.content.res.Configuration c = getResources().getConfiguration();
        if (c.screenWidthDp >= 640 * Math.max(1, c.fontScale)) {
            LinearLayout both = look.row();
            both.setGravity(Gravity.TOP);
            both.setBaselineAligned(false);
            LinearLayout.LayoutParams a = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1), b = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            b.setMarginStart(look.px(24));
            both.addView(first, a);
            both.addView(second, b);
            page.addView(both, Look.wide());
        } else {
            page.addView(first, Look.wide());
            page.addView(look.gap(24));
            page.addView(second, Look.wide());
        }
    }

    private static final Object[][] GROUPS = {
            {"Connection", "Stay connected", "Alerts", "Connect without Wi-Fi"},
            {"Messages and calls", "Notifications", "Texts", "Calls", "Silence from the Mac"},
            {"Screen and files", "Mouse and keyboard", "Files and photos", "Camera and mic", "Web pages", "App windows and call sound"}};

    private View mac(Map.Entry<Integer, Wire.Device> m) {
        int number = m.getKey();
        String name = m.getValue().name;
        boolean here = m.getValue().link == Wire.LinkState.Connected, parted = m.getValue().link == Wire.LinkState.Parted;
        String state = here ? "Connected" : parted ? "Disconnected" : m.getValue().link == Wire.LinkState.Connecting ? "Looking for it" : "Not reachable";
        String words = here ? "Remove it and it can no longer connect to this phone until you pair again."
                : parted ? "It stays disconnected until you tap Connect, here or on the Mac. Both stay paired."
                : "Check that both are on the same Wi-Fi. They then connect by themselves. If this phone was removed on the Mac, remove the Mac here and add it again.";
        Button remove = look.button("Remove", Look.Kind.CRITICAL, () -> {
            dismiss();
            remove(number);
        });
        Button last = parted ? look.button("Connect", Look.Kind.SOLID, () -> {
            dismiss();
            LinkService l = LinkService.get();
            if (l != null) l.part(number, false);
        }) : look.button("Done", Look.Kind.SOLID, this::dismiss);
        return look.device(R.drawable.ic_laptop, name, state, here, () -> ask(state, name, words, null, remove, last));
    }

    /** Files from anywhere on the phone. */
    private void choose() {
        try {
            startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), CHOSEN);
        } catch (android.content.ActivityNotFoundException e) {
            android.widget.Toast.makeText(this, "This phone has no app to choose files with", android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private static final int CHOSEN = 7;

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == SCAN && data != null) {
            scanned(data);
            return;
        }
        LinkService l = LinkService.get();
        Wire.Device mac = LinkService.connected();
        if (code != CHOSEN || result != RESULT_OK || data == null || l == null) return;
        List<Uri> files = new ArrayList<>();
        android.content.ClipData many = data.getClipData();
        for (int i = 0; many != null && i < many.getItemCount(); i++) files.add(many.getItemAt(i).getUri());
        if (files.isEmpty() && data.getData() != null) files.add(data.getData());
        if (files.isEmpty()) return;
        boolean any = ShareActivity.send(this, l, files);
        android.widget.Toast.makeText(this, !any ? "This could not be read" : mac == null ? "Your Mac is not connected" : "Sending to " + mac.name, android.widget.Toast.LENGTH_SHORT).show();
    }

    private void remove(int number) {
        LinkService l = LinkService.get();
        if (l == null) return;
        // Only a Mac that is there can be told; others find out when they are paired again.
        l.local(number, new Wire.Unpaired());
        l.main.postDelayed(() -> l.forget(number), 300);
    }

    /** How far the setup is, and the way on. Gone once everything is on. */
    private View progress(int done, int all) {
        LinearLayout m = look.module();
        LinearLayout words = look.row();
        words.addView(look.name("What your Mac can use"), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        words.addView(look.meta(done + " of " + all));
        m.addView(words);
        m.addView(look.gap(12));
        m.addView(new Segments(this, done, all, look.ink), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, look.px(8)));
        m.addView(look.gap(16));
        m.addView(look.button(done == 0 ? "Start" : "Continue", done == 0 ? Look.Kind.SOLID : Look.Kind.QUIET, () -> {
            isGuiding = true;
            isFirst = false;
            asked.clear();
            guide();
        }));
        return m;
    }

    /** What it does before Android's own question; and once it is on, the way back. */
    private void explain(Feature f, String over) {
        boolean on = f.on.getAsBoolean();
        boolean mayBeGrey = !on && fromFile && (f.title.equals(NOTES) || f.title.equals(CONTROL));
        String words = f.why + (on ? "" : steps(f.title)) + (mayBeGrey ? "\n\nIs the switch grey, or refused? Tap App info below and choose Allow restricted settings: behind the three dots at the top, or at the end of the page. Then try again." : "");
        Button go = on ? f.end != null ? described("Turn off", f, Look.Kind.CRITICAL, f.end) : described("Settings", f, Look.Kind.QUIET, () -> open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self())))
                : described("Allow", f, Look.Kind.SOLID, f.ask);
        Button info = look.button("App info", Look.Kind.QUIET, () -> open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self())));
        Button no = over != null ? look.button("Skip", Look.Kind.QUIET, () -> {
            dismiss();
            guide();
        }) : mayBeGrey ? info
                : look.button(on ? "Done" : "Not now", Look.Kind.QUIET, this::dismiss);
        ask(over != null ? over : on ? "On" : "Off", f.title, words, null, over != null && mayBeGrey ? new View[] {no, go, info} : new View[] {no, go});
    }

    /** Some makers stop apps in the background in spite of Android's own answer, each with a switch of its own. */
    private static String maker() {
        switch (Build.MANUFACTURER.toLowerCase(java.util.Locale.ROOT)) {
            case "samsung":
                return "\n\nIf the link still ends after a while: Settings, Battery, Background usage limits, Never sleeping apps. Add AnyPhone.";
            case "xiaomi": case "redmi": case "poco":
                return "\n\nXiaomi also needs this: Settings, Apps, Manage apps, AnyPhone. Turn on Autostart, and set Battery saver to No restrictions.";
            case "oppo": case "realme": case "oneplus":
                return "\n\nThis phone may also need this: Settings, Apps, AnyPhone, Battery usage. Turn on Allow background activity.";
            case "vivo": case "iqoo":
                return "\n\nThis phone may also need this: Settings, Battery, background power consumption. Allow it for AnyPhone.";
            case "huawei": case "honor":
                return "\n\nThis phone may also need this: Settings, Battery, App launch. Set AnyPhone to Manage manually and leave all switches on.";
            default:
                return "";
        }
    }

    private boolean isHidden() {
        android.app.NotificationChannel c = getSystemService(NotificationManager.class).getNotificationChannel(LinkService.QUIET);
        return c != null && c.getImportance() == NotificationManager.IMPORTANCE_NONE;
    }

    /** Only Android's own switch can hide what a running service has to show. */
    private void explainNotice() {
        boolean hidden = isHidden();
        ask(hidden ? "Hidden" : "Shown", "Connection notice", "It goes by itself while no Mac is connected, as long as Notifications and Stay connected are on. AnyPhone works with or without it. While your Mac shows this screen, the phone still says so.\n\n"
                + "1. Tap Open settings.\n2. Turn " + (hidden ? "on" : "off") + " the switch for Connection.\n3. Come back here.", null,
                look.button("Not now", Look.Kind.QUIET, this::dismiss), look.button("Open settings", Look.Kind.SOLID, () -> {
                    dismiss();
                    open(new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                            .putExtra(Settings.EXTRA_CHANNEL_ID, LinkService.QUIET));
                }));
    }

    /** What to tap once Android has taken over. */
    private static String steps(String title) {
        switch (title) {
            case "Stay connected":
                return "\n\n1. Tap Allow here.\n2. Tap Allow again when Android asks." + maker();
            case "Alerts": case NEARBY:
                return "\n\n1. Tap Allow here.\n2. Tap Allow again when Android asks.";
            case "Texts": case "Calls":
                return "\n\n1. Tap Allow here.\n2. Android may ask more than once. Tap Allow each time.";
            case "Camera and mic":
                return "\n\n1. Tap Allow here.\n2. Choose While using the app, for both.";
            case NOTES:
                return "\n\n1. Tap Allow here.\n2. If you see a list, tap AnyPhone.\n3. Turn on the switch, then tap Allow.\n4. Come back here.";
            case CONTROL:
                return "\n\n1. Tap Allow here.\n2. Find AnyPhone. It may be under Installed apps, Downloaded apps or Installed services.\n3. Tap it, turn on the switch, then tap Allow.\n4. Come back here.";
            case "Files and photos":
                return Build.VERSION.SDK_INT >= 30 ? "\n\n1. Tap Allow here.\n2. If you see a list, tap AnyPhone.\n3. Turn on the switch.\n4. Come back here." : "\n\n1. Tap Allow here.\n2. Tap Allow again when Android asks.";
            case "Silence from the Mac":
                return "\n\n1. Tap Allow here.\n2. Tap AnyPhone and turn on the switch, then tap Allow.\n3. Come back here.";
            default:
                return "";
        }
    }

    private Button described(String label, Feature f, Look.Kind kind, Runnable press) {
        Button b = look.button(label, kind, () -> {
            dismiss();
            press.run();
        });
        b.setContentDescription(label + ": " + f.title);
        return b;
    }

    /** The next one that is off, until there is none left. */
    private void guide() {
        if (!isGuiding) return;
        List<Feature> all = features();
        if (isFirst) all.removeIf(f -> f.title.equals(CABLE));
        for (int i = 0; i < all.size(); i++) {
            Feature f = all.get(i);
            if (f.on.getAsBoolean() || !asked.add(f.title)) continue;
            explain(f, (i + 1) + " of " + all.size());
            return;
        }
        isGuiding = false;
    }

    private static final String GUIDED = "guided", CABLE = "App windows and call sound";
    private static final String NOTES = "Notifications", CONTROL = "Mouse and keyboard", NEARBY = "Connect without Wi-Fi";

    private List<Feature> features() {
        List<Feature> all = new ArrayList<>();
        all.add(new Feature("Stay connected", "Also while the phone sleeps", "Keeps working while the phone sleeps.",
                () -> getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName()),
                () -> open(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, self()))));
        if (Build.VERSION.SDK_INT >= 33) {
            all.add(permissions("Alerts", "Files received, questions from your Mac", "Tells you about files received, and asks before your Mac uses the screen or camera.",
                    Manifest.permission.POST_NOTIFICATIONS));
        }
        ComponentName notes = NotifyService.name(this);
        all.add(new Feature(NOTES, "See and answer them on the Mac", "See and answer them on the Mac, and control what plays.",
                () -> getSystemService(NotificationManager.class).isNotificationListenerAccessGranted(notes),
                () -> open(Build.VERSION.SDK_INT >= 30
                        ? new Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, notes.flattenToString())
                        : new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))));
        all.add(permissions("Texts", "Read and send from the Mac", "Read and send messages from the Mac, with the names from your contacts.",
                Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS, Manifest.permission.READ_CONTACTS));
        all.add(permissions("Calls", "Answer and dial from the Mac", "See who is calling on the Mac. Answer, decline and dial from there.",
                Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG,
                Manifest.permission.ANSWER_PHONE_CALLS, Manifest.permission.CALL_PHONE));
        all.add(new Feature(CONTROL, "Use this phone with the ones of your Mac", "Use this phone with the Mac's mouse and keyboard. What you copy arrives there by itself.",
                () -> TouchService.get() != null,
                () -> open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))));
        if (Build.VERSION.SDK_INT >= 30) {
            all.add(new Feature("Files and photos", "Browse them in a Mac window", "Browse this phone in a Mac window.",
                    Environment::isExternalStorageManager,
                    () -> open(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, self()))));
        } else {
            all.add(permissions("Files and photos", "Browse them in a Mac window", "Browse this phone in a Mac window.",
                    Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE));
        }
        all.add(permissions("Camera and mic", "Use them on the Mac, scan pages", "Use this phone as a camera or microphone, and scan pages into the Mac.",
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO));
        all.add(new Feature(CABLE, "One setup with your Mac, two minutes",
                "Open apps in windows of their own, talk through the Mac during calls, and show this screen without a question each time. One setup with your Mac, about two minutes.",
                () -> LinkService.get() != null && LinkService.get().extra.isOn(), this::explainSetup, () -> {
                    LinkService.get().extra.allow(false);
                    page.postDelayed(this::draw, 500);
                }));
        if (Nearby.isPossible(this)) {
            all.add(permissions(NEARBY, "For places where the two share none", "Your Mac finds this phone over Bluetooth, and the phone opens a small network just for the two. The Mac has no internet meanwhile.", Nearby.NEEDS));
        }
        all.add(new Feature("Web pages", "Go on reading on the other device", "Go on reading on the other device. Private tabs stay private.",
                () -> LinkService.get() != null && LinkService.get().pages.isAllowed() && TouchService.get() != null, () -> allowPages(true), () -> allowPages(false)));
        all.add(new Feature("Silence from the Mac", "Your Mac may mute this phone", "Your Mac may then switch this phone to ring, vibrate or silent, and turn Do Not Disturb on and off. Allowing it changes nothing by itself.",
                () -> getSystemService(NotificationManager.class).isNotificationPolicyAccessGranted(),
                () -> open(new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))));
        return all;
    }

    private void allowPages(boolean yes) {
        LinkService l = LinkService.get();
        if (l == null) return;
        l.pages.allow(yes);
        // The address is read through the same service as mouse and keyboard.
        if (yes && TouchService.get() == null) open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        // Nothing of Android's opened, so there is no coming back that would go on.
        else if (isGuiding) guide();
        draw();
    }

    /** Android opens this door only by hand, so the least that can be done is to lead there. */
    private void explainSetup() {
        boolean open = Settings.Global.getInt(getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1;
        Button close = look.button("Close", Look.Kind.QUIET, this::dismiss);
        if (open) {
            ask("On the Mac, choose Set Up More", "Set up with your Mac", "1. Connect this phone to the Mac with a cable.\n\n"
                    + "2. Turn on USB debugging, and allow the Mac when this phone asks.\n\n3. On the Mac, click Set Up.", null,
                    close, look.button("Open settings", Look.Kind.SOLID, () -> {
                        dismiss();
                        open(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(":settings:fragment_args_key", "enable_adb"));
                    }));
        } else {
            ask("First, once", "Set up with your Mac", "Android hides the setting for this until you ask for it.\n\n"
                    + "Open About phone and find Build number. On Samsung phones it is under Software information. Tap it seven times, then come back here.", null,
                    close, look.button("About phone", Look.Kind.SOLID, () -> {
                        dismiss();
                        open(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS));
                    }));
        }
    }

    private Feature permissions(String title, String what, String why, String... names) {
        BooleanSupplier on = () -> {
            for (String n : names) if (checkSelfPermission(n) != PackageManager.PERMISSION_GRANTED) return false;
            return true;
        };
        return new Feature(title, what, why, on, () -> requestPermissions(names, title.length()));
    }

    /** After a second refusal Android no longer asks; then only its settings can change it. */
    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        for (int i = 0; i < results.length; i++) {
            if (results[i] != PackageManager.PERMISSION_GRANTED && !shouldShowRequestPermissionRationale(names[i])) {
                open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self()));
                break;
            }
        }
        LinkService l = LinkService.get();
        if (l != null) {
            l.work.post(l.texts::sendRecent);
            l.nearby.tell();
        }
        draw();
        if (isGuiding && sheet == null) guide();
    }

    private Uri self() {
        return Uri.fromParts("package", getPackageName(), null);
    }

    private void open(Intent i) {
        try {
            startActivity(i);
        } catch (android.content.ActivityNotFoundException e) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }
}
