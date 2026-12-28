// android/src/app/anyphone/Setup.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * The one-time setup, run by the Mac over a cable as Android's {@code shell} user:
 * {@code CLASSPATH=<apk> app_process / app.anyphone.Setup all}. Turns on what the user could turn on
 * by hand, plus the two things Android offers only here, and starts the {@link Helper}. With
 * {@code start}, only the last part. Prints a line for whatever did not work.
 */
public final class Setup {
    private static final String APP = "app.anyphone", TOUCH = APP + "/" + APP + ".TouchService";
    private static final String[] PERMISSIONS = {"WRITE_SECURE_SETTINGS", "POST_NOTIFICATIONS", "READ_SMS", "SEND_SMS",
            "READ_CONTACTS", "READ_PHONE_STATE", "READ_CALL_LOG", "ANSWER_PHONE_CALLS", "CALL_PHONE", "CAMERA", "RECORD_AUDIO"};

    private Setup() {}

    public static void main(String[] a) throws IOException, InterruptedException {
        if (a.length > 0 && a[0].equals("all")) {
            for (String p : PERMISSIONS) run("pm grant " + APP + " android.permission." + p);
            // No question before the screen is shown, and no stop when the phone is locked.
            run("appops set " + APP + " PROJECT_MEDIA allow");
            run("appops set " + APP + " MANAGE_EXTERNAL_STORAGE allow");
            run("appops set " + APP + " ACCESS_RESTRICTED_SETTINGS allow");
            run("cmd notification allow_listener " + APP + "/" + APP + ".NotifyService");
            run("cmd notification allow_dnd " + APP);
            run("cmd deviceidle whitelist +" + APP);
            run("appwidget grantbind --package " + APP + " --user 0");
            String on = run("settings get secure enabled_accessibility_services").trim();
            if (!on.contains(TOUCH)) {
                run("settings put secure enabled_accessibility_services '" + (on.isEmpty() || on.equals("null") ? TOUCH : on + ":" + TOUCH) + "'");
            }
            run("settings put secure accessibility_enabled 1");
        }
        run("pkill -f '^anyphone-helper'");
        // Its own session, or it would end together with this connection.
        new ProcessBuilder("sh", "-c", "CLASSPATH='" + System.getenv("CLASSPATH")
                + "' setsid app_process / --nice-name=anyphone-helper app.anyphone.Helper " + (a.length > 0 ? a[0] : "")
                + " </dev/null >/dev/null 2>&1 &").start().waitFor();
        System.out.println("started");
        System.exit(0);
    }

    private static String run(String command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        InputStream in = p.getInputStream();
        byte[] b = new byte[4096];
        for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
        String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
        // Older Android versions do not know every one of these; the rest still counts.
        if (p.waitFor() != 0 && !command.startsWith("pkill")) System.out.println(command + ": " + text.trim());
        return text;
    }
}
