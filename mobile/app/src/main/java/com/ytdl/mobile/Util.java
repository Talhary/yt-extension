package com.ytdl.mobile;

import java.net.URL;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Small pure-Java helpers (no Android classes, so they can be tested on a PC). */
final class Util {
    private Util() {}

    /** Resolves a possibly relative link against its base. */
    static String abs(String base, String rel) {
        try { return new URL(new URL(base), rel.trim()).toString(); } catch (Exception e) { return rel; }
    }

    /** HLS attribute list: KEY=value,KEY2="quoted, value". */
    static Map<String, String> attrs(String s) {
        Map<String, String> out = new HashMap<>();
        Matcher m = Pattern.compile("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)").matcher(s);
        while (m.find()) out.put(m.group(1), m.group(2).replaceAll("^\"|\"$", ""));
        return out;
    }

    private static boolean box(byte[] d, int i) {
        String t = new String(d, i, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
        switch (t) {
            case "ftyp": case "styp": case "moof": case "moov": case "sidx": case "emsg":
            case "mdat": case "free": case "skip": case "wide": case "prft": return true;
            default: return false;
        }
    }

    /**
     * Some sites put junk (an image header, padding) in front of each segment so it passes as a picture.
     * Cuts to where the real media starts: an MP4 box, a WebM header, or MPEG-TS sync bytes.
     */
    static byte[] trimToMedia(byte[] d) {
        if (d.length < 16) return d;
        if (box(d, 4)) return d;
        if ((d[0] & 0xff) == 0x1a && (d[1] & 0xff) == 0x45 && (d[2] & 0xff) == 0xdf && (d[3] & 0xff) == 0xa3) return d;
        if (d.length > 188 && d[0] == 0x47 && d[188] == 0x47) return d;
        int lim = Math.min(d.length - 16, 1 << 20);
        for (int i = 4; i < lim; i++) {
            int c = d[i] & 0xff;
            if ((c == 0x66 || c == 0x73 || c == 0x6d)) {
                String t = new String(d, i, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
                if (t.equals("ftyp") || t.equals("styp") || t.equals("moof")) return slice(d, i - 4);
            }
            if (c == 0x47 && i + 376 < d.length && d[i + 188] == 0x47 && d[i + 376] == 0x47) return slice(d, i);
        }
        return d;
    }

    static byte[] slice(byte[] d, int from) {
        byte[] o = new byte[d.length - from];
        System.arraycopy(d, from, o, 0, o.length);
        return o;
    }

    /** Is this reply a web page (block / error / login page) rather than media? */
    static boolean looksLikePage(String contentType, byte[] data) {
        String ct = contentType == null ? "" : contentType.toLowerCase();
        if (ct.contains("text/html") || ct.contains("json")) return true;
        return data.length < 4096 && data.length > 0 && data[0] == '<';
    }

    static String sanitize(String name) {
        String s = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}~]", "_").replaceAll("\\s+", " ").trim();
        if (s.length() > 120) s = s.substring(0, 120);
        s = s.replaceAll("[ .]+$", "");
        return s.isEmpty() ? "video" : s;
    }

    static String sizeText(long b) {
        if (b <= 0) return "";
        if (b >= 1_000_000_000L) return String.format(java.util.Locale.US, "%.1f GB", b / 1e9);
        return Math.max(1, Math.round(b / 1e6)) + " MB";
    }

    static String durText(double s) {
        if (s <= 0) return "";
        long t = Math.round(s);
        long h = t / 3600, m = (t % 3600) / 60, x = t % 60;
        return h > 0 ? h + "h " + m + "m" : m + "m " + x + "s";
    }
}
