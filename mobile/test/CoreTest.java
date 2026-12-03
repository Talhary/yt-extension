package com.ytdl.mobile;

import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Host-side test of the pure-Java core (no Android). Run by test/run.ps1. */
public class CoreTest {
    static int fails = 0;
    static void check(String name, boolean ok) { System.out.println((ok ? "PASS " : "FAIL ") + name); if (!ok) fails++; }

    static byte[] ts(int fill) { byte[] b = new byte[188 * 5]; Arrays.fill(b, (byte) fill); for (int i = 0; i < 5; i++) b[i * 188] = 0x47; return b; }
    static byte[] cat(byte[]... a) { int n = 0; for (byte[] x : a) n += x.length; byte[] o = new byte[n]; int p = 0; for (byte[] x : a) { System.arraycopy(x, 0, o, p, x.length); p += x.length; } return o; }
    static final byte[] PNG = cat(new byte[]{(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a}, new byte[300]);

    public static void main(String[] args) throws Exception {
        byte[] key = new byte[16]; Arrays.fill(key, (byte) 7);
        AtomicInteger hits429 = new AtomicInteger();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        Map<String, byte[]> files = new HashMap<>();
        files.put("/plain.m3u8", ("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:0\n#EXTINF:4,\ns0.png\n#EXTINF:4,\ns1.png\n#EXTINF:4,\ns2.png\n#EXT-X-ENDLIST").getBytes());
        files.put("/s0.png", cat(PNG, ts(1))); files.put("/s1.png", cat(PNG, ts(2))); files.put("/s2.png", cat(PNG, ts(3)));
        files.put("/aes.m3u8", ("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:10\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXTINF:4,\ne0.png\n#EXTINF:4,\ne1.png\n#EXT-X-ENDLIST").getBytes());
        files.put("/key.bin", key);
        for (int i = 0; i < 2; i++) {
            byte[] iv = new byte[16]; iv[15] = (byte) (10 + i);
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            files.put("/e" + i + ".png", c.doFinal(cat(PNG, ts(20 + i))));
        }
        files.put("/master.m3u8", ("#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"English\",LANGUAGE=\"en\",URI=\"aud.m3u8\"\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,AUDIO=\"a\"\nv1080.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360,AUDIO=\"a\"\nv360.m3u8").getBytes());
        files.put("/limited.bin", cat(ts(5)));
        files.put("/signed.mpd", ("<?xml version=\"1.0\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\" mediaPresentationDuration=\"PT20S\"><Period>"
                + "<AdaptationSet contentType=\"video\"><Representation id=\"2\" mimeType=\"video/mp4\" codecs=\"avc1.4d401f\" bandwidth=\"500000\" width=\"854\" height=\"480\">"
                + "<SegmentTemplate timescale=\"24000\" initialization=\"/p/init-stream$RepresentationID$.m4s\" media=\"/p/chunk-stream$RepresentationID$-$Number%05d$.m4s\" startNumber=\"1\"><SegmentTimeline><S t=\"0\" d=\"96000\"/><S d=\"96000\" r=\"2\"/></SegmentTimeline></SegmentTemplate></Representation>"
                + "<Representation id=\"9\" mimeType=\"video/mp4\" codecs=\"avc1.4d4028\" bandwidth=\"2000000\" width=\"1920\" height=\"1080\"><BaseURL>big.mp4</BaseURL></Representation></AdaptationSet>"
                + "<AdaptationSet contentType=\"audio\" lang=\"en\"><Representation id=\"3\" mimeType=\"audio/mp4\" codecs=\"mp4a.40.2\" bandwidth=\"128000\"><SegmentTemplate timescale=\"48000\" initialization=\"/p/init-stream$RepresentationID$.m4s\" media=\"/p/chunk-stream$RepresentationID$-$Number%05d$.m4s\"><SegmentTimeline><S t=\"0\" d=\"192000\" r=\"-1\"/></SegmentTimeline></SegmentTemplate></Representation></AdaptationSet>"
                + "</Period></MPD>").getBytes());
        // protected segments need ?sc=TOK; a rate limit on /limited.bin answers 429 twice
        srv.createContext("/", ex -> {
            String p = ex.getRequestURI().getPath();
            byte[] body = files.get(p);
            int st = 200;
            if (p.startsWith("/p/")) { if (!"sc=TOK".equals(ex.getRequestURI().getQuery())) { body = new byte[0]; st = 403; } else body = cat(ts(9)); }
            if (p.equals("/limited.bin") && hits429.incrementAndGet() <= 2) { ex.getResponseHeaders().add("Retry-After", "1"); body = new byte[0]; st = 429; }
            if (p.equals("/page.bin")) { body = "<html>blocked</html>".getBytes(); ex.getResponseHeaders().add("Content-Type", "text/html"); }
            if (body == null) { body = new byte[0]; st = 404; }
            if (p.endsWith(".png")) ex.getResponseHeaders().add("Content-Type", "image/png");
            ex.sendResponseHeaders(st, body.length == 0 ? -1 : body.length);
            if (body.length > 0) ex.getResponseBody().write(body);
            ex.close();
        });
        srv.start();

        Http.Ctx ctx = new Http.Ctx(base + "/", "TestUA");
        Http.Cancel cancel = new Http.Cancel();
        Segments.Progress noProgress = f -> {};
        File tmp = Files.createTempFile("seg", ".ts").toFile();

        // trim
        check("trim: PNG header cut off", Util.trimToMedia(cat(PNG, ts(1))).length == 940);
        check("trim: clean TS untouched", Util.trimToMedia(ts(1)).length == 940);

        // HLS media playlist with disguised segments
        Hls.Media md = Hls.parseMedia(Http.getText(base + "/plain.m3u8", ctx, cancel), base + "/plain.m3u8");
        List<Segments.Item> items = new ArrayList<>();
        for (Hls.Seg s : md.segs) items.add(new Segments.Item(s.url, s.key, s.seq));
        Segments.download(items, ctx, cancel, base + "/plain.m3u8", tmp, noProgress);
        byte[] out = Files.readAllBytes(tmp.toPath());
        check("HLS disguised: 3 clean segments in order", out.length == 940 * 3 && out[0] == 0x47 && out[1] == 1 && out[941] == 2 && out[1881] == 3);

        // HLS AES-128 with disguised plaintext, default IV = sequence number
        md = Hls.parseMedia(Http.getText(base + "/aes.m3u8", ctx, cancel), base + "/aes.m3u8");
        items.clear();
        for (Hls.Seg s : md.segs) items.add(new Segments.Item(s.url, s.key, s.seq));
        Segments.download(items, ctx, cancel, base + "/aes.m3u8", tmp, noProgress);
        out = Files.readAllBytes(tmp.toPath());
        check("HLS AES-128: decrypted and trimmed", out.length == 940 * 2 && out[0] == 0x47 && out[1] == 20 && out[941] == 21);

        // master: variants, audio rendition, pick
        Hls.Master m = Hls.parseMaster(new String(files.get("/master.m3u8")), base + "/master.m3u8");
        check("master: 2 variants, best first", m.variants.size() == 2 && m.variants.get(0).h == 1080);
        check("master: audio rendition found", m.audios.size() == 1 && m.audios.get(0).group.equals("a") && m.variants.get(0).audioGroup.equals("a"));
        check("pick 720 -> 360p", Hls.pick(m.variants, 720).h == 360);
        check("pick 0 -> 1080p", Hls.pick(m.variants, 0).h == 1080);

        // retries: two 429s then success
        long t0 = System.currentTimeMillis();
        byte[] lim = Http.get(base + "/limited.bin", ctx, cancel, true);
        check("429 x2 then ok (honours Retry-After)", lim.length == 940 && System.currentTimeMillis() - t0 >= 1500);

        // a web page served as media is refused, not saved
        boolean refused = false;
        try { Http.get(base + "/page.bin", ctx, cancel, true); } catch (Http.HttpError e) { refused = e.fatal; }
        check("HTML page instead of media is rejected", refused);
        boolean nf = false;
        try { Http.get(base + "/nope", ctx, cancel, true); } catch (Http.HttpError e) { nf = e.status == 404; }
        check("404 fails fast", nf);

        // DASH: root-relative templates, signed manifest query carried to segments
        Dash.Mpd mpd = Dash.parse(new String(files.get("/signed.mpd")), base + "/signed.mpd?sc=TOK");
        check("DASH: 2 video reps, 1 audio", mpd.video.size() == 2 && mpd.audio.size() == 1 && mpd.duration == 20);
        Dash.Rep v = Dash.pickVideo(mpd.video, 480);
        check("DASH: pick 480 -> id 2", v.id.equals("2"));
        List<String> urls = Dash.segmentUrls(v);
        check("DASH: 1 init + 4 segments, zero-padded", urls.size() == 5 && urls.get(1).endsWith("/p/chunk-stream2-00001.m4s") && urls.get(0).endsWith("/p/init-stream2.m4s"));
        List<String> aurls = Dash.segmentUrls(Dash.pickAudio(mpd.audio));
        check("DASH: audio timeline r=-1 expands to 20s/4s", aurls.size() == 1 + 5 || aurls.size() == 1 + 6);
        Segments.download(Segments.plain(urls), ctx, cancel, base + "/signed.mpd?sc=TOK", tmp, noProgress);
        check("DASH: segments fetched via manifest query retry", Files.size(tmp.toPath()) == 940 * 5);
        check("DASH: single-file BaseURL rep", Dash.segmentUrls(mpd.video.get(1)).get(0).endsWith("/big.mp4"));

        srv.stop(0);
        tmp.delete();
        System.out.println(fails == 0 ? "ALL PASSED" : fails + " FAILED");
        System.exit(fails == 0 ? 0 : 1);
    }
}
