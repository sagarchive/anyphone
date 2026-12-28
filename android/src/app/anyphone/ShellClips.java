// android/src/app/anyphone/ShellClips.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.util.Log;
import android.view.KeyEvent;
import java.nio.charset.StandardCharsets;

/** The clipboard, told by Android the moment it changes, without taking the focus from anything. */
final class ShellClips implements ClipboardManager.OnPrimaryClipChangedListener {
    private final ClipboardManager board;
    private final Handler main;
    private final Helper out;
    private static final String TYPED = "typed with AnyPhone";
    private static final long PUT_BACK = 1500;
    private final Runnable restore = this::restore, listen = () -> quiet = false;
    private ClipData saved;
    private boolean watching, quiet;

    ShellClips(Context c, Handler main, Helper out) {
        board = c.getSystemService(ClipboardManager.class);
        this.main = main;
        this.out = out;
    }

    void start() {
        if (watching) return;
        watching = true;
        board.addPrimaryClipChangedListener(this);
    }

    @Override public void onPrimaryClipChanged() {
        if (quiet) {
            // Something else was copied meanwhile: that stays, and the Mac gets it.
            if (!main.hasCallbacks(restore) || isOurs()) return;
            main.removeCallbacks(restore);
            quiet = false;
        }
        try {
            ClipData d = board.getPrimaryClip();
            if (d == null || d.getItemCount() == 0) return;
            ClipDescription about = d.getDescription();
            Wire.ClipChanged c = new Wire.ClipChanged();
            c.concealed = Clips.isSecret(about);
            CharSequence text = d.getItemAt(0).getText();
            if (text != null) c.data = text.toString().getBytes(StandardCharsets.UTF_8);
            // Pictures belong to the app that copied them; ours has to fetch those itself.
            else c.format = Clips.PNG;
            out.tell(c);
        } catch (RuntimeException e) {
            Log.w(LinkService.TAG, "clipboard", e);
        }
    }

    /**
     * Puts text where the cursor is, and what was copied before back afterwards. An app that is busy
     * reads the clipboard only when it gets to it, and Android does not say when that was.
     */
    void paste(String text, int display, Input input) {
        // While one piece follows the other, what to put back is what was there before the first.
        if (!quiet) saved = board.getPrimaryClip();
        quiet = true;
        main.removeCallbacks(restore);
        main.removeCallbacks(listen);
        board.setPrimaryClip(ClipData.newPlainText(TYPED, text));
        input.press(KeyEvent.KEYCODE_PASTE, 0, display);
        main.postDelayed(restore, PUT_BACK);
    }

    private void restore() {
        if (saved != null) board.setPrimaryClip(saved);
        else if (Build.VERSION.SDK_INT >= 28) board.clearPrimaryClip();
        saved = null;
        main.postDelayed(listen, 100);
    }

    private boolean isOurs() {
        ClipDescription d = board.getPrimaryClipDescription();
        return d == null || TYPED.contentEquals(d.getLabel() == null ? "" : d.getLabel());
    }
}
