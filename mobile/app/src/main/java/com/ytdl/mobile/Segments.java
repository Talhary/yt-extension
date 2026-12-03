package com.ytdl.mobile;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Downloads the segments of a stream, in parallel but written in order, into one file. */
final class Segments {
    private Segments() {}

    interface Progress { void add(double fraction); }

    /** One thing to fetch: a URL, plus the AES key if it is encrypted. */
    static final class Item {
        final String url;
        final Hls.Key key;
        final long seq;
        Item(String url, Hls.Key key, long seq) { this.url = url; this.key = key; this.seq = seq; }
    }

    static List<Item> plain(List<String> urls) {
        List<Item> out = new ArrayList<>();
        for (String u : urls) out.add(new Item(u, null, 0));
        return out;
    }

    private static byte[] ivBytes(String iv, long seq) {
        byte[] out = new byte[16];
        if (iv != null) {
            String hex = iv.replaceFirst("^0[xX]", "");
            while (hex.length() < 32) hex = "0" + hex;
            for (int i = 0; i < 16; i++) out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        } else {
            for (int i = 0; i < 8; i++) out[15 - i] = (byte) (seq >>> (8 * i)); // default IV: the segment's sequence number
        }
        return out;
    }

    /**
     * Fetches every item (several at a time, in order) and appends it to `out`.
     * manifestUrl: for the "carry the manifest's query" retry.
     */
    static void download(List<Item> items, Http.Ctx ctx, Http.Cancel cancel, String manifestUrl, File out, Progress progress)
            throws IOException {
        final int n = items.size();
        boolean encrypted = false;
        for (Item it : items) if (it.key != null) encrypted = true;
        final boolean trim = !encrypted; // ciphertext has to be decrypted before the junk in front can be found
        final Map<String, byte[]> keys = new HashMap<>();
        final int ahead = 8;
        ExecutorService pool = Executors.newFixedThreadPool(ahead);
        try (OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 256 * 1024)) {
            @SuppressWarnings("unchecked") Future<byte[]>[] f = new Future[n];
            int next = 0;
            for (int i = 0; i < n; i++) {
                while (next < n && next < i + ahead) {
                    final Item it = items.get(next);
                    f[next] = pool.submit(() -> Http.segment(it.url, ctx, cancel, manifestUrl, trim));
                    next++;
                }
                byte[] d;
                try { d = f[i].get(); }
                catch (ExecutionException e) {
                    Throwable c = e.getCause();
                    throw c instanceof IOException ? (IOException) c : new IOException(String.valueOf(c));
                } catch (InterruptedException e) { throw new IOException("Cancelled"); }
                f[i] = null;
                Item it = items.get(i);
                if (it.key != null) d = decrypt(d, it, ctx, cancel, keys);
                os.write(d);
                progress.add(1.0 / n);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static byte[] decrypt(byte[] data, Item it, Http.Ctx ctx, Http.Cancel cancel, Map<String, byte[]> keys) throws IOException {
        try {
            byte[] k;
            synchronized (keys) {
                k = keys.get(it.key.uri);
                if (k == null) { k = Http.get(it.key.uri, ctx, cancel, false); keys.put(it.key.uri, k); }
            }
            int len = data.length - (data.length % 16);
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(k, "AES"), new IvParameterSpec(ivBytes(it.key.iv, it.seq)));
            byte[] plain;
            try { plain = c.doFinal(data, 0, len); }
            catch (javax.crypto.BadPaddingException e) { // last block of a stream without padding
                Cipher c2 = Cipher.getInstance("AES/CBC/NoPadding");
                c2.init(Cipher.DECRYPT_MODE, new SecretKeySpec(k, "AES"), new IvParameterSpec(ivBytes(it.key.iv, it.seq)));
                plain = c2.doFinal(data, 0, len);
            }
            return Util.trimToMedia(plain);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Decryption failed: " + e.getMessage());
        }
    }
}
