package com.ytdl.mobile;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** HLS playlists: parsing only (pure Java). */
final class Hls {
    private Hls() {}

    static final class Variant { int h; long bandwidth; String url; String audioGroup = ""; }
    static final class Rendition { String url, name = "", lang = "", group = ""; }
    static final class Key { String uri, iv; }
    static final class Seg { String url; Key key; long seq; }

    static final class Master {
        final List<Variant> variants = new ArrayList<>();
        final List<Rendition> audios = new ArrayList<>(), subs = new ArrayList<>();
        boolean isMaster() { return !variants.isEmpty(); }
    }

    static final class Media {
        Seg init;
        final List<Seg> segs = new ArrayList<>();
        double duration;
        boolean live;
    }

    static Master parseMaster(String text, String url) throws IOException {
        if (!text.trim().startsWith("#EXTM3U")) throw new IOException("not an HLS playlist");
        Master m = new Master();
        String[] lines = text.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                Map<String, String> a = Util.attrs(line.substring(18));
                Variant v = new Variant();
                String res = a.get("RESOLUTION");
                if (res != null && res.contains("x")) {
                    try {
                        String[] p = res.split("x");
                        v.h = Math.min(Integer.parseInt(p[0]), Integer.parseInt(p[1]));
                    } catch (NumberFormatException ignored) {}
                }
                try { v.bandwidth = Long.parseLong(a.getOrDefault("BANDWIDTH", "0")); } catch (NumberFormatException ignored) {}
                v.audioGroup = a.getOrDefault("AUDIO", "");
                for (int j = i + 1; j < lines.length; j++) {
                    String l = lines[j].trim();
                    if (!l.isEmpty() && !l.startsWith("#")) { v.url = Util.abs(url, l); break; }
                }
                if (v.url != null) m.variants.add(v);
            } else if (line.startsWith("#EXT-X-MEDIA:")) {
                Map<String, String> a = Util.attrs(line.substring(13));
                String uri = a.get("URI");
                if (uri == null) continue;
                Rendition r = new Rendition();
                r.url = Util.abs(url, uri);
                r.name = a.getOrDefault("NAME", "");
                r.lang = a.getOrDefault("LANGUAGE", "");
                r.group = a.getOrDefault("GROUP-ID", "");
                String type = a.getOrDefault("TYPE", "");
                if (type.equals("AUDIO")) { boolean dup = false; for (Rendition x : m.audios) if (x.url.equals(r.url)) dup = true; if (!dup) m.audios.add(r); }
                else if (type.equals("SUBTITLES")) m.subs.add(r);
            }
        }
        Collections.sort(m.variants, (x, y) -> Long.compare(y.bandwidth, x.bandwidth));
        return m;
    }

    static Media parseMedia(String text, String url) throws IOException {
        Media md = new Media();
        long seq = 0;
        Key key = null;
        boolean expect = false;
        boolean end = false, vod = false;
        double dur = 0, cur = 0;
        for (String line : text.split("\\r?\\n")) {
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                try { seq = Long.parseLong(line.substring(22).trim()); } catch (NumberFormatException ignored) {}
            } else if (line.startsWith("#EXT-X-KEY:")) {
                Map<String, String> a = Util.attrs(line.substring(11));
                String method = a.getOrDefault("METHOD", "NONE");
                if (method.equals("NONE")) key = null;
                else if (method.equals("AES-128")) {
                    key = new Key();
                    key.uri = Util.abs(url, a.getOrDefault("URI", ""));
                    key.iv = a.get("IV");
                } else throw new IOException("This stream uses " + method + " encryption, which can't be removed");
            } else if (line.startsWith("#EXT-X-MAP:")) {
                Map<String, String> a = Util.attrs(line.substring(11));
                if (a.containsKey("BYTERANGE")) throw new IOException("Byte-range HLS isn't supported");
                Seg s = new Seg();
                s.url = Util.abs(url, a.getOrDefault("URI", ""));
                s.key = key;
                md.init = s;
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                throw new IOException("Byte-range HLS isn't supported");
            } else if (line.startsWith("#EXTINF:")) {
                expect = true;
                try { cur = Double.parseDouble(line.substring(8).split(",")[0].trim()); } catch (NumberFormatException e) { cur = 0; }
            } else if (line.startsWith("#EXT-X-ENDLIST")) {
                end = true;
            } else if (line.startsWith("#EXT-X-PLAYLIST-TYPE:VOD")) {
                vod = true;
            } else if (!line.trim().isEmpty() && !line.startsWith("#") && expect) {
                Seg s = new Seg();
                s.url = Util.abs(url, line.trim());
                s.key = key;
                s.seq = seq + md.segs.size();
                md.segs.add(s);
                dur += cur;
                expect = false;
            }
        }
        if (md.segs.isEmpty()) throw new IOException("The playlist has no segments");
        md.duration = dur;
        md.live = !end && !vod;
        return md;
    }

    /** Picks the rendition for `quality` (short side): the best not above it, else the smallest. 0 = best. */
    static Variant pick(List<Variant> variants, int quality) {
        Variant best = null, smallest = null;
        for (Variant v : variants) {
            if (v.h == 0) continue;
            if (smallest == null || v.h < smallest.h) smallest = v;
            if ((quality == 0 || v.h <= quality) && (best == null || v.h > best.h || (v.h == best.h && v.bandwidth > best.bandwidth))) best = v;
        }
        if (best != null) return best;
        if (smallest != null) return smallest;
        return variants.isEmpty() ? null : variants.get(0);
    }
}
