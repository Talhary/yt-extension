package com.ytdl.mobile;

import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;

/** Host-side test of the ad blocker (rules) and the list updater (ETag / 304). */
public class AdblockTest {
    static int fails = 0;
    static void check(String name, boolean ok) { System.out.println((ok ? "PASS " : "FAIL ") + name); if (!ok) fails++; }

    static String padding() { StringBuilder b = new StringBuilder(); for (int i = 0; i < 30; i++) b.append("! padding "); return b.toString(); }

    public static void main(String[] args) throws Exception {
        String rules = String.join("\n",
                "! Title: test", "[Adblock Plus 2.0]",
                "||ads.example.com^",
                "||tracker.net^$third-party",
                "/banner/*/ad_",
                "-ad-300x250.",
                "@@||ads.example.com/allowed^",
                "||cdn.site.com/ads.js$script,domain=news.com",
                "||stylesonly.com^$stylesheet",
                "||redirect.example.com^$redirect=noopjs",
                "||important.example.com^$important",
                "@@||important.example.com^",
                "||exact.example.com/path|",
                "/regex-rule/",
                "0.0.0.0 evil.example.org",
                "127.0.0.1 localhost",
                "example.com##.sponsor",
                "##.ad-banner",
                "##div:has(.x)",
                "news.com,blog.com##.promo");
        Adblock ab = new Adblock();
        ab.load(new StringReader(rules));
        String page = "https://site.com/page";

        check("||domain^ blocks its subdomains", ab.blocks("https://x.ads.example.com/a.js", Adblock.SCRIPT, page));
        check("look-alike host not blocked", !ab.blocks("https://myads.example.com/a.js", Adblock.SCRIPT, page));
        check("exception (@@) allows", !ab.blocks("https://ads.example.com/allowed/x.js", Adblock.SCRIPT, page));
        check("blocked path next to the exception", ab.blocks("https://ads.example.com/other/x.js", Adblock.SCRIPT, page));
        check("$third-party blocks from another site", ab.blocks("https://tracker.net/t.js", Adblock.SCRIPT, page));
        check("$third-party spares the site itself", !ab.blocks("https://tracker.net/t.js", Adblock.SCRIPT, "https://tracker.net/home"));
        check("path rule with wildcard", ab.blocks("https://x.org/banner/big/ad_1.png", Adblock.IMAGE, page));
        check("token rule", ab.blocks("https://x.org/img/photo-ad-300x250.gif", Adblock.IMAGE, page));
        check("$domain= applies on that page", ab.blocks("https://cdn.site.com/ads.js", Adblock.SCRIPT, "https://news.com/a"));
        check("$domain= not on other pages", !ab.blocks("https://cdn.site.com/ads.js", Adblock.SCRIPT, "https://other.com/a"));
        check("$script not applied to images", !ab.blocks("https://cdn.site.com/ads.js", Adblock.IMAGE, "https://news.com/a"));
        check("$stylesheet applies to css", ab.blocks("https://stylesonly.com/a.css", Adblock.STYLE, page));
        check("typed rule skipped when type unknown", !ab.blocks("https://stylesonly.com/a", 0, page));
        check("unsupported option ($redirect) skips the rule", !ab.blocks("https://redirect.example.com/x", Adblock.SCRIPT, page));
        check("$important beats an exception", ab.blocks("https://important.example.com/x", Adblock.SCRIPT, page));
        check("end anchor |", ab.blocks("https://exact.example.com/path", 0, page) && !ab.blocks("https://exact.example.com/path/more", 0, page));
        check("hosts-file line", ab.blocks("https://evil.example.org/p", 0, page));
        check("localhost line ignored", !ab.blocks("http://localhost/x", 0, page));
        check("unrelated URL passes", !ab.blocks("https://good.org/video.mp4", Adblock.MEDIA, page));
        check("cosmetic: site rule + generic", ab.cosmeticCss("www.example.com").contains(".sponsor{display:none!important}")
                && ab.cosmeticCss("other.org").contains(".ad-banner{") && !ab.cosmeticCss("other.org").contains(".sponsor"));
        check("cosmetic: multiple domains, unsupported :has skipped", ab.cosmeticCss("blog.com").contains(".promo{") && !ab.cosmeticCss("blog.com").contains(":has"));
        check("site(): co.uk style", Adblock.site("a.b.example.co.uk").equals("example.co.uk") && Adblock.site("x.y.com").equals("y.com"));

        // speed: 100k rules, 20k lookups
        StringBuilder big = new StringBuilder();
        java.util.Random rnd = new java.util.Random(1);
        for (int i = 0; i < 60000; i++) big.append("||host").append(rnd.nextInt(1_000_000)).append(".example").append(i % 50).append(".com^\n");
        for (int i = 0; i < 40000; i++) big.append("/path").append(rnd.nextInt(1_000_000)).append("/ad").append(i).append(".js\n");
        Adblock many = new Adblock();
        long t0 = System.currentTimeMillis();
        many.load(new StringReader(big.toString()));
        long loadMs = System.currentTimeMillis() - t0;
        t0 = System.currentTimeMillis();
        int hit = 0;
        for (int i = 0; i < 20000; i++) if (many.blocks("https://cdn" + i + ".good.org/static/app" + i + ".js?v=3", Adblock.SCRIPT, page)) hit++;
        long matchMs = System.currentTimeMillis() - t0;
        System.out.println("   100k rules: load " + loadMs + " ms, 20k lookups " + matchMs + " ms, false hits " + hit);
        check("100k rules load < 5 s and 20k lookups < 2 s, no false hits", loadMs < 5000 && matchMs < 2000 && hit == 0);

        // list updater: first download, then 304
        AtomicInteger full = new AtomicInteger(), notMod = new AtomicInteger();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] body = (rules + "\n||added.example.net^\n" + padding()).getBytes();
        srv.createContext("/list.txt", ex -> {
            if ("\"v1\"".equals(ex.getRequestHeaders().getFirst("If-None-Match"))) { notMod.incrementAndGet(); ex.sendResponseHeaders(304, -1); ex.close(); return; }
            full.incrementAndGet();
            ex.getResponseHeaders().add("ETag", "\"v1\"");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        srv.start();
        String[][] lists = {{"t1", "http://127.0.0.1:" + srv.getAddress().getPort() + "/list.txt"}, {"missing", "http://127.0.0.1:" + srv.getAddress().getPort() + "/none.txt"}};
        File dir = Files.createTempDirectory("filters").toFile();
        int c1 = FilterLists.update(dir, lists);
        int c2 = FilterLists.update(dir, lists);
        check("update: first run downloads, offline/missing list is skipped", c1 == 1 && full.get() == 1);
        check("update: unchanged list -> 304, nothing re-downloaded", c2 == 0 && notMod.get() == 1 && full.get() == 1);
        check("update: records the check time", FilterLists.lastChecked(dir) > 0);
        Adblock built = FilterLists.build(dir, lists);
        check("build from the downloaded list", built.blocks("https://added.example.net/x", 0, page) && built.ruleCount() >= 10);
        srv.stop(0);

        System.out.println(fails == 0 ? "ALL PASSED" : fails + " FAILED");
        System.exit(fails == 0 ? 0 : 1);
    }
}
