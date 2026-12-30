// android/src/app/anyphone/Calls.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.Manifest;
import android.app.Notification;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.telecom.TelecomManager;
import android.telephony.TelephonyManager;
import java.util.ArrayList;
import java.util.List;

/** Phone calls through Android's telephony; calls of other apps through their notifications. */
final class Calls extends BroadcastReceiver {
    private static final String PHONE = "phone";
    private static final String ANSWER = "android.answerIntent", DECLINE = "android.declineIntent",
            HANG_UP = "android.hangUpIntent";
    private final LinkService link;
    private final TelecomManager telecom;
    private final AudioManager audio;
    private Wire.Call phone;
    private Wire.Call other;

    Calls(LinkService link) {
        this.link = link;
        telecom = link.getSystemService(TelecomManager.class);
        audio = link.getSystemService(AudioManager.class);
        IntentFilter f = new IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED);
        link.registerReceiver(this, f, null, link.work, Context.RECEIVER_EXPORTED);
        // The broadcast that a call was answered came 2 s late on a Galaxy S24; the sound switches at
        // once, whichever SIM the call is on.
        if (Build.VERSION.SDK_INT >= 31) {
            audio.addOnModeChangedListener(link.work::post, mode -> {
                if (mode == AudioManager.MODE_IN_CALL && phone != null && phone.state == Wire.CallState.Ringing) answered();
            });
        }
    }

    /** Android sends this twice for each change, once without the number. */
    @Override public void onReceive(Context c, Intent i) {
        String state = i.getStringExtra(TelephonyManager.EXTRA_STATE);
        String number = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER);
        if (TelephonyManager.EXTRA_STATE_IDLE.equals(state)) {
            if (phone != null) {
                phone.state = phone.state == Wire.CallState.Ringing ? Wire.CallState.Missed : Wire.CallState.Ended;
                phone.can.clear();
                link.tell(phone);
                phone = null;
                audio.setMicrophoneMute(false);
                forMac = false;
                speakOn(Wire.CallAct.SpeakOnPhone);
            }
            return;
        }
        if (phone == null) {
            phone = new Wire.Call();
            phone.id = PHONE;
            phone.appName = "Phone";
        }
        if (number != null && !number.isEmpty()) {
            phone.number = number;
            phone.name = link.texts.nameOf(number);
        }
        if (!TelephonyManager.EXTRA_STATE_RINGING.equals(state)) {
            answered();
            return;
        }
        phone.state = Wire.CallState.Ringing;
        phone.can.clear();
        phone.can.add(Wire.CallAct.Answer);
        phone.can.add(Wire.CallAct.Decline);
        phone.can.add(Wire.CallAct.Silence);
        link.tell(phone);
    }

    /** For a Mac that has just connected. It may have slept while a call began or ended. */
    void send() {
        if (phone == null) over(PHONE);
        else link.tell(phone);
        if (other != null) link.tell(other);
    }

    private void over(String id) {
        Wire.Call c = new Wire.Call();
        c.id = id;
        c.state = Wire.CallState.Ended;
        link.tell(c);
    }

    private void answered() {
        if (phone.state != Wire.CallState.Active) phone.sinceMs = System.currentTimeMillis();
        phone.state = Wire.CallState.Active;
        phone.can.clear();
        phone.can.addAll(whileActive());
        link.tell(phone);
        if (forMac) speakOn(Wire.CallAct.SpeakOnMac);
        forMac = false;
    }

    private void speakOn(Wire.CallAct where) {
        Wire.CallCommand c = new Wire.CallCommand();
        c.act = where;
        link.extra.pass(c);
    }

    private boolean onMac;
    /** The Mac asked for the voices while it still rang. */
    private boolean forMac;

    private List<Wire.CallAct> whileActive() {
        List<Wire.CallAct> can = new ArrayList<>();
        can.add(Wire.CallAct.HangUp);
        // On the Mac, its own microphone is the one to mute, which the Mac does by itself.
        if (!onMac) can.add(audio.isMicrophoneMute() ? Wire.CallAct.Unmute : Wire.CallAct.Mute);
        if (link.extra.carriesCalls()) can.add(onMac ? Wire.CallAct.SpeakOnPhone : Wire.CallAct.SpeakOnMac);
        return can;
    }

    /** From the helper: the voices moved, or could not be moved. */
    void sound(Wire.CallSound s) {
        if (s.problem == null && s.onMac == onMac) return;
        onMac = s.onMac;
        link.tell(s);
        if (phone == null || phone.state != Wire.CallState.Active) return;
        phone.can.clear();
        phone.can.addAll(whileActive());
        link.tell(phone);
    }

    /**
     * Whether this app shows the phone's own calls. On Samsung phones that is not the dialer but a
     * second app, whose notification offers only to hang up while it still rings.
     */
    private boolean isPhones(String app) {
        if (link.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) != android.content.pm.PackageManager.PERMISSION_GRANTED) return false;
        return app.equals(telecom.getDefaultDialerPackage())
                || link.getPackageManager().checkPermission("android.permission.CONTROL_INCALL_EXPERIENCE", app) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /** True if the notification is a call and has been taken care of. */
    boolean fromNotification(StatusBarNotification s) {
        Bundle x = s.getNotification().extras;
        boolean ringing = x.get(ANSWER) != null, active = x.get(HANG_UP) != null;
        if (!ringing && !active) return false;
        // The phone's own calls arrive with better detail through onReceive, perhaps a moment later.
        if (isPhones(s.getPackageName())) return true;
        Wire.Call c = new Wire.Call();
        c.id = s.getKey();
        c.appName = NotifyService.appName(link, s.getPackageName());
        CharSequence title = x.getCharSequence(Notification.EXTRA_TITLE);
        c.name = title == null ? c.appName : title.toString();
        // Zero means that the app did not say.
        long when = s.getNotification().when;
        c.sinceMs = when > 0 ? when : s.getPostTime();
        c.state = ringing ? Wire.CallState.Ringing : Wire.CallState.Active;
        if (ringing) {
            c.can.add(Wire.CallAct.Answer);
            c.can.add(Wire.CallAct.Decline);
        } else {
            c.can.add(Wire.CallAct.HangUp);
        }
        if (other == null || !other.id.equals(c.id) || other.state != c.state) link.tell(c);
        other = c;
        return true;
    }

    void notificationGone(String key) {
        if (other == null || !other.id.equals(key)) return;
        other.state = Wire.CallState.Ended;
        other.can.clear();
        link.tell(other);
        other = null;
    }

    void act(Wire.CallCommand c) {
        if (!PHONE.equals(c.id)) {
            // Other apps keep their sound to themselves.
            if (c.act == Wire.CallAct.SpeakOnMac || c.act == Wire.CallAct.SpeakOnPhone) return;
            if (!NotifyService.press(c.id, c.act == Wire.CallAct.Answer ? ANSWER
                    : c.act == Wire.CallAct.Decline ? DECLINE : HANG_UP)) over(c.id);
            return;
        }
        // Whatever button it was: the Mac shows a call that is over.
        if (phone == null) over(PHONE);
        switch (c.act) {
            case Answer:
                telecom.acceptRingingCall();
                break;
            case Decline:
                String number = phone == null ? "" : phone.number;
                telecom.endCall();
                if (c.declineText != null && !number.isEmpty()) {
                    Wire.SmsSend s = new Wire.SmsSend();
                    s.to.add(number);
                    s.body = c.declineText;
                    // The network takes no text while it is still ending the call.
                    link.work.postDelayed(() -> link.texts.send(s), 2000);
                }
                break;
            case HangUp:
                telecom.endCall();
                break;
            case Silence:
                audio.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_MUTE, 0);
                break;
            case Mute:
            case Unmute:
                audio.setMicrophoneMute(c.act == Wire.CallAct.Mute);
                if (phone != null) {
                    phone.can.clear();
                    phone.can.addAll(whileActive());
                    link.tell(phone);
                }
                break;
            case SpeakOnMac:
            case SpeakOnPhone:
                forMac = c.act == Wire.CallAct.SpeakOnMac && phone != null && phone.state == Wire.CallState.Ringing;
                if (!forMac) speakOn(c.act);
                break;
            default:
        }
    }

    void dial(Wire.Dial d) {
        Uri to = Uri.fromParts("tel", d.number, null);
        if (link.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) {
            telecom.placeCall(to, new Bundle());
        } else {
            link.ask(new Intent(Intent.ACTION_DIAL, to), "Call from your Mac", d.number);
        }
    }
}
