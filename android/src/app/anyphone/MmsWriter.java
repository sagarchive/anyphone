// android/src/app/anyphone/MmsWriter.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Writes a picture message the way phone networks want it (OMA MMS Encapsulation 1.2, WAP-230):
 * numbers for well-known names, texts ending in a zero, and a small stage plan (SMIL) that puts the
 * text under the picture.
 */
final class MmsWriter {
    private static final int TYPE = 0x8C, TRANSACTION = 0x98, VERSION = 0x8D, FROM = 0x89, TO = 0x97, CONTENT = 0x84;
    private static final int SEND_REQUEST = 0x80, VERSION_1_2 = 0x92, INSERT_ADDRESS = 0x81;
    private static final int RELATED = 0xB3, START = 0x8A, KIND = 0x89, JPEG = 0x9E, TEXT = 0x83, CHARSET = 0x81, UTF8 = 0xEA, NAME = 0x85;
    private static final int LOCATION = 0x8E, ID = 0xC0, QUOTE = 0x22;

    private MmsWriter() {}

    static byte[] write(String transaction, List<String> to, String body, byte[] jpeg) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(jpeg.length + 1024);
        o.write(TYPE);
        o.write(SEND_REQUEST);
        o.write(TRANSACTION);
        text(o, transaction);
        o.write(VERSION);
        o.write(VERSION_1_2);
        o.write(FROM);
        o.write(1);
        o.write(INSERT_ADDRESS);
        for (String number : to) {
            o.write(TO);
            text(o, number.contains("@") ? number : number.replaceAll("[^0-9+*#]", "") + "/TYPE=PLMN");
        }
        ByteArrayOutputStream kind = new ByteArrayOutputStream();
        kind.write(RELATED);
        kind.write(START);
        text(kind, "<smil>");
        kind.write(KIND);
        text(kind, "application/smil");
        o.write(CONTENT);
        sized(o, kind.toByteArray());

        boolean words = !body.isEmpty();
        o.write(words ? 3 : 2);
        String plan = "<smil><head><layout><root-layout/><region id=\"Image\" top=\"0\" left=\"0\" height=\"80%\" width=\"100%\" fit=\"meet\"/>"
                + "<region id=\"Text\" top=\"80%\" left=\"0\" height=\"20%\" width=\"100%\" fit=\"scroll\"/></layout></head><body><par dur=\"5000ms\">"
                + "<img src=\"picture.jpg\" region=\"Image\"/>" + (words ? "<text src=\"text.txt\" region=\"Text\"/>" : "") + "</par></body></smil>";
        ByteArrayOutputStream smil = new ByteArrayOutputStream();
        text(smil, "application/smil");
        part(o, smil.toByteArray(), "smil", "smil.xml", plan.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream picture = new ByteArrayOutputStream(), inner = new ByteArrayOutputStream();
        inner.write(JPEG);
        inner.write(NAME);
        text(inner, "picture.jpg");
        sized(picture, inner.toByteArray());
        part(o, picture.toByteArray(), "picture", "picture.jpg", jpeg);
        if (words) {
            part(o, new byte[] {3, (byte) TEXT, (byte) CHARSET, (byte) UTF8}, "text", "text.txt", body.getBytes(StandardCharsets.UTF_8));
        }
        return o.toByteArray();
    }

    private static void part(ByteArrayOutputStream o, byte[] type, String id, String file, byte[] data) {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        head.write(type, 0, type.length);
        head.write(ID);
        head.write(QUOTE);
        text(head, "<" + id + ">");
        head.write(LOCATION);
        text(head, file);
        number(o, head.size());
        number(o, data.length);
        o.write(head.toByteArray(), 0, head.size());
        o.write(data, 0, data.length);
    }

    private static void text(ByteArrayOutputStream o, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        o.write(b, 0, b.length);
        o.write(0);
    }

    /** A value with its length in front: one byte up to 30, otherwise 31 and a number. */
    private static void sized(ByteArrayOutputStream o, byte[] value) {
        if (value.length > 30) o.write(31);
        if (value.length > 30) number(o, value.length);
        else o.write(value.length);
        o.write(value, 0, value.length);
    }

    /** Seven bits per byte, the largest first. */
    private static void number(ByteArrayOutputStream o, int n) {
        for (int shift = 28; shift > 0; shift -= 7) if (n >>> shift != 0) o.write(n >>> shift & 0x7F | 0x80);
        o.write(n & 0x7F);
    }
}
