// android/test/prop/src/app/prop/Pdu.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.prop;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * Takes a picture message apart with Android's own parser and says what is in it. Runs as shell:
 * CLASSPATH=prop.apk app_process / app.prop.Pdu FILE
 */
public final class Pdu {
    private static Object call(Object o, String name, Object... a) throws Exception {
        for (Method m : o.getClass().getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == a.length) return m.invoke(o, a);
        }
        throw new NoSuchMethodException(name);
    }

    private static String text(Object bytes) {
        return bytes == null ? "" : new String((byte[]) bytes, StandardCharsets.UTF_8);
    }

    public static void main(String[] a) throws Exception {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(a[0])) {
            byte[] b = new byte[65536];
            for (int n; (n = in.read(b)) > 0; ) all.write(b, 0, n);
        }
        Object parser = Class.forName("com.google.android.mms.pdu.PduParser").getConstructor(byte[].class, boolean.class).newInstance(all.toByteArray(), true);
        Object message = call(parser, "parse");
        if (message == null) {
            System.out.println("unreadable, " + all.size() + " bytes");
            return;
        }
        StringBuilder s = new StringBuilder(message.getClass().getSimpleName());
        for (Object to : (Object[]) call(message, "getTo")) s.append(" to ").append(call(to, "getString"));
        Object body = call(message, "getBody");
        for (int i = 0; i < (int) call(body, "getPartsNum"); i++) {
            Object part = call(body, "getPart", i);
            String type = text(call(part, "getContentType"));
            byte[] data = (byte[]) call(part, "getData");
            s.append(" | ").append(type).append(' ').append(data.length);
            if (type.equals("text/plain")) s.append(" [").append(text(data)).append("] charset ").append(call(part, "getCharset"));
        }
        System.out.println(s);
    }
}
