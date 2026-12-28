// android/src/app/anyphone/Status.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.telephony.SignalStrength;
import android.telephony.TelephonyManager;
import android.util.Log;
import java.io.IOException;

/** Battery, signal, ringer and the settings a Mac may change. */
final class Status extends BroadcastReceiver {
    static final String STOP_RINGING = "app.anyphone.STOP_RINGING";
    private static final int RING_ID = 2;
    private final LinkService link;
    private final AudioManager audio;
    private final NotificationManager notes;
    private final TelephonyManager phone;
    private final Runnable send = this::send;
    private Intent battery;
    private MediaPlayer ringing;
    private int volumeBefore;

    Status(LinkService link) {
        this.link = link;
        audio = link.getSystemService(AudioManager.class);
        notes = link.getSystemService(NotificationManager.class);
        phone = link.getSystemService(TelephonyManager.class);
        IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        f.addAction(AudioManager.RINGER_MODE_CHANGED_ACTION);
        f.addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED);
        f.addAction(Intent.ACTION_USER_PRESENT);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(STOP_RINGING);
        link.registerReceiver(this, f, null, link.work, Context.RECEIVER_NOT_EXPORTED);
    }

    @Override public void onReceive(Context c, Intent i) {
        if (STOP_RINGING.equals(i.getAction())) {
            ring(false);
            return;
        }
        if (Intent.ACTION_BATTERY_CHANGED.equals(i.getAction())) {
            boolean same = battery != null && level(battery) == level(i) && charging(battery) == charging(i);
            battery = i;
            // Voltage and temperature change every few seconds and interest nobody.
            if (same) return;
        }
        link.work.removeCallbacks(send);
        link.work.postDelayed(send, 200);
    }

    private static int level(Intent b) {
        return b.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100
                / Math.max(1, b.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
    }

    private static boolean charging(Intent b) {
        return b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
    }

    void send() {
        Wire.Status s = new Wire.Status();
        if (battery != null) {
            s.battery = level(battery);
            s.charging = charging(battery);
        }
        SignalStrength strength = phone.getSignalStrength();
        s.signal = strength == null ? 0 : strength.getLevel();
        s.network = network();
        int mode = audio.getRingerMode();
        s.ringer = mode == AudioManager.RINGER_MODE_SILENT ? Wire.Ringer.Silent
                : mode == AudioManager.RINGER_MODE_VIBRATE ? Wire.Ringer.Vibrate : Wire.Ringer.Normal;
        s.doNotDisturb = notes.getCurrentInterruptionFilter() > NotificationManager.INTERRUPTION_FILTER_ALL;
        s.locked = link.getSystemService(KeyguardManager.class).isKeyguardLocked();
        link.tell(s);
    }

    private Wire.Network network() {
        ConnectivityManager c = link.getSystemService(ConnectivityManager.class);
        NetworkCapabilities n = c.getNetworkCapabilities(c.getActiveNetwork());
        if (n == null) return Wire.Network.None;
        if (n.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return Wire.Network.Wifi;
        try {
            switch (phone.getDataNetworkType()) {
                case TelephonyManager.NETWORK_TYPE_NR: return Wire.Network.Mobile5g;
                case TelephonyManager.NETWORK_TYPE_LTE: return Wire.Network.Mobile4g;
                case TelephonyManager.NETWORK_TYPE_GPRS:
                case TelephonyManager.NETWORK_TYPE_EDGE: return Wire.Network.Mobile2g;
                default: return Wire.Network.Mobile3g;
            }
        } catch (SecurityException noPhonePermission) {
            return Wire.Network.Mobile4g;
        }
    }

    void apply(Wire.Settings s) {
        if (s.ringer != null) {
            audio.setRingerMode(s.ringer == Wire.Ringer.Silent ? AudioManager.RINGER_MODE_SILENT
                    : s.ringer == Wire.Ringer.Vibrate ? AudioManager.RINGER_MODE_VIBRATE
                    : AudioManager.RINGER_MODE_NORMAL);
        }
        if (s.doNotDisturb != null) {
            notes.setInterruptionFilter(s.doNotDisturb ? NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    : NotificationManager.INTERRUPTION_FILTER_ALL);
        }
        if (s.torch != null) torch(s.torch);
        if (Boolean.TRUE.equals(s.lock)) {
            link.main.post(() -> {
                TouchService t = TouchService.get();
                if (t != null) t.performGlobalAction(TouchService.GLOBAL_ACTION_LOCK_SCREEN);
            });
        }
        send();
    }

    private void torch(boolean on) {
        CameraManager cameras = link.getSystemService(CameraManager.class);
        try {
            for (String id : cameras.getCameraIdList()) {
                if (Boolean.TRUE.equals(cameras.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) {
                    cameras.setTorchMode(id, on);
                    return;
                }
            }
        } catch (CameraAccessException e) {
            Log.w(LinkService.TAG, "torch", e);
        }
    }

    /** Uses the alarm channel, which sounds even when the phone is silent. */
    void ring(boolean on) {
        if (ringing != null) {
            ringing.release();
            ringing = null;
            audio.setStreamVolume(AudioManager.STREAM_ALARM, volumeBefore, 0);
            notes.cancel(RING_ID);
        }
        if (!on) return;
        volumeBefore = audio.getStreamVolume(AudioManager.STREAM_ALARM);
        audio.setStreamVolume(AudioManager.STREAM_ALARM,
                audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
        MediaPlayer p = new MediaPlayer();
        ringing = p;
        try {
            p.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build());
            p.setDataSource(link, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE));
            p.setLooping(true);
            p.prepare();
            p.start();
        } catch (IOException e) {
            Log.w(LinkService.TAG, "ring", e);
        }
        PendingIntent stop = PendingIntent.getBroadcast(link, 0,
                new Intent(STOP_RINGING).setPackage(link.getPackageName()), PendingIntent.FLAG_IMMUTABLE);
        notes.notify(RING_ID, new Notification.Builder(link, LinkService.ALERTS)
                .setSmallIcon(R.drawable.ic_link)
                .setContentTitle("Your Mac is looking for this phone")
                .setContentText("Tap to stop the sound")
                .setContentIntent(stop)
                .setDeleteIntent(stop)
                .build());
        link.work.postDelayed(() -> { if (ringing == p) ring(false); }, 60_000);
    }
}
