// android/src/app/anyphone/Media.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.graphics.Bitmap;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import java.io.ByteArrayOutputStream;
import java.util.List;

/** What is playing on the phone, and remote control for it. */
final class Media extends MediaController.Callback implements MediaSessionManager.OnActiveSessionsChangedListener {
    private final LinkService link;
    private final AudioManager audio;
    private final Runnable send = this::send;
    private MediaController player;
    private boolean watching;
    private String artOf = "";

    Media(LinkService link) {
        this.link = link;
        audio = link.getSystemService(AudioManager.class);
        watch();
    }

    /** Reading other apps' players needs notification access; called again once that is given. */
    void watch() {
        if (watching) return;
        MediaSessionManager m = link.getSystemService(MediaSessionManager.class);
        try {
            m.addOnActiveSessionsChangedListener(this, NotifyService.name(link), link.main);
            watching = true;
            onActiveSessionsChanged(m.getActiveSessions(NotifyService.name(link)));
        } catch (SecurityException notYet) {
            // Tried again when notification access is given.
        }
    }

    @Override public void onActiveSessionsChanged(List<MediaController> all) {
        if (player != null) player.unregisterCallback(this);
        player = null;
        for (MediaController c : all) {
            if (player == null || (playing(c) && !playing(player))) player = c;
        }
        if (player != null) player.registerCallback(this, link.main);
        later();
    }

    private static boolean playing(MediaController c) {
        PlaybackState s = c.getPlaybackState();
        return s != null && s.getState() == PlaybackState.STATE_PLAYING;
    }

    @Override public void onPlaybackStateChanged(PlaybackState s) {
        later();
    }

    @Override public void onMetadataChanged(MediaMetadata m) {
        later();
    }

    private void later() {
        link.work.removeCallbacks(send);
        link.work.postDelayed(send, 150);
    }

    void send() {
        MediaController c = player;
        Wire.NowPlaying n = new Wire.NowPlaying();
        MediaMetadata m = c == null ? null : c.getMetadata();
        PlaybackState s = c == null ? null : c.getPlaybackState();
        if (m != null) {
            n.appName = NotifyService.appName(link, c.getPackageName());
            n.title = text(m, MediaMetadata.METADATA_KEY_TITLE);
            n.artist = text(m, MediaMetadata.METADATA_KEY_ARTIST);
            n.lengthMs = Math.max(0, m.getLong(MediaMetadata.METADATA_KEY_DURATION));
            Bitmap art = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (art == null) art = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
            // The picture is large; send it once per track. Players often add it a moment later.
            String track = n.title + n.artist + (art != null);
            if (art != null && !track.equals(artOf)) n.art = jpeg(art, 300);
            artOf = track;
        }
        n.playing = c != null && playing(c);
        n.positionMs = s == null ? 0 : Math.max(0, s.getPosition());
        n.volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100
                / Math.max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        link.tell(n);
    }

    private static String text(MediaMetadata m, String key) {
        CharSequence c = m.getText(key);
        return c == null ? "" : c.toString();
    }

    static byte[] jpeg(Bitmap b, int size) {
        float f = Math.min(1f, size / (float) Math.max(b.getWidth(), b.getHeight()));
        Bitmap small = Bitmap.createScaledBitmap(b, Math.max(1, (int) (b.getWidth() * f)), Math.max(1, (int) (b.getHeight() * f)), true);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        small.compress(Bitmap.CompressFormat.JPEG, 85, out);
        return out.toByteArray();
    }

    void act(Wire.MediaCommand c) {
        if (c.act == Wire.MediaAct.Volume) {
            int most = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, (int) (most * Math.min(100, c.value) / 100), 0);
            later();
            return;
        }
        if (player == null) return;
        MediaController.TransportControls t = player.getTransportControls();
        switch (c.act) {
            case Toggle:
                if (playing(player)) t.pause(); else t.play();
                break;
            case Next: t.skipToNext(); break;
            case Previous: t.skipToPrevious(); break;
            case Seek: t.seekTo(c.value); break;
            default:
        }
    }
}
