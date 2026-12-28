// android/test/prop/src/app/prop/Stage.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.prop;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.util.Log;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A text field, a counter to see changes by, a message to reply to, and a player. Says what it notices. */
public final class Stage extends Activity {
    static final String TAG = "Prop";
    private MediaSession player;
    private AudioTrack tone;
    private int taps;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setFitsSystemWindows(true);
        EditText field = new EditText(this);
        field.setContentDescription("field");
        TextView count = new TextView(this);
        count.setTextSize(60);
        count.setText("tap 0");
        count.setOnTouchListener((v, e) -> {
            if (e.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                count.setText("tap " + ++taps);
                count.setBackgroundColor(taps % 2 == 0 ? 0xffffffff : 0xffffcc00);
                Log.i(TAG, "tap " + taps + " on display " + getDisplay().getDisplayId());
                int n = taps;
                count.getViewTreeObserver().registerFrameCommitCallback(() -> Log.i(TAG, "drawn " + n));
            }
            return true;
        });
        page.addView(count, new LinearLayout.LayoutParams(-1, 0, 1));
        page.addView(field, new LinearLayout.LayoutParams(-1, -2));
        field.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int c, int d) {}

            @Override public void onTextChanged(CharSequence s, int a, int c, int d) {}

            @Override public void afterTextChanged(android.text.Editable e) {
                Log.i(TAG, "text " + e);
            }
        });
        setContentView(page);
        field.requestFocus();
        onNewIntent(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (i.hasExtra("notify")) message();
        if (i.hasExtra("play")) play();
    }

    private void message() {
        NotificationManager m = getSystemService(NotificationManager.class);
        m.createNotificationChannel(new NotificationChannel("chat", "Chat", NotificationManager.IMPORTANCE_HIGH));
        PendingIntent reply = PendingIntent.getBroadcast(this, 1, new Intent(this, Cue.class).putExtra("what", "reply"), PendingIntent.FLAG_MUTABLE);
        PendingIntent read = PendingIntent.getBroadcast(this, 2, new Intent(this, Cue.class).putExtra("what", "read"), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(this, 3, new Intent(this, Stage.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE);
        m.notify(1, new Notification.Builder(this, "chat").setContentIntent(open).setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle("Asha").setContentText("Dinner at eight?")
                .addAction(new Notification.Action.Builder(null, "Reply", reply)
                        .addRemoteInput(new RemoteInput.Builder("answer").setLabel("Reply").build()).build())
                .addAction(new Notification.Action.Builder(null, "Mark as read", read).build())
                .addAction(new Notification.Action.Builder(null, "Open chat", open).build()).build());
    }

    private void play() {
        if (player == null) player = new MediaSession(this, "prop");
        player.setMetadata(new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, "Morning Raga")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Sitar Ensemble").putLong(MediaMetadata.METADATA_KEY_DURATION, 240_000).build());
        player.setCallback(new MediaSession.Callback() {
            @Override public void onPause() {
                state(PlaybackState.STATE_PAUSED);
            }

            @Override public void onPlay() {
                state(PlaybackState.STATE_PLAYING);
            }

            @Override public void onSkipToNext() {
                Log.i(TAG, "next");
            }
        });
        state(PlaybackState.STATE_PLAYING);
        player.setActive(true);
        if (tone == null) tone();
    }

    private void state(int s) {
        Log.i(TAG, "player " + (s == PlaybackState.STATE_PLAYING ? "plays" : "pauses"));
        player.setPlaybackState(new PlaybackState.Builder().setState(s, 60_000, s == PlaybackState.STATE_PLAYING ? 1 : 0)
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT).build());
    }

    /** 440 Hz without end, so that captured sound can be told from silence. */
    private void tone() {
        short[] wave = new short[48000];
        for (int i = 0; i < wave.length; i++) wave[i] = (short) (Math.sin(2 * Math.PI * 440 * i / 48000) * 12000);
        tone = new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(48000).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(wave.length * 2).build();
        tone.write(wave, 0, wave.length);
        tone.setLoopPoints(0, wave.length, -1);
        tone.play();
    }
}
