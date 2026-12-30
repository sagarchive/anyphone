// android/src/app/anyphone/LinkService.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Keeps the engine running and passes messages between it and the parts that know Android. */
public final class LinkService extends Service implements Engine.Listener, VideoEncoder.Out {
    static final String TAG = "AnyPhone";
    static final String QUIET = "link", ALERTS = "alerts", PAGES = "pages", WATCHED = "watched";
    private static final int ID = 1;
    private static volatile LinkService running;

    /** What the screen shows. Changed on the main thread only. */
    static final TreeMap<Integer, Wire.Device> devices = new TreeMap<>();
    static String check, problem;
    /** Pairing led to a connection; the screen has not taken notice yet. */
    static boolean hasJoined;
    /** The code this phone is dialling with, until the Mac answers with digits to compare. */
    static String joining;
    static Runnable changed;

    final Handler main = new Handler(Looper.getMainLooper());
    /** For everything slow: reading messages, pictures, folders. */
    Handler work;
    Status status;
    Texts texts;
    Calls calls;
    Media media;
    Storage storage;
    Mirror mirror;
    Eye eye;
    Mic mic;
    Clips clips;
    Extra extra;
    Pages pages;
    Widgets widgets;
    private Beside beside;
    private DisplayManager.DisplayListener turns;
    private Finder finder;
    Nearby nearby;
    private Engine engine;
    private boolean stopping;
    private String pendingCode;
    private long lastStart;

    static LinkService get() {
        return running;
    }

    static void start(Context c) {
        c.startForegroundService(new Intent(c, LinkService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(
                new NotificationChannel(QUIET, "Connection", NotificationManager.IMPORTANCE_MIN));
        nm.createNotificationChannel(
                new NotificationChannel(ALERTS, "From your Mac", NotificationManager.IMPORTANCE_HIGH));
        nm.createNotificationChannel(
                new NotificationChannel(PAGES, "Web pages open on your Mac", NotificationManager.IMPORTANCE_LOW));
        // Of its own, so that it is still said where the notice about the connection is hidden.
        nm.createNotificationChannel(
                new NotificationChannel(WATCHED, "Your Mac shows this screen", NotificationManager.IMPORTANCE_LOW));
        isStarting = true;
        show(0);
        HandlerThread t = new HandlerThread("work");
        t.start();
        work = new Handler(t.getLooper());
        status = new Status(this);
        texts = new Texts(this);
        calls = new Calls(this);
        media = new Media(this);
        storage = new Storage(this);
        mirror = new Mirror(this);
        eye = new Eye(this);
        mic = new Mic(this);
        clips = new Clips(this);
        extra = new Extra(this);
        pages = new Pages(this);
        widgets = new Widgets(this);
        beside = new Beside(this);
        finder = new Finder(this);
        nearby = new Nearby(this);
        running = this;
        turns = new DisplayManager.DisplayListener() {
            @Override public void onDisplayChanged(int id) {
                if (id == Display.DEFAULT_DISPLAY) sendScreen();
            }

            @Override public void onDisplayAdded(int id) {}

            @Override public void onDisplayRemoved(int id) {}
        };
        getSystemService(DisplayManager.class).registerDisplayListener(turns, main);
        startEngine();
        getSystemService(ConnectivityManager.class)
                .registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network n) {
                        local(new Wire.NetworkChanged());
                        main.post(finder::restart);
                    }

                    @Override public void onLost(Network n) {
                        local(new Wire.NetworkChanged());
                    }
                }, work);
        // Starting this phone's own hotspot changes nothing for the callback above.
        IntentFilter shared = new IntentFilter("android.net.conn.TETHER_STATE_CHANGED");
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(hotspot, shared, RECEIVER_EXPORTED);
        else registerReceiver(hotspot, shared);
        NotifyService.reconnect(this);
    }

    private final BroadcastReceiver hotspot = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            local(new Wire.NetworkChanged());
            finder.restart();
        }
    };

    @Override public int onStartCommand(Intent i, int flags, int id) {
        isStarting = true;
        show(0);
        if (i != null && DISCONNECT.equals(i.getAction())) partAll();
        if (i != null && CONNECT.equals(i.getAction()) && parted() >= 0) part(parted(), false);
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent i) {
        return null;
    }

    @Override public void onDestroy() {
        stopping = true;
        unregisterReceiver(hotspot);
        running = null;
        mirror.stop();
        eye.stop();
        mic.stop();
        getSystemService(DisplayManager.class).unregisterDisplayListener(turns);
        widgets.hideAll();
        beside.hide();
        finder.stop();
        finder.stopCodes();
        nearby.stop();
        engine.stop();
        work.getLooper().quitSafely();
        super.onDestroy();
    }

    private static final String CONNECT = "connect", DISCONNECT = "disconnect";

    private Notification.Action choice(String title, String what) {
        Intent i = new Intent(this, LinkService.class).setAction(what);
        return new Notification.Action.Builder(null, title, PendingIntent.getService(this, 0, i, PendingIntent.FLAG_IMMUTABLE)).build();
    }

    /** {@code extra}: further foreground types, needed while the camera, microphone or screen is live. */
    void show(int extra) {
        Wire.Device on = connected();
        boolean hide = on == null && (extra | live) == 0 && !isWatched && livesWithoutNotice();
        if (hide && isBare && !isStarting) return;
        int parted = parted();
        String mac;
        synchronized (devices) {
            mac = devices.isEmpty() ? null : devices.values().iterator().next().name;
        }
        Notification.Builder n = new Notification.Builder(this, isWatched ? WATCHED : QUIET)
                .setSmallIcon(R.drawable.ic_link)
                .setContentTitle(on == null ? parted >= 0 ? "Disconnected from " + name(parted) : mac == null ? "No Mac added yet" : "Waiting for " + mac : isWatched ? on.name + " shows this screen"
                        : "Connected to " + on.name)
                .setContentIntent(PendingIntent.getActivity(this, 0,
                        new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true);
        if (on != null) n.addAction(choice("Disconnect", DISCONNECT));
        else if (parted >= 0) n.addAction(choice("Connect", CONNECT));
        try {
            startForeground(ID, n.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE | extra | live);
        } catch (IllegalStateException refused) {
            // Android 12 and later, once the battery exemption is gone: the next opening of the app brings it back.
            Log.w(TAG, "notice", refused);
        }
        // After the call above, which Android demands of every start.
        if (hide) stopForeground(STOP_FOREGROUND_REMOVE);
        isBare = hide;
        isStarting = false;
    }

    /** Runs without the notice; Android has just started it and wants to see one. */
    private boolean isBare, isStarting;

    /**
     * Android keeps the app running for its access to notifications, and lets it return to the foreground because it is
     * exempt from saving battery. Without either, the notice is what keeps the phone findable.
     */
    private boolean livesWithoutNotice() {
        return NotifyService.get() != null && getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName());
    }

    private int live;
    private boolean isWatched;

    /** The helper shows the screen without Android's own sign for it, so say it ourselves. */
    void watched(Wire.Record r) {
        if (r instanceof Wire.StreamInfo && ((Wire.StreamInfo) r).stream == Mirror.VIDEO) isWatched = true;
        else if (r == null || r instanceof Wire.StreamStop && ((Wire.StreamStop) r).stream == Mirror.VIDEO) isWatched = false;
        else return;
        show(0);
    }

    /** Adds or removes a foreground type for as long as something live runs. */
    void setLive(int type, boolean on) {
        live = on ? live | type : live & ~type;
        show(0);
    }

    /** Disconnects and stays paired, or connects again. Holds until somebody chooses the other, here or on the Mac. */
    void part(int number, boolean on) {
        Wire.Part p = new Wire.Part();
        p.on = on;
        local(number, p);
    }

    void partAll() {
        List<Integer> up = new ArrayList<>();
        synchronized (devices) {
            for (Map.Entry<Integer, Wire.Device> d : devices.entrySet()) if (d.getValue().link == Wire.LinkState.Connected) up.add(d.getKey());
        }
        for (int number : up) part(number, true);
    }

    static String name(int number) {
        synchronized (devices) {
            Wire.Device d = devices.get(number);
            return d == null ? "your Mac" : d.name;
        }
    }

    /** The number of a Mac that was disconnected by hand, or -1. */
    static int parted() {
        synchronized (devices) {
            for (Map.Entry<Integer, Wire.Device> d : devices.entrySet()) if (d.getValue().link == Wire.LinkState.Parted) return d.getKey();
        }
        return -1;
    }

    static boolean isParted(int number) {
        synchronized (devices) {
            Wire.Device d = devices.get(number);
            return d != null && d.link == Wire.LinkState.Parted;
        }
    }

    static Wire.Device connected() {
        synchronized (devices) {
            for (Wire.Device d : devices.values()) {
                if (d.link == Wire.LinkState.Connected) return d;
            }
        }
        return null;
    }

    private void startEngine() {
        lastStart = System.currentTimeMillis();
        String name = Settings.Global.getString(getContentResolver(), Settings.Global.DEVICE_NAME);
        File in = Storage.isAllowed(this)
                ? Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                : getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        try {
            engine = new Engine(Arrays.asList(
                    getApplicationInfo().nativeLibraryDir + "/libanyphone.so", "serve",
                    "--home", new File(getFilesDir(), "engine").getPath(),
                    "--downloads", in.getPath(),
                    "--name", name == null ? Build.MODEL : name), this);
            // Asked for while the engine was starting again.
            if (joining != null) join(joining);
        } catch (IOException e) {
            Log.e(TAG, "engine", e);
            fail("The connection engine could not start on this phone.");
        }
    }

    // ---- to the engine ------------------------------------------------------------------------

    void local(Wire.Record r) {
        Engine e = engine;
        if (e != null) e.send(0, r);
    }

    void local(int device, Wire.Record r) {
        Engine e = engine;
        if (e != null) e.send(device, r);
    }

    /** To every connected Mac. */
    void tell(Wire.Record r) {
        local(Engine.EVERYONE, r);
    }

    @Override public void live(int stream, int kind, byte[] data, int from, int length) {
        Engine e = engine;
        if (e != null) e.sendLive(Engine.EVERYONE, stream, kind, data, from, length);
        if (kind != Engine.SOUND && Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "picture " + stream + " leaves: " + length + " bytes");
    }

    void join(String code) {
        check = problem = null;
        joining = code;
        Wire.Join j = new Wire.Join();
        j.code = code;
        // The QR code says where the Mac is; typed digits do not.
        if (code.matches("\\d{8}")) {
            finder.codes(macs -> {
                j.near.addAll(macs);
                local(j);
            });
        } else {
            local(j);
        }
        if (changed != null) changed.run();
    }

    /** Hangs up for real, so a late Allow on the Mac no longer pairs. The engine starts again by itself. */
    void cancelJoin() {
        check = problem = joining = null;
        finder.stopCodes();
        if (engine != null) engine.stop();
        if (changed != null) changed.run();
    }

    void sendFile(File f, boolean deleteAfter) {
        Wire.SendFile s = new Wire.SendFile();
        s.path = f.getPath();
        s.deleteAfter = deleteAfter;
        // To one Mac, the one whose name the app says.
        int to = Engine.EVERYONE;
        synchronized (devices) {
            for (Map.Entry<Integer, Wire.Device> d : devices.entrySet()) {
                if (d.getValue().link == Wire.LinkState.Connected && to == Engine.EVERYONE) to = d.getKey();
            }
        }
        local(to, s);
    }

    // ---- from the engine ----------------------------------------------------------------------

    @Override public void onStopped() {
        main.post(() -> {
            if (stopping) return;
            // Not in a tight loop, should it ever fail at once.
            long wait = Math.max(0, lastStart + 3000 - System.currentTimeMillis());
            main.postDelayed(this::startEngine, wait);
        });
    }

    @Override public void onLive(int device, int stream, int kind, byte[] data) {
        if (stream == CallSound.TO_CALL) extra.live(stream, kind, data);
        if (stream == DisplayActivity.STREAM) DisplayActivity.take(kind, data);
    }

    @Override public void onRecord(int device, Wire.Record r) {
        if (r instanceof Wire.Pointer || r instanceof Wire.Scroll || r instanceof Wire.Key
                || r instanceof Wire.Typed) {
            if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "input arrived");
            if (Beside.is(r)) {
                main.post(() -> beside.act(r));
                return;
            }
            if (extra.pass(r)) return;
            main.post(() -> {
                TouchService t = TouchService.get();
                if (t != null) t.act(r);
            });
        } else if (r instanceof Wire.Device || r instanceof Wire.PairingCheck
                || r instanceof Wire.Problem || r instanceof Wire.FileDone) {
            main.post(() -> onState(device, r));
        } else {
            work.post(() -> {
                try {
                    handle(device, r);
                } catch (RuntimeException e) {
                    // A missing permission or a maker's quirk must not take the connection down.
                    Log.w(TAG, r.getClass().getSimpleName(), e);
                }
            });
        }
    }

    private void onState(int number, Wire.Record r) {
        if (r instanceof Wire.Device) {
            Wire.Device d = (Wire.Device) r, before;
            synchronized (devices) {
                before = devices.put(number, d);
            }
            boolean now = d.link == Wire.LinkState.Connected;
            if (now && (before == null || before.link != Wire.LinkState.Connected)) {
                if (check != null || joining != null) hasJoined = true;
                check = joining = problem = null;
            }
            if (now) {
                if (before == null || before.link != Wire.LinkState.Connected) {
                    // A Mac that slept did not notice the gap and still shows what went on before it.
                    Wire.StreamStop all = new Wire.StreamStop();
                    all.stream = 0;
                    local(number, all);
                }
                work.post(this::greet);
                finder.restart();
            } else if (before != null && before.link == Wire.LinkState.Connected) {
                mirror.stop();
                eye.stop();
                mic.stop();
                closeExtras();
                widgets.hideAll();
                beside.hide();
                pages.gone();
                DisplayActivity.end();
                // Try again right away and often, and listen for the Mac to announce itself.
                local(new Wire.NetworkChanged());
                finder.restart();
            } else if (before == null) {
                // Just started, and this Mac may have another address by now.
                finder.restart();
            }
            nearby.update();
            show(0);
        } else if (r instanceof Wire.PairingCheck) {
            check = ((Wire.PairingCheck) r).check;
            joining = null;
        } else if (r instanceof Wire.Problem) {
            fail(((Wire.Problem) r).text);
        } else {
            storage.arrived((Wire.FileDone) r);
        }
        if (changed != null) changed.run();
    }

    private void fail(String text) {
        problem = text;
        // Nothing is left to compare once pairing failed.
        check = joining = null;
        if (changed != null) changed.run();
    }

    /** Everything a Mac needs to know when it (re)connects. */
    private void greet() {
        status.send();
        extra.tell();
        calls.send();
        nearby.tell();
        sent = null;
        sendScreen();
        main.post(pages::forget);
        media.send();
        texts.sendRecent();
        NotifyService n = NotifyService.get();
        if (n != null) n.sendAll();
    }

    private void handle(int device, Wire.Record r) {
        if (r instanceof Wire.ClipArrived) clips.arrived((Wire.ClipArrived) r);
        else if (r instanceof Wire.Acted) NotifyService.act((Wire.Acted) r);
        else if (r instanceof Wire.Removed) NotifyService.dismiss((Wire.Removed) r);
        else if (r instanceof Wire.IconWanted) NotifyService.sendIcon(this, ((Wire.IconWanted) r).app);
        else if (r instanceof Wire.SmsSend) texts.send((Wire.SmsSend) r);
        else if (r instanceof Wire.SmsHistory) texts.history((Wire.SmsHistory) r);
        else if (r instanceof Wire.CallCommand) calls.act((Wire.CallCommand) r);
        else if (r instanceof Wire.Dial) calls.dial((Wire.Dial) r);
        else if (r instanceof Wire.MediaCommand) media.act((Wire.MediaCommand) r);
        else if (r instanceof Wire.Settings) status.apply((Wire.Settings) r);
        else if (r instanceof Wire.Ring) status.ring(((Wire.Ring) r).on);
        else if (r instanceof Wire.Link) open(((Wire.Link) r).url);
        else if (r instanceof Wire.ListWanted) storage.list((Wire.ListWanted) r);
        else if (r instanceof Wire.Fetch) storage.fetch((Wire.Fetch) r);
        else if (r instanceof Wire.Remove) storage.remove((Wire.Remove) r);
        else if (r instanceof Wire.ThumbnailWanted) storage.thumbnail((Wire.ThumbnailWanted) r);
        else if (r instanceof Wire.MirrorStart) mirror((Wire.MirrorStart) r);
        else if (r instanceof Wire.AppsWanted) sendApps();
        else if (r instanceof Wire.Page) pages.show((Wire.Page) r);
        else if (r instanceof Wire.DisplayWanted) display(((Wire.DisplayWanted) r).on);
        else if (r instanceof Wire.CaptureWanted) main.post(() -> CaptureActivity.open(this, (Wire.CaptureWanted) r));
        else if (r instanceof Wire.WidgetsWanted) widgets.list();
        else if (r instanceof Wire.Headset) main.post(() -> HeadsetActivity.open(this, ((Wire.Headset) r).address));
        else if (r instanceof Wire.Nearby) {
            Wire.Device d = devices.get(device);
            if (d != null) nearby.take(d.id, (Wire.Nearby) r);
        }
        else if (r instanceof Wire.Unpaired) main.post(() -> {
            Wire.Device d = devices.get(device);
            problem = (d == null ? "Your Mac" : d.name) + " removed this phone. Pair again to use them together.";
            forget(device);
        });
        else if (r instanceof Wire.WidgetShow) main.post(() -> widgets.show((Wire.WidgetShow) r));
        else if (r instanceof Wire.WidgetTap) main.post(() -> widgets.tap((Wire.WidgetTap) r));
        else if (r instanceof Wire.WidgetHide) main.post(() -> widgets.hide(((Wire.WidgetHide) r).slot));
        else if (r instanceof Wire.CameraStart) eye.start((Wire.CameraStart) r);
        else if (r instanceof Wire.MicStart) mic.start((Wire.MicStart) r);
        else if (r instanceof Wire.StreamStop) stopStream(((Wire.StreamStop) r).stream);
        else if (r instanceof Wire.KeyPictureWanted) keyPicture(((Wire.KeyPictureWanted) r).stream, true);
        else if (r instanceof Wire.KeyframeWanted) keyPicture(((Wire.KeyframeWanted) r).stream, false);
    }

    /** The engine's number for a paired Mac. */
    int number(String id) {
        synchronized (devices) {
            for (Map.Entry<Integer, Wire.Device> d : devices.entrySet()) if (d.getValue().id.equals(id)) return d.getKey();
        }
        return 0;
    }

    void forget(int number) {
        local(number, new Wire.Forget());
        Wire.Device was;
        synchronized (devices) {
            was = devices.remove(number);
        }
        if (was != null) nearby.forget(was.id);
        show(0);
        if (changed != null) changed.run();
    }

    private void mirror(Wire.MirrorStart m) {
        if (m.stream == 0) m.stream = Mirror.VIDEO;
        if (extra.carriesScreens()) {
            // The helper needs no answer from the user, so one given before is handed back.
            main.post(mirror::stop);
            extra.pass(m);
        } else if (m.stream == Mirror.VIDEO) {
            main.post(() -> mirror.ask(m));
        }
    }

    /** The Mac is gone: nothing it asked for may go on unseen. */
    private void closeExtras() {
        Wire.CallCommand c = new Wire.CallCommand();
        c.act = Wire.CallAct.SpeakOnPhone;
        extra.pass(c);
        for (int stream = Mirror.VIDEO; stream < Panes.FIRST + 16; stream++) {
            Wire.StreamStop s = new Wire.StreamStop();
            s.stream = stream;
            extra.pass(s);
        }
    }

    private void sendApps() {
        PackageManager p = getPackageManager();
        Wire.Apps all = new Wire.Apps();
        for (ResolveInfo i : p.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
            Wire.App a = new Wire.App();
            a.id = i.activityInfo.packageName;
            a.name = i.loadLabel(p).toString();
            if (!a.id.equals(getPackageName())) all.all.add(a);
        }
        all.all.sort((x, y) -> x.name.compareToIgnoreCase(y.name));
        tell(all);
    }

    private void stopStream(int stream) {
        if (stream == Mirror.VIDEO || stream >= Panes.FIRST) {
            Wire.StreamStop s = new Wire.StreamStop();
            s.stream = stream;
            extra.pass(s);
        }
        if (stream == Mirror.VIDEO) mirror.stop();
        if (stream == Eye.VIDEO) eye.stop();
        if (stream == Mic.SOUND) mic.stop();
        if (stream == DisplayActivity.STREAM) DisplayActivity.end();
    }

    private void display(boolean on) {
        if (on) main.post(() -> ask(new Intent(this, DisplayActivity.class), "Use this phone as a display?", "Tap to extend your Mac's desktop"));
        else DisplayActivity.end();
    }

    private String sent;

    /** The Mac moves its pointer across this screen, so it has to know its shape. */
    void sendScreen() {
        Point p = new Point();
        getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p);
        Wire.Screen s = new Wire.Screen();
        s.width = p.x;
        s.height = p.y;
        s.dpi = getResources().getConfiguration().densityDpi;
        s.usable = TouchService.get() != null;
        String now = s.width + " " + s.height + " " + s.dpi + " " + s.usable;
        if (now.equals(sent)) return;
        sent = now;
        tell(s);
    }

    private void keyPicture(int stream, boolean linkIsSlow) {
        if (linkIsSlow) {
            Wire.KeyPictureWanted k = new Wire.KeyPictureWanted();
            k.stream = stream;
            extra.pass(k);
        } else {
            Wire.KeyframeWanted k = new Wire.KeyframeWanted();
            k.stream = stream;
            extra.pass(k);
        }
        VideoEncoder e = stream == Mirror.VIDEO ? mirror.encoder() : stream == Eye.VIDEO ? eye.encoder() : null;
        if (e != null) e.keyPicture(linkIsSlow);
    }

    private void open(String url) {
        Uri u = Uri.parse(url);
        if (!"http".equals(u.getScheme()) && !"https".equals(u.getScheme())) return;
        ask(new Intent(Intent.ACTION_VIEW, u), "Link from your Mac", url);
    }

    private int questions;

    /**
     * Opens a screen now if Android allows it from the background, which it does while the
     * accessibility service is on; otherwise a notification offers it.
     */
    void ask(Intent i, String title, String text) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        TouchService t = TouchService.get();
        Log.i(TAG, "opens " + title + (t != null ? " at once" : " from a notification"));
        if (t != null) {
            boolean isLive = i.getComponent() != null && LiveActivity.class.getName().equals(i.getComponent().getClassName());
            int number = ++questions;
            t.startActivity(isLive ? i.putExtra(LiveActivity.NUMBER, number) : i);
            // Home, pressed in the same moment, opens after it and hides it for good. Then once more, the same window,
            // unless something newer was asked meanwhile.
            if (isLive) main.postDelayed(() -> {
                TouchService now = TouchService.get();
                if (LiveActivity.came >= number || questions != number || now == null) return;
                Log.i(TAG, "opens " + title + " again");
                now.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP));
            }, 1200);
            return;
        }
        PendingIntent p = PendingIntent.getActivity(this, title.hashCode(), i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, ALERTS)
                .setSmallIcon(R.drawable.ic_link)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(p)
                .setAutoCancel(true)
                .build();
        getSystemService(NotificationManager.class).notify(title.hashCode(), n);
    }

    static List<String> list(String... s) {
        return new ArrayList<>(Arrays.asList(s));
    }
}
