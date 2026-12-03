package com.ytdl.mobile;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the web link in what another app hands over: shared text, a tapped web link, selected text, or one of this
 * app's own links (ytdl://open?url=https%3A%2F%2F..., ytdl://https://site/page). Only http(s) links come out, so a
 * crafted intent can't make the browser view open file:, javascript: or other schemes. Pure Java.
 */
final class Links {
    private Links() {}

    private static final Pattern URL = Pattern.compile("https?://[^\\s<>\"']+", Pattern.CASE_INSENSITIVE);
    private static final Pattern WEB = Pattern.compile("^https?://[^\\s/?#]+[^\\s]*$", Pattern.CASE_INSENSITIVE);

    /** First web link inside a piece of text (a shared message, selected text). */
    static String fromText(String text) {
        if (text == null) return null;
        Matcher m = URL.matcher(text);
        return m.find() ? trimEnd(m.group()) : null;
    }

    /** The link in an intent's data string, or null. */
    static String fromData(String data) {
        if (data == null) return null;
        String d = data.trim();
        String low = d.toLowerCase();
        if (low.startsWith("http://") || low.startsWith("https://")) return web(d);
        for (String scheme : new String[]{"ytdl:", "videodl:"}) {
            if (!low.startsWith(scheme)) continue;
            String rest = d.substring(scheme.length());
            while (rest.startsWith("/")) rest = rest.substring(1);
            String rl = rest.toLowerCase();
            if (rl.startsWith("http://") || rl.startsWith("https://")) return web(rest);        // ytdl://https://site/page
            // ytdl://open?url=https%3A%2F%2Fsite%2Fpage   or   ytdl://open/https%3A%2F%2Fsite%2Fpage
            int q = rest.indexOf("url=");
            if (q >= 0) {
                int end = rest.indexOf('&', q);
                return web(decode(rest.substring(q + 4, end < 0 ? rest.length() : end)));
            }
            int slash = rest.indexOf('/');
            if (slash >= 0) return web(decode(rest.substring(slash + 1)));
        }
        return null;
    }

    private static String web(String s) {
        if (s == null) return null;
        s = trimEnd(s.trim());
        return WEB.matcher(s).matches() ? s : null;
    }

    private static String decode(String s) {
        try { return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8"); } catch (UnsupportedEncodingException | IllegalArgumentException e) { return null; }
    }

    /** Sentence punctuation that came along when the link was copied from text. */
    private static String trimEnd(String s) {
        int e = s.length();
        while (e > 0 && ".,;:!?)]}".indexOf(s.charAt(e - 1)) >= 0) e--;
        return s.substring(0, e);
    }
}
