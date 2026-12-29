// android/src/app/anyphone/CallSound.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRouting;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

/**
 * Moves the two voices of a mobile call to the Mac. Android 13 added this for call screening: while
 * the call is "redirected", the phone's own microphone and earpiece are out of it, and what the
 * other person says and hears passes through here. Whether a phone's hardware takes part is up to
 * its maker.
 */
@SuppressLint({"SoonBlockedPrivateApi", "MissingPermission", "BlockedPrivateApi"})
final class CallSound {
    static final int FROM_CALL = 5, TO_CALL = 6;
    static final int RATE = 16000;
    /** 20 ms, the size mobile networks use themselves. */
    private static final int PIECE = RATE / 50 * 2;
    /** The Mac's voice comes with the rate of the phone's sound chip, so nobody has to convert it. */
    private static final int SAID_RATE = 48000, SAID = SAID_RATE / 100 * 2;
    /** AudioManager.CALL_REDIRECT_PSTN, AudioAttributes.USAGE_CALL_ASSISTANT: not in the public SDK. */
    private static final int PHONE_CALL = 1, CALL_ASSISTANT = 17;
    private final Context context;
    private final AudioManager audio;
    private final Helper out;
    /** What the Mac's microphone heard. */
    private final Slack voice = new Slack();
    /** What Android plays from, in frames: two turns of its mixer. More is only delay. */
    private static final int AHEAD = SAID_RATE / 25;
    /** The earpiece's volume before it was turned down, or -1. */
    private int loud = -1;
    private volatile boolean wanted;
    private volatile AudioRecord from;
    private volatile AudioTrack to;
    private Thread listening, speaking;

    CallSound(Context context, Helper out) {
        this.context = context;
        this.out = out;
        audio = context.getSystemService(AudioManager.class);
    }

    boolean isPossible() {
        if (Build.VERSION.SDK_INT < 33) return false;
        try {
            return (boolean) AudioManager.class.getMethod("isPstnCallAudioInterceptable").invoke(audio);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(LinkService.TAG, "call sound", e);
            return false;
        }
    }

    void act(Wire.CallAct act) {
        wanted = act == Wire.CallAct.SpeakOnMac;
        if (wanted) start(2);
        if (act == Wire.CallAct.SpeakOnPhone) stop();
    }

    /** Right after a call is answered its devices may not be there yet, hence more than one try. */
    private void start(int more) {
        if (!wanted || from != null || !isPossible()) return;
        long began = SystemClock.uptimeMillis();
        try {
            // Takes the phone's microphone and earpiece out. Withdrawn by Android should we ever crash.
            audio.setMode(AudioManager.MODE_CALL_REDIRECT);
            from = hearing();
            to = speaking();
            if (from.getState() != AudioRecord.STATE_INITIALIZED || to.getState() != AudioTrack.STATE_INITIALIZED) {
                throw new IllegalStateException("no call device");
            }
            // Android may quietly fall back to the ordinary microphone or speaker, which would be
            // worse than failing: the other person would hear nothing.
            from.startRecording();
            Log.i(LinkService.TAG, "call sound: " + to.setBufferSizeInFrames(AHEAD) + " frames ahead");
            to.play();
            if (!isCall(from) || !isCall(to)) throw new IllegalStateException("not connected to the call");
            quieten(true);
            AudioRecord r = from;
            AudioTrack t = to;
            listening = run("call-from", () -> listen(r), r::release);
            speaking = run("call-to", () -> speak(t), t::release);
            tell(true, null);
            Log.i(LinkService.TAG, "call sound: here after " + (SystemClock.uptimeMillis() - began) + " ms");
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(LinkService.TAG, "call sound", e);
            stop();
            if (more > 0) {
                new Handler(Looper.getMainLooper()).postDelayed(() -> start(more - 1), 200);
                return;
            }
            tell(false, "This phone did not hand over the call's sound. Keep talking on the phone.");
        }
    }

    /**
     * The phone lies next to the Mac, and on some hardware its microphone stays in the call next to
     * the Mac's: the other person then hears everything twice. Android's own mute reaches the modem
     * and silences the Mac as well. Qualcomm's driver can mute the microphone by itself; others do
     * not know the words and do nothing.
     */
    private void quieten(boolean yes) {
        try {
            audio.setParameters("device_mute=" + yes + ";direction=tx");
            if (yes && loud < 0) {
                loud = audio.getStreamVolume(AudioManager.STREAM_VOICE_CALL);
                audio.setStreamVolume(AudioManager.STREAM_VOICE_CALL, audio.getStreamMinVolume(AudioManager.STREAM_VOICE_CALL), 0);
            } else if (!yes && loud >= 0) {
                audio.setStreamVolume(AudioManager.STREAM_VOICE_CALL, loud, 0);
                loud = -1;
            }
        } catch (RuntimeException e) {
            Log.w(LinkService.TAG, "call sound, quieten", e);
        }
    }

    private static boolean isCall(AudioRouting r) {
        for (int i = 0; i < 25; i++) {
            AudioDeviceInfo d = r.getRoutedDevice();
            if (d != null) return d.getType() == AudioDeviceInfo.TYPE_TELEPHONY;
            SystemClock.sleep(20);
        }
        // Some phones do not say.
        return true;
    }

    private static AudioFormat format(int rate, int channels) {
        return new AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(channels).build();
    }

    private AudioRecord hearing() throws ReflectiveOperationException {
        AudioAttributes.Builder a = new AudioAttributes.Builder();
        AudioAttributes.Builder.class.getMethod("setInternalCapturePreset", int.class)
                .invoke(a, MediaRecorder.AudioSource.VOICE_DOWNLINK);
        AudioRecord.Builder b = new AudioRecord.Builder().setContext(context)
                .setAudioFormat(format(RATE, AudioFormat.CHANNEL_IN_MONO)).setBufferSizeInBytes(PIECE * 8);
        AudioRecord.Builder.class.getMethod("setAudioAttributes", AudioAttributes.class).invoke(b, a.build());
        AudioRecord.Builder.class.getMethod("setCallRedirectionMode", int.class).invoke(b, PHONE_CALL);
        return b.build();
    }

    /**
     * Snapdragon phones have two ways into a call, and only the one meant for "in-call music" is mixed
     * into what the other person hears. Android's AudioPolicyManager takes it for voice that asks for
     * the telephony device by name, and the driver offers it in stereo only. Null on other phones.
     */
    private AudioTrack speakingOnSnapdragon() {
        if (Build.VERSION.SDK_INT < 31 || !"QTI".equals(Build.SOC_MANUFACTURER)) return null;
        for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (d.getType() != AudioDeviceInfo.TYPE_TELEPHONY) continue;
            AudioTrack.Builder b = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(format(SAID_RATE, AudioFormat.CHANNEL_OUT_STEREO)).setBufferSizeInBytes(Math.max(SAID * 2 * 2,
                            AudioTrack.getMinBufferSize(SAID_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)))
                    .setTransferMode(AudioTrack.MODE_STREAM);
            if (Build.VERSION.SDK_INT >= 34) b.setContext(context);
            AudioTrack t = b.build();
            if (t.getState() == AudioTrack.STATE_INITIALIZED && t.setPreferredDevice(d)) return t;
            t.release();
        }
        Log.w(LinkService.TAG, "call sound: no telephony device to speak into");
        return null;
    }

    private AudioTrack speaking() throws ReflectiveOperationException {
        AudioTrack direct = speakingOnSnapdragon();
        if (direct != null) return direct;
        AudioAttributes.Builder a = new AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH);
        AudioAttributes.Builder.class.getMethod("setSystemUsage", int.class).invoke(a, CALL_ASSISTANT);
        AudioTrack.Builder b = new AudioTrack.Builder().setAudioAttributes(a.build())
                .setAudioFormat(format(SAID_RATE, AudioFormat.CHANNEL_OUT_MONO)).setBufferSizeInBytes(SAID * 4)
                .setTransferMode(AudioTrack.MODE_STREAM);
        if (Build.VERSION.SDK_INT >= 34) b.setContext(context);
        AudioTrack.Builder.class.getMethod("setCallRedirectionMode", int.class).invoke(b, PHONE_CALL);
        return b.build();
    }

    /** Whoever uses a sound device also releases it. Released by another thread in the middle of a write, it crashes. */
    static Thread run(String name, Runnable r, Runnable release) {
        Thread t = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            try {
                r.run();
            } finally {
                release.run();
            }
        }, name);
        t.start();
        return t;
    }

    /** `halt` wakes the thread; it then releases its device. Without a thread nobody else would. */
    static void end(Thread user, Runnable halt, Runnable release) {
        try {
            halt.run();
        } catch (IllegalStateException e) {
            // It has ended by itself.
        }
        if (user == null) {
            release.run();
            return;
        }
        try {
            user.join(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void listen(AudioRecord r) {
        byte[] b = new byte[PIECE];
        while (from == r) {
            int n = r.read(b, 0, b.length);
            if (n < 0) {
                Log.w(LinkService.TAG, "call sound ended: " + n);
                new Handler(Looper.getMainLooper()).postDelayed(() -> lost(r), 1000);
                return;
            }
            if (n > 0) out.live(FROM_CALL, Pipe.SOUND, b, 0, n);
        }
    }

    private void speak(AudioTrack t) {
        byte[] silence = new byte[SAID];
        int pieces = 0, holes = 0;
        while (to == t) {
            // Android still has some to play, so a late piece may take a moment before it is a hole.
            byte[] b = voice.next(10);
            if (b == null) holes++;
            if (++pieces % 500 == 0) {
                Log.i(LinkService.TAG, "call sound: " + voice.size() * 10 + " ms wait, " + holes + " holes, "
                        + t.getUnderrunCount() + " underruns");
            }
            // Writing waits until there is room, which keeps the pace.
            byte[] now = b == null ? silence : b;
            if (t.getChannelCount() == 2) now = both(now);
            if (t.write(now, 0, now.length) < 0) break;
        }
    }

    /** One channel to two, 16 bits each. */
    private static byte[] both(byte[] one) {
        byte[] two = new byte[one.length * 2];
        for (int i = 0; i + 1 < one.length; i += 2) {
            two[2 * i] = two[2 * i + 2] = one[i];
            two[2 * i + 1] = two[2 * i + 3] = one[i + 1];
        }
        return two;
    }

    /** A call that is over ends this too, but is noticed elsewhere within the second. */
    private void lost(AudioRecord r) {
        if (from != r) return;
        stop();
        tell(false, "The phone took the call's sound back. Keep talking on the phone.");
    }

    /** From the Mac's microphone. */
    void say(byte[] piece) {
        if (to == null) return;
        voice.add(piece);
    }

    void stop() {
        AudioRecord r = from;
        AudioTrack t = to;
        from = null;
        to = null;
        voice.clear();
        // Also when nothing was on: the driver must never keep a microphone muted.
        quieten(false);
        if (r != null) end(listening, r::stop, r::release);
        if (t != null) end(speaking, t::pause, t::release);
        listening = speaking = null;
        if (Build.VERSION.SDK_INT >= 33 && audio.getMode() == AudioManager.MODE_CALL_REDIRECT) {
            audio.setMode(AudioManager.MODE_NORMAL);
        }
        if (r != null) tell(false, null);
    }

    private void tell(boolean on, String problem) {
        Wire.CallSound s = new Wire.CallSound();
        s.onMac = on;
        s.problem = problem;
        out.tell(s);
    }
}
