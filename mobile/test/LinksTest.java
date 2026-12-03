package com.ytdl.mobile;

/** Host-side test of Links: what another app can hand to the app, and what is refused. */
public class LinksTest {
    static int fails = 0;
    static void eq(String name, String got, String want) {
        boolean ok = want == null ? got == null : want.equals(got);
        System.out.println((ok ? "PASS " : "FAIL ") + name + (ok ? "" : "   got=" + got));
        if (!ok) fails++;
    }

    public static void main(String[] a) {
        eq("shared text: link inside a sentence", Links.fromText("watch this https://site.com/watch?v=1, wow"), "https://site.com/watch?v=1");
        eq("shared text: trailing punctuation dropped", Links.fromText("(see https://a.com/x)."), "https://a.com/x");
        eq("shared text: no link", Links.fromText("just words"), null);
        eq("shared text: null", Links.fromText(null), null);
        eq("web link as is", Links.fromData("https://a.com/x?y=1"), "https://a.com/x?y=1");
        eq("http link", Links.fromData("http://a.com/x"), "http://a.com/x");
        eq("ytdl://open?url=<encoded>", Links.fromData("ytdl://open?url=https%3A%2F%2Fa.com%2Fp%3Fx%3D1%26y%3D2"), "https://a.com/p?x=1&y=2");
        eq("ytdl://open?url=<encoded>&other", Links.fromData("ytdl://open?url=https%3A%2F%2Fa.com%2Fp&from=app"), "https://a.com/p");
        eq("ytdl://<plain link>", Links.fromData("ytdl://https://a.com/p?x=1"), "https://a.com/p?x=1");
        eq("ytdl://open/<encoded>", Links.fromData("ytdl://open/https%3A%2F%2Fa.com%2Fp"), "https://a.com/p");
        eq("videodl: scheme", Links.fromData("videodl:https://a.com/p"), "https://a.com/p");
        eq("refuses javascript:", Links.fromData("javascript:alert(1)"), null);
        eq("refuses file:", Links.fromData("file:///sdcard/x.mp4"), null);
        eq("refuses content:", Links.fromData("content://media/external/video/1"), null);
        eq("refuses a wrapped javascript:", Links.fromData("ytdl://open?url=javascript%3Aalert(1)"), null);
        eq("refuses a wrapped file:", Links.fromData("ytdl://open?url=file%3A%2F%2F%2Fdata%2Fx"), null);
        eq("refuses a link with spaces / no host", Links.fromData("https://"), null);
        eq("refuses an empty ytdl link", Links.fromData("ytdl://"), null);
        eq("refuses other schemes", Links.fromData("intent://x#Intent;scheme=https;end"), null);
        eq("null data", Links.fromData(null), null);
        eq("file name: forbidden characters replaced", Util.sanitize("Movie: Part 1/2? <best>"), "Movie_ Part 1_2_ _best_");
        eq("file name: path tricks neutralised", Util.sanitize("../../etc/passwd"), ".._.._etc_passwd");
        eq("file name: empty falls back", Util.sanitize("   "), "video");
        eq("file name: trailing dots/spaces trimmed", Util.sanitize("clip ... "), "clip");
        System.out.println(fails == 0 ? "ALL PASSED" : fails + " FAILED");
        System.exit(fails == 0 ? 0 : 1);
    }
}
