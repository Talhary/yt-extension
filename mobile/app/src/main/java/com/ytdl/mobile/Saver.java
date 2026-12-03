package com.ytdl.mobile;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Saves a finished file into the phone's Downloads folder (Downloads/YT-Downloader). */
final class Saver {
    private Saver() {}

    static Uri save(Context ctx, File f, String displayName, String mime) throws IOException {
        ContentResolver r = ctx.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, displayName);
        v.put(MediaStore.Downloads.MIME_TYPE, mime);
        v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/YT-Downloader");
        v.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new IOException("Couldn't create the file in Downloads");
        try (InputStream in = new FileInputStream(f); OutputStream out = r.openOutputStream(uri)) {
            if (out == null) throw new IOException("Couldn't write to Downloads");
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (IOException e) {
            r.delete(uri, null, null);
            throw e;
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.Downloads.IS_PENDING, 0);
        r.update(uri, done, null, null);
        return uri;
    }
}
