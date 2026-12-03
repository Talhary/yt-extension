package com.ytdl.mobile;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Playlist / manifest text as the page itself received it. Some CDNs hand out links that work once, so a second
 * request gets a 404: anything the page already downloaded is read from this copy instead.
 */
final class Bodies {
    private Bodies() {}

    static final Map<String, String> MAP = new ConcurrentHashMap<>();

    static void put(String url, String text) {
        if (MAP.size() > 60) MAP.clear();
        MAP.put(url, text);
    }

    /** The page's copy, else fetched. */
    static String text(String url, Http.Ctx ctx, Http.Cancel cancel) throws java.io.IOException {
        String t = MAP.get(url);
        return t != null ? t : Http.getText(url, ctx, cancel);
    }
}
