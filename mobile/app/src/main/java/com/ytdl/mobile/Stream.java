package com.ytdl.mobile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** A video link the page loaded, and the list of them for one browsing session. */
final class Stream {
    final String type;      // hls | dash | file
    final String url;
    String referer;         // the Referer the page sent for it, if known
    String via;             // how we learned of it: net (seen loading) | fetch / xhr (page script) | dom | scan
    long size;
    final long time = System.currentTimeMillis();

    Stream(String type, String url, String via) { this.type = type; this.url = url; this.via = via; }

    static int rankOf(String url, String via) {
        if (Bodies.MAP.containsKey(url)) return 0; // the page already got this playlist
        if ("net".equals(via) || "fetch".equals(via) || "xhr".equals(via) || "body".equals(via) || "sniff".equals(via)) return 1;
        if ("dom".equals(via) || "meta".equals(via) || "element".equals(via)) return 2;
        return 3;
    }

    int rank() { return rankOf(url, via); }

    String label() {
        String name = url;
        try {
            java.net.URL u = new java.net.URL(url);
            String p = u.getPath();
            name = p.substring(p.lastIndexOf('/') + 1);
            if (name.isEmpty()) name = u.getHost();
            name = u.getHost() + " · " + (name.length() > 28 ? "…" + name.substring(name.length() - 26) : name);
        } catch (Exception ignored) {}
        String kind = type.equals("hls") ? "HLS" : type.equals("dash") ? "DASH" : "File";
        return kind + (size > 0 ? " · " + Util.sizeText(size) : "") + "\n" + name;
    }

    /** Streams seen on the current page (and a log of failures, for the debug report). */
    static final class Store {
        private final List<Stream> list = new ArrayList<>();
        private final Map<String, Stream> byKey = new HashMap<>();
        private final List<String> notes = new ArrayList<>();
        private boolean mse;

        synchronized void add(String type, String url, String via, String referer, long size) {
            String key = type + url;
            Stream s = byKey.get(key);
            if (s == null) {
                s = new Stream(type, url, via);
                byKey.put(key, s);
                list.add(s);
            } else if (rankOf(url, via) < s.rank()) {
                s.via = via;
            }
            if (referer != null && !referer.isEmpty()) s.referer = referer;
            if (size > 0) s.size = size;
        }

        synchronized void note(String text) { if (notes.size() < 60) notes.add(text); }
        synchronized void sawMse() { mse = true; }
        synchronized boolean mse() { return mse; }
        synchronized void clear() { list.clear(); byKey.clear(); notes.clear(); mse = false; Bodies.MAP.clear(); }
        synchronized int count() { return list.size(); }

        /** Best first. */
        synchronized List<Stream> sorted() {
            List<Stream> out = new ArrayList<>(list);
            Collections.sort(out, (a, b) -> a.rank() != b.rank() ? Integer.compare(a.rank(), b.rank()) : Long.compare(b.time, a.time));
            return out;
        }

        synchronized String report(String page) {
            StringBuilder sb = new StringBuilder("Page: ").append(page).append("\n").append(list.size()).append(" streams, ")
                    .append(Bodies.MAP.size()).append(" playlist copies, mediasource=").append(mse).append("\n\n");
            for (Stream s : list) {
                sb.append('[').append(s.type).append("] via=").append(s.via).append(s.size > 0 ? " size=" + s.size : "")
                        .append(s.referer != null ? " referer=" + s.referer : "").append("\n   ").append(shorten(s.url)).append('\n');
            }
            for (String n : notes) sb.append(n).append('\n');
            return sb.toString();
        }

        private static String shorten(String u) {
            return u.length() > 170 ? u.substring(0, 90) + "…" + u.substring(u.length() - 60) : u;
        }
    }
}
