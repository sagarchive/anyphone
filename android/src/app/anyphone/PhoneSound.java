// android/src/app/anyphone/PhoneSound.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.util.Log;
import java.lang.reflect.InvocationTargetException;

/**
 * What the phone plays, for a program started by Android's {@code shell} user. The phone itself stays
 * silent meanwhile, as if a cable were plugged in.
 *
 * <p>Read from AudioPolicyManager, AudioPolicy and AudioService of Android 11 to main.
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi"})
final class PhoneSound implements Mic.Source {
    private static final int MATCH_USAGE = 1, INSTEAD_OF_PLAYING = 2;
    private static final int[] USAGES = {AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN};

    private final Context context;
    /** An AudioPolicy, or null. */
    private Object policy;
    private boolean closed;

    PhoneSound(Context context) {
        this.context = context;
    }

    @Override public synchronized AudioRecord open() {
        release();
        if (closed) throw new IllegalStateException("closed");
        String tag = "fixedVolume";
        // Sound taken through a policy keeps its full level. Otherwise Android turns it down to the
        // volume last set, unless the tag is there and this output was used before.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                Object mix = mix();
                policy = register(mix);
                tag = "addr=" + mix.getClass().getMethod("getRegistration").invoke(mix);
            } catch (InvocationTargetException e) {
                Log.w(LinkService.TAG, "sound at the volume set", e.getCause());
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.w(LinkService.TAG, "sound at the volume set", e);
            }
        }
        AudioRecord.Builder r = new AudioRecord.Builder()
                .setAudioFormat(format(AudioFormat.CHANNEL_IN_STEREO)).setBufferSizeInBytes(48000 * 4 / 10);
        try {
            AudioAttributes.Builder a = new AudioAttributes.Builder();
            AudioAttributes.Builder.class.getMethod("setInternalCapturePreset", int.class).invoke(a, MediaRecorder.AudioSource.REMOTE_SUBMIX);
            AudioAttributes.Builder.class.getMethod("addTag", String.class).invoke(a, tag);
            AudioRecord.Builder.class.getMethod("setAudioAttributes", AudioAttributes.class).invoke(r, a.build());
        } catch (ReflectiveOperationException e) {
            r.setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) r.setContext(context);
        return r.build();
    }

    private static AudioFormat format(int channels) {
        return new AudioFormat.Builder().setSampleRate(48000).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(channels).build();
    }

    private static Object mix() throws ReflectiveOperationException {
        Class<?> ruleMaker = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Object rule = ruleMaker.getConstructor().newInstance();
        for (int u : USAGES) {
            ruleMaker.getMethod("addRule", AudioAttributes.class, int.class)
                    .invoke(rule, new AudioAttributes.Builder().setUsage(u).build(), MATCH_USAGE);
        }
        Class<?> mixMaker = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Object mix = mixMaker.getConstructor(Class.forName("android.media.audiopolicy.AudioMixingRule"))
                .newInstance(ruleMaker.getMethod("build").invoke(rule));
        mixMaker.getMethod("setFormat", AudioFormat.class).invoke(mix, format(AudioFormat.CHANNEL_OUT_STEREO));
        mixMaker.getMethod("setRouteFlags", int.class).invoke(mix, INSTEAD_OF_PLAYING);
        return mixMaker.getMethod("build").invoke(mix);
    }

    private Object register(Object mix) throws ReflectiveOperationException {
        Class<?> maker = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
        Object p = maker.getConstructor(Context.class).newInstance(context);
        maker.getMethod("addMix", mix.getClass()).invoke(p, mix);
        Object made = maker.getMethod("build").invoke(p);
        Object answer = AudioManager.class.getMethod("registerAudioPolicy", made.getClass())
                .invoke(context.getSystemService(AudioManager.class), made);
        if (!answer.equals(0)) throw new ReflectiveOperationException("Android refused: " + answer);
        return made;
    }

    /** Apps that are still playing are told that their output is gone, so they pause. */
    synchronized void close() {
        closed = true;
        release();
    }

    private void release() {
        if (policy == null) return;
        try {
            AudioManager.class.getMethod("unregisterAudioPolicyAsync", policy.getClass())
                    .invoke(context.getSystemService(AudioManager.class), policy);
        } catch (ReflectiveOperationException e) {
            Log.w(LinkService.TAG, "sound", e);
        }
        policy = null;
    }
}
