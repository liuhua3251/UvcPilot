package org.uvcpilot.camera;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;

/** Keep pending output invisible until a complete, silent recording has been copied. */
final class VideoStore {
    private static final Uri MOVIES = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
    static final String DIR = "DCIM/UvcPilot/";

    private static void check(File file) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            if (extractor.getTrackCount() != 1) throw new IOException("Unexpected track count");
            MediaFormat format = extractor.getTrackFormat(0);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime == null || !mime.startsWith("video/") ||
                    !format.containsKey(MediaFormat.KEY_DURATION) ||
                    format.getLong(MediaFormat.KEY_DURATION) <= 0) {
                throw new IOException("No timed video");
            }
            extractor.selectTrack(0);
            if (extractor.getSampleSize() <= 0) throw new IOException("No video samples");
        } finally {
            extractor.release();
        }
    }

    static Uri publish(ContentResolver resolver, File file) throws IOException {
        check(file);
        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, file.getName());
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        values.put(MediaStore.Video.Media.RELATIVE_PATH, DIR);
        values.put(MediaStore.Video.Media.IS_PENDING, 1);
        Uri uri = resolver.insert(MOVIES, values);
        if (uri == null) throw new IOException("MediaStore unavailable");
        boolean committed = false;
        try {
            long copied = 0;
            try (FileInputStream in = new FileInputStream(file);
                 OutputStream out = resolver.openOutputStream(uri, "w")) {
                if (out == null) throw new IOException("Cannot open output");
                byte[] block = new byte[65536];
                for (int size; (size = in.read(block)) != -1; ) {
                    out.write(block, 0, size);
                    copied += size;
                }
                out.flush();
            }
            if (copied != file.length()) throw new IOException("Short copy");
            values.clear();
            values.put(MediaStore.Video.Media.IS_PENDING, 0);
            if (resolver.update(uri, values, null, null) != 1) throw new IOException("Publish failed");
            committed = true;
            return uri;
        } finally {
            if (!committed) resolver.delete(uri, null, null);
        }
    }
}
