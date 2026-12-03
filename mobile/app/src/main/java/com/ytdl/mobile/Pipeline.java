package com.ytdl.mobile;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** Resolves a stream into quality choices, and downloads the chosen one. */
final class Pipeline {
    private Pipeline() {}

    static final class Option {
        final String label;
        final int quality;
        final boolean audioOnly;
        Option(String label, int quality, boolean audioOnly) { this.label = label; this.quality = quality; this.audioOnly = audioOnly; }
    }

    static Http.Ctx ctx(Job.Request r) {
        Http.Ctx c = new Http.Ctx(r.referer != null && !r.referer.isEmpty() ? r.referer : r.pageUrl, r.ua);
        return c;
    }

    // ------------------------------------------------------------------ choices

    /**
     * Hides playlists that are only a quality / audio / subtitle track of another listed stream, so the list shows
     * one entry per video instead of one per file. Blocking: run off the UI thread.
     */
    static List<Stream> dropChildren(List<Stream> in, java.util.Map<Stream, Job.Request> reqs) {
        java.util.Set<String> children = new java.util.HashSet<>();
        for (Stream s : in) {
            if (!s.type.equals("hls")) continue;
            Job.Request r = reqs.get(s);
            String text = Bodies.MAP.get(s.url);
            if (text == null) text = Http.quickText(s.url, ctx(r));
            if (text == null || !text.contains("#EXT-X-STREAM-INF")) continue;
            try {
                Hls.Master m = Hls.parseMaster(text, s.url);
                for (Hls.Variant v : m.variants) children.add(v.url);
                for (Hls.Rendition a : m.audios) children.add(a.url);
                for (Hls.Rendition a : m.subs) children.add(a.url);
            } catch (IOException ignored) {}
        }
        List<Stream> out = new ArrayList<>();
        for (Stream s : in) if (!(s.type.equals("hls") && children.contains(s.url))) out.add(s);
        return out;
    }

    /** Reads the stream and lists what can be downloaded from it. */
    static List<Option> options(Job.Request r, Http.Cancel cancel) throws IOException {
        Http.Ctx c = ctx(r);
        List<Option> out = new ArrayList<>();
        if (r.type.equals("hls")) {
            String text = Bodies.text(r.url, c, cancel);
            if (!text.contains("#EXT-X-STREAM-INF")) {
                Hls.Media md = Hls.parseMedia(text, r.url);
                if (md.live) throw new IOException("Live streams can't be downloaded");
                out.add(new Option("Video" + (md.duration > 0 ? " · " + Util.durText(md.duration) : ""), 0, false));
                out.add(new Option("Audio only (M4A)", 0, true));
                return out;
            }
            Hls.Master m = Hls.parseMaster(text, r.url);
            double dur = 0;
            try {
                Hls.Media md = Hls.parseMedia(Bodies.text(m.variants.get(0).url, c, cancel), m.variants.get(0).url);
                if (md.live) throw new IOException("Live streams can't be downloaded");
                dur = md.duration;
            } catch (IOException e) {
                if (String.valueOf(e.getMessage()).contains("Live")) throw e;
            }
            TreeMap<Integer, Long> best = new TreeMap<>((a, b) -> b - a);
            for (Hls.Variant v : m.variants) if (v.h > 0 && (!best.containsKey(v.h) || best.get(v.h) < v.bandwidth)) best.put(v.h, v.bandwidth);
            for (java.util.Map.Entry<Integer, Long> e : best.entrySet()) {
                long size = dur > 0 ? Math.round(e.getValue() / 8.0 * dur) : 0;
                out.add(new Option(e.getKey() + "p" + (size > 0 ? " · ~" + Util.sizeText(size) : ""), e.getKey(), false));
            }
            if (out.isEmpty()) out.add(new Option("Video", 0, false));
            out.add(new Option("Audio only (M4A)", 0, true));
            return out;
        }
        if (r.type.equals("dash")) {
            Dash.Mpd d = Dash.parse(Bodies.text(r.url, c, cancel), r.url);
            long audioBw = Dash.pickAudio(d.audio) == null ? 0 : Dash.pickAudio(d.audio).bandwidth;
            TreeMap<Integer, Long> best = new TreeMap<>((a, b) -> b - a);
            for (Dash.Rep v : d.video) {
                int h = v.side();
                if (h < 100000 && (!best.containsKey(h) || best.get(h) < v.bandwidth)) best.put(h, v.bandwidth);
            }
            for (java.util.Map.Entry<Integer, Long> e : best.entrySet()) {
                long size = d.duration > 0 ? Math.round((e.getValue() + audioBw) / 8.0 * d.duration) : 0;
                out.add(new Option(e.getKey() + "p" + (size > 0 ? " · ~" + Util.sizeText(size) : ""), e.getKey(), false));
            }
            if (out.isEmpty() && !d.video.isEmpty()) out.add(new Option("Video", 0, false));
            if (!d.audio.isEmpty()) out.add(new Option("Audio only (M4A)", 0, true));
            return out;
        }
        out.add(new Option("Download file", 0, false));
        return out;
    }

    // ------------------------------------------------------------------ download

    /** Blocking; runs on the service's thread. */
    static void run(Context app, Job job) throws IOException {
        Job.Request r = job.req;
        File dir = app.getCacheDir();
        File[] temps = new File[3];
        try {
            switch (r.type) {
                case "hls": hls(app, job, dir, temps); break;
                case "dash": dash(app, job, dir, temps); break;
                default: file(app, job, dir, temps); break;
            }
        } finally {
            for (File t : temps) if (t != null) t.delete();
        }
    }

    private static void part(Job job, double base, double share, double f) { job.progress = Math.min(0.97, base + share * Math.min(1, f)); }

    private static void hls(Context app, Job job, File dir, File[] temps) throws IOException {
        Job.Request r = job.req;
        Http.Ctx c = ctx(r);
        Http.Cancel cancel = job.cancel;
        String text = Bodies.text(r.url, c, cancel);
        String videoUrl = r.url, audioUrl = null;
        int height = 0;
        if (text.contains("#EXT-X-STREAM-INF")) {
            Hls.Master m = Hls.parseMaster(text, r.url);
            Hls.Variant v = Hls.pick(m.variants, r.quality);
            if (v == null) throw new IOException("No video in this playlist");
            videoUrl = v.url;
            height = v.h;
            for (Hls.Rendition a : m.audios) if (a.group.equals(v.audioGroup)) { audioUrl = a.url; break; }
        }
        boolean needVideo = !(r.audioOnly && audioUrl != null);
        List<String> urls = new ArrayList<>();
        if (needVideo) urls.add(videoUrl);
        if (audioUrl != null) urls.add(audioUrl);
        double share = 1.0 / urls.size();
        boolean fmp4 = false;
        for (int i = 0; i < urls.size(); i++) {
            String u = urls.get(i);
            Hls.Media md = Hls.parseMedia(Bodies.text(u, c, cancel), u);
            if (md.live) throw new IOException("Live streams can't be downloaded");
            List<Segments.Item> items = new ArrayList<>();
            if (md.init != null) { items.add(new Segments.Item(md.init.url, md.init.key, 0)); fmp4 = true; }
            for (Hls.Seg s : md.segs) items.add(new Segments.Item(s.url, s.key, s.seq));
            temps[i] = new File(dir, "job" + job.id + "-" + i + ".bin");
            final double base = i * share;
            double[] done = {0};
            Segments.download(items, c, cancel, u, temps[i], f -> { done[0] += f; part(job, base, share, done[0]); });
        }
        File first = temps[0], second = urls.size() > 1 ? temps[1] : null;
        finish(app, job, dir, temps, first, second, r.audioOnly, height, fmp4);
    }

    private static void dash(Context app, Job job, File dir, File[] temps) throws IOException {
        Job.Request r = job.req;
        Http.Ctx c = ctx(r);
        Http.Cancel cancel = job.cancel;
        Dash.Mpd d = Dash.parse(Bodies.text(r.url, c, cancel), r.url);
        Dash.Rep audio = Dash.pickAudio(d.audio);
        Dash.Rep video = r.audioOnly && audio != null ? null : Dash.pickVideo(d.video, r.quality);
        List<Dash.Rep> reps = new ArrayList<>();
        if (video != null) reps.add(video);
        if (audio != null && (video != null || r.audioOnly)) reps.add(audio);
        if (reps.isEmpty()) throw new IOException("No stream to download");
        double share = 1.0 / reps.size();
        for (int i = 0; i < reps.size(); i++) {
            Dash.Rep rep = reps.get(i);
            temps[i] = new File(dir, "job" + job.id + "-" + i + ".bin");
            final double base = i * share;
            double[] done = {0};
            Segments.download(Segments.plain(Dash.segmentUrls(rep)), c, cancel, r.url, temps[i], f -> { done[0] += f; part(job, base, share, done[0]); });
        }
        File first = temps[0], second = reps.size() > 1 ? temps[1] : null;
        finish(app, job, dir, temps, first, second, r.audioOnly, video == null ? 0 : video.side() < 100000 ? video.side() : 0, true);
    }

    /** Muxes the downloaded parts into an MP4 and saves it; falls back to the raw download if the phone can't mux it. */
    private static void finish(Context app, Job job, File dir, File[] temps, File first, File second, boolean audioOnly,
                               int height, boolean fragmentedMp4) throws IOException {
        job.state = "saving";
        job.cancel.check();
        File out = new File(dir, "job" + job.id + "-out.mp4");
        temps[2] = out;
        String base = job.name != null && !job.name.trim().isEmpty() ? Util.sanitize(job.name)
                : Util.sanitize(job.title) + (audioOnly ? " (audio)" : height > 0 ? " (" + height + "p)" : "");
        try {
            Mux.mux(first, audioOnly ? null : second, audioOnly, out);
            job.fileName = base + (audioOnly ? ".m4a" : ".mp4");
            job.result = Saver.save(app, out, job.fileName, audioOnly ? "audio/mp4" : "video/mp4");
        } catch (IOException e) {
            // The phone's muxer couldn't read it (or an unsupported codec): keep the downloaded stream as it is.
            out.delete();
            String ext = fragmentedMp4 ? ".mp4" : ".ts";
            job.fileName = base + ext;
            job.result = Saver.save(app, first, job.fileName, fragmentedMp4 ? "video/mp4" : "video/mp2t");
            job.error = "Saved without converting (" + e.getMessage() + ")";
        }
    }

    private static void file(Context app, Job job, File dir, File[] temps) throws IOException {
        Job.Request r = job.req;
        Http.Ctx c = ctx(r);
        File tmp = temps[0] = new File(dir, "job" + job.id + "-0.bin");
        long have = 0, total = -1;
        int tries = 0;
        while (true) {
            job.cancel.check();
            HttpURLConnection h = null;
            try {
                h = Http.open(r.url, c, have);
                int st = h.getResponseCode();
                if (st == 416 && have > 0) break; // already complete
                if (st != 200 && st != 206) {
                    boolean fatal = st == 401 || st == 403 || st == 404 || st == 410;
                    throw new Http.HttpError("HTTP " + st + " from " + Http.host(r.url), st, fatal);
                }
                String ct = String.valueOf(h.getContentType()).toLowerCase();
                if (ct.contains("text/html")) throw new Http.HttpError("the server sent a web page instead of the video", st, true);
                if (st == 200) have = 0; // the server ignored the range: start over
                long len = h.getContentLengthLong();
                if (total < 0 && len > 0) total = have + len;
                try (InputStream in = h.getInputStream(); FileOutputStream fo = new FileOutputStream(tmp, st == 206 && have > 0)) {
                    byte[] buf = new byte[128 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        job.cancel.check();
                        fo.write(buf, 0, n);
                        have += n;
                        if (total > 0) job.progress = Math.min(0.97, (double) have / total);
                    }
                }
                break;
            } catch (Http.HttpError e) {
                if (e.fatal) throw e;
                if (++tries > Http.MAX_TRIES) throw e;
            } catch (IOException e) {
                if ("Cancelled".equals(e.getMessage()) || ++tries > Http.MAX_TRIES) throw e;
                have = tmp.exists() ? tmp.length() : 0; // resume from what we have
            } finally {
                if (h != null) h.disconnect();
            }
            try { Thread.sleep(Math.min(8000, 500L * tries)); } catch (InterruptedException e) { throw new IOException("Cancelled"); }
        }
        job.state = "saving";
        String ext = "mp4";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\.(mp4|m4v|mov|webm|mkv|flv|avi|wmv|mpg|mpeg|3gp|mp3|m4a|aac|ogg|opus|flac|wav)(?:$|[?#])", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(r.url);
        if (m.find()) ext = m.group(1).toLowerCase();
        String mime = ext.equals("webm") ? "video/webm" : ext.equals("mkv") ? "video/x-matroska" : ext.equals("mp3") ? "audio/mpeg"
                : ext.matches("m4a|aac|ogg|opus|flac|wav") ? "audio/" + ext : "video/" + (ext.equals("m4v") || ext.equals("mov") ? "mp4" : ext);
        job.fileName = (job.name != null && !job.name.trim().isEmpty() ? Util.sanitize(job.name) : Util.sanitize(job.title)) + "." + ext;
        job.result = Saver.save(app, tmp, job.fileName, mime);
    }
}
