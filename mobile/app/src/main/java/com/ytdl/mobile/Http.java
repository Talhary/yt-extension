package com.ytdl.mobile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Random;

/**
 * HTTP with the headers a browser would send (Referer, Origin, cookies, User-Agent) and patient retries.
 * Unlike a browser extension an app can set any header, which is what the protected CDNs want.
 */
final class Http {
    private Http() {}

    interface CookieSource { String get(String url); }
    static CookieSource cookies = url -> null;

    /** Who we pretend to be: the page the video was found on. */
    static final class Ctx {
        String referer, origin, ua;
        Ctx(String referer, String ua) {
            this.referer = referer;
            this.ua = ua;
            try {
                URL u = new URL(referer);
                this.origin = u.getProtocol() + "://" + u.getAuthority();
            } catch (Exception e) { this.origin = null; }
        }
    }

    static final class Cancel {
        volatile boolean on;
        void check() throws IOException { if (on) throw new IOException("Cancelled"); }
    }

    static final class HttpError extends IOException {
        final int status;
        final boolean fatal;
        HttpError(String msg, int status, boolean fatal) { super(msg); this.status = status; this.fatal = fatal; }
    }

    static final int MAX_TRIES = 12;
    private static final Random RND = new Random();

    static HttpURLConnection open(String url, Ctx c, long from) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(15000);
        h.setReadTimeout(30000);
        h.setInstanceFollowRedirects(true);
        if (c != null) {
            if (c.ua != null) h.setRequestProperty("User-Agent", c.ua);
            if (c.referer != null) h.setRequestProperty("Referer", c.referer);
            if (c.origin != null) h.setRequestProperty("Origin", c.origin);
        }
        String ck = cookies.get(url);
        if (ck != null && !ck.isEmpty()) h.setRequestProperty("Cookie", ck);
        h.setRequestProperty("Accept", "*/*");
        if (from > 0) h.setRequestProperty("Range", "bytes=" + from + "-");
        return h;
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(64 * 1024);
        byte[] buf = new byte[32 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    static String host(String url) {
        try { return new URL(url).getHost(); } catch (Exception e) { return url; }
    }

    private static void sleep(long ms, Cancel cancel) throws IOException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            cancel.check();
            try { Thread.sleep(Math.min(200, Math.max(1, end - System.currentTimeMillis()))); }
            catch (InterruptedException e) { throw new IOException("Cancelled"); }
        }
    }

    /**
     * GET with retries: rate limits (429), server errors and dropped connections are retried many times with a
     * growing pause (the server's Retry-After if it sends one). Refusals (401/403/404/410) and "web page instead of
     * media" replies are final.
     */
    static byte[] get(String url, Ctx c, Cancel cancel, boolean media) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < MAX_TRIES; attempt++) {
            cancel.check();
            long wait = Math.min(15000L, 400L << attempt);
            HttpURLConnection h = null;
            try {
                h = open(url, c, 0);
                int st = h.getResponseCode();
                if (st >= 200 && st < 300) {
                    byte[] b = readAll(h.getInputStream());
                    if (media && Util.looksLikePage(h.getContentType(), b)) {
                        throw new HttpError("the server sent a web page instead of video (" + host(url) + ")", st, true);
                    }
                    return b;
                }
                last = new HttpError("HTTP " + st + " from " + host(url), st, st == 401 || st == 403 || st == 404 || st == 410);
                if (((HttpError) last).fatal) throw last;
                if (st == 429 || st == 503) {
                    String ra = h.getHeaderField("Retry-After");
                    try { if (ra != null) wait = Math.min(60000L, Math.max(wait, Long.parseLong(ra.trim()) * 1000)); } catch (NumberFormatException ignored) {}
                }
            } catch (HttpError e) {
                if (e.fatal) throw e;
                last = e;
            } catch (IOException e) {
                if ("Cancelled".equals(e.getMessage())) throw e;
                last = e; // dropped connection / timeout: retry
            } finally {
                if (h != null) h.disconnect();
            }
            sleep((long) (wait * (0.75 + RND.nextDouble() * 0.5)), cancel);
        }
        throw new IOException("Failed after retries (" + (last == null ? "?" : last.getMessage()) + ")");
    }

    /** One quick attempt (no retries); null if it fails. */
    static String quickText(String url, Ctx c) {
        HttpURLConnection h = null;
        try {
            h = open(url, c, 0);
            h.setConnectTimeout(6000);
            h.setReadTimeout(8000);
            if (h.getResponseCode() / 100 != 2) return null;
            return new String(readAll(h.getInputStream()), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        } finally {
            if (h != null) h.disconnect();
        }
    }

    static String getText(String url, Ctx c, Cancel cancel) throws IOException {
        return new String(get(url, c, cancel, false), java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Manifests are signed with a query (?token=...) the segment URLs may not repeat: try the manifest's query once. */
    static String withQuery(String url, String manifestUrl) {
        try {
            URL u = new URL(url), m = new URL(manifestUrl);
            if (m.getQuery() == null || u.getQuery() != null || !u.getHost().equals(m.getHost())) return null;
            return url + "?" + m.getQuery();
        } catch (Exception e) { return null; }
    }

    /** One media segment: refusals are retried once with the manifest's query. Junk in front is cut off. */
    static byte[] segment(String url, Ctx c, Cancel cancel, String manifestUrl, boolean trim) throws IOException {
        byte[] d;
        try {
            d = get(url, c, cancel, true);
        } catch (HttpError e) {
            String alt = e.status >= 400 && e.status < 500 ? withQuery(url, manifestUrl) : null;
            if (alt == null) throw e;
            d = get(alt, c, cancel, true);
        }
        return trim ? Util.trimToMedia(d) : d;
    }
}
