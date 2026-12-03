package com.ytdl.mobile;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Puts downloaded video / audio streams into one MP4 with Android's own muxer. Nothing is re-encoded. */
final class Mux {
    private Mux() {}

    private static final class Src {
        MediaExtractor ex;
        final Map<Integer, Integer> map = new HashMap<>(); // track in the source -> track in the output
    }

    private static boolean isMime(MediaFormat f, String prefix) {
        String m = f.getString(MediaFormat.KEY_MIME);
        return m != null && m.startsWith(prefix);
    }

    /**
     * video: a file with the video (and audio, unless `audio` is given).
     * audio: separate audio file, or null. audioOnly: write only the audio.
     */
    static void mux(File video, File audio, boolean audioOnly, File out) throws IOException {
        List<Src> srcs = new ArrayList<>();
        MediaMuxer mm = null;
        boolean started = false;
        try {
            mm = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int maxSize = 2 * 1024 * 1024;

            Src a = new Src();
            a.ex = new MediaExtractor();
            a.ex.setDataSource(video.getPath());
            srcs.add(a);
            Src b = null;
            if (audio != null) {
                b = new Src();
                b.ex = new MediaExtractor();
                b.ex.setDataSource(audio.getPath());
                srcs.add(b);
            }

            boolean haveVideo = false, haveAudio = false;
            for (int i = 0; i < a.ex.getTrackCount(); i++) {
                MediaFormat f = a.ex.getTrackFormat(i);
                boolean v = isMime(f, "video/"), au = isMime(f, "audio/");
                if (v && !audioOnly && !haveVideo) { a.map.put(i, mm.addTrack(f)); haveVideo = true; }
                else if (au && !haveAudio && (b == null || audioOnly && audio == null)) { a.map.put(i, mm.addTrack(f)); haveAudio = true; }
                if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) maxSize = Math.max(maxSize, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
            }
            if (b != null) {
                for (int i = 0; i < b.ex.getTrackCount() && !haveAudio; i++) {
                    MediaFormat f = b.ex.getTrackFormat(i);
                    if (isMime(f, "audio/")) { b.map.put(i, mm.addTrack(f)); haveAudio = true; }
                    if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) maxSize = Math.max(maxSize, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
                }
            }
            if (!haveVideo && !haveAudio) throw new IOException("No audio or video track the phone can read");
            for (Src s : srcs) for (int t : s.map.keySet()) s.ex.selectTrack(t);

            mm.start();
            started = true;
            ByteBuffer buf = ByteBuffer.allocateDirect(maxSize);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            // Interleave by timestamp: always write the sample that comes first.
            while (true) {
                Src next = null;
                long best = Long.MAX_VALUE;
                for (Src s : srcs) {
                    if (s.map.isEmpty()) continue;
                    long t = s.ex.getSampleTime();
                    if (t >= 0 && t < best) { best = t; next = s; }
                }
                if (next == null) break;
                buf.clear();
                int size = next.ex.readSampleData(buf, 0);
                if (size < 0) { next.map.clear(); continue; }
                Integer dst = next.map.get(next.ex.getSampleTrackIndex());
                if (dst != null) {
                    info.set(0, size, next.ex.getSampleTime(), (next.ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                    mm.writeSampleData(dst, buf, info);
                }
                if (!next.ex.advance()) next.map.clear();
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Muxing failed: " + e.getMessage());
        } finally {
            for (Src s : srcs) try { s.ex.release(); } catch (Exception ignored) {}
            if (mm != null) {
                try { if (started) mm.stop(); } catch (Exception ignored) {}
                try { mm.release(); } catch (Exception ignored) {}
            }
        }
    }
}
