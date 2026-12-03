package com.ytdl.mobile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Properties;

/** The public filter lists behind uBlock Origin Lite, downloaded to a folder and kept up to date. Pure Java. */
final class FilterLists {
    private FilterLists() {}

    static final String[][] LISTS = {
            {"ublock-filters", "https://ublockorigin.github.io/uAssets/filters/filters.min.txt"},
            {"ublock-badware", "https://ublockorigin.github.io/uAssets/filters/badware.min.txt"},
            {"ublock-privacy", "https://ublockorigin.github.io/uAssets/filters/privacy.min.txt"},
            {"ublock-unbreak", "https://ublockorigin.github.io/uAssets/filters/unbreak.min.txt"},
            {"easylist", "https://easylist.to/easylist/easylist.txt"},
            {"easyprivacy", "https://easylist.to/easylist/easyprivacy.txt"},
            {"peter-lowe", "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=0&mimetype=plaintext"},
    };

    static File file(File dir, String name) { return new File(dir, name + ".txt"); }

    private static Properties readMeta(File dir) {
        Properties p = new Properties();
        File f = new File(dir, "meta.properties");
        if (f.exists()) try (InputStream in = new FileInputStream(f)) { p.load(in); } catch (IOException ignored) {}
        return p;
    }

    private static void writeMeta(File dir, Properties p) {
        try (OutputStream out = new FileOutputStream(new File(dir, "meta.properties"))) { p.store(out, null); } catch (IOException ignored) {}
    }

    /** When the lists were last checked (ms since epoch), 0 if never. */
    static long lastChecked(File dir) {
        try { return Long.parseLong(readMeta(dir).getProperty("checked", "0")); } catch (NumberFormatException e) { return 0; }
    }

    /**
     * Checks every list and downloads the ones that changed (ETag / Last-Modified, so an unchanged list costs a few
     * hundred bytes). Returns how many lists were updated; lists that can't be reached keep their old copy.
     */
    static int update(File dir, String[][] lists) {
        dir.mkdirs();
        Properties meta = readMeta(dir);
        int changed = 0;
        for (String[] l : lists) {
            String name = l[0];
            File target = file(dir, name);
            HttpURLConnection h = null;
            try {
                h = (HttpURLConnection) new URL(l[1]).openConnection();
                h.setConnectTimeout(15000);
                h.setReadTimeout(60000);
                h.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) VideoDownloader/1.0");
                if (target.exists()) {
                    String etag = meta.getProperty(name + ".etag"), mod = meta.getProperty(name + ".mod");
                    if (etag != null) h.setRequestProperty("If-None-Match", etag);
                    if (mod != null) h.setRequestProperty("If-Modified-Since", mod);
                }
                int st = h.getResponseCode();
                if (st == 304) continue;
                if (st != 200) continue;
                File tmp = new File(dir, name + ".tmp");
                long n = 0;
                try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[64 * 1024];
                    int r;
                    while ((r = in.read(buf)) > 0) { out.write(buf, 0, r); n += r; }
                }
                if (n < 200) { tmp.delete(); continue; } // an error page or empty answer: keep the old list
                target.delete();
                if (!tmp.renameTo(target)) { tmp.delete(); continue; }
                String etag = h.getHeaderField("ETag"), mod = h.getHeaderField("Last-Modified");
                if (etag != null) meta.setProperty(name + ".etag", etag); else meta.remove(name + ".etag");
                if (mod != null) meta.setProperty(name + ".mod", mod); else meta.remove(name + ".mod");
                changed++;
            } catch (IOException ignored) {
                // offline or the server is down: try again next time
            } finally {
                if (h != null) h.disconnect();
            }
        }
        meta.setProperty("checked", String.valueOf(System.currentTimeMillis()));
        writeMeta(dir, meta);
        return changed;
    }

    /** Builds the blocker from the downloaded lists. */
    static Adblock build(File dir, String[][] lists) {
        Adblock ab = new Adblock();
        for (String[] l : lists) {
            File f = file(dir, l[0]);
            if (!f.exists()) continue;
            try (java.io.Reader r = new java.io.InputStreamReader(new FileInputStream(f), java.nio.charset.StandardCharsets.UTF_8)) {
                ab.load(r);
            } catch (IOException ignored) {}
        }
        return ab;
    }
}
