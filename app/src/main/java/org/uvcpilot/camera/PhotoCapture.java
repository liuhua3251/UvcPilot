package org.uvcpilot.camera;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Size;
import com.herohan.uvcapp.ICameraHelper;
import com.herohan.uvcapp.IImageCapture;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.concurrent.atomic.AtomicBoolean;

/** Capture a fresh UVC still frame to cache and atomically publish a verified JPEG to MediaStore. */
final class PhotoCapture {
    private static final Uri IMAGES = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    static final String DIR = VideoStore.DIR;
    private static final int TAIL_SCAN_LIMIT = 4096;

    interface Callback {
        void done(boolean ok);
    }

    private PhotoCapture() {}

    private static void deliver(AtomicBoolean once, Callback callback, boolean ok) {
        if (callback == null || !once.compareAndSet(false, true)) return;
        Looper main = Looper.getMainLooper();
        if (main == null || Looper.myLooper() == main) callback.done(ok);
        else new Handler(main).post(() -> callback.done(ok));
    }

    static void take(ICameraHelper camera, File target, Callback callback) {
        AtomicBoolean once = new AtomicBoolean(false);
        if (camera == null || target == null) {
            deliver(once, callback, false);
            return;
        }
        File parent = target.getAbsoluteFile().getParentFile();
        if ((parent != null && !parent.exists() && !parent.mkdirs()) ||
                (target.exists() && (!target.isFile() || !target.delete()))) {
            deliver(once, callback, false);
            return;
        }
        IImageCapture.OutputFileOptions options =
                new IImageCapture.OutputFileOptions.Builder(target).build();
        try {
            camera.takePicture(options, new IImageCapture.OnImageCaptureCallback() {
                @Override public void onImageSaved(IImageCapture.OutputFileResults results) {
                    boolean ok = target.isFile() && target.length() > 0;
                    if (!ok) target.delete();
                    deliver(once, callback, ok);
                }

                @Override public void onError(int code, String message, Throwable cause) {
                    target.delete();
                    deliver(once, callback, false);
                }
            });
        } catch (RuntimeException e) {
            target.delete();
            deliver(once, callback, false);
        }
    }

    private static long check(File file) throws IOException {
        if (file == null || !file.isFile()) throw new IOException("Missing image file");
        long length = file.length();
        if (length < 4) throw new IOException("Image file too small");
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            if (raf.readUnsignedByte() != 0xFF || raf.readUnsignedByte() != 0xD8 ||
                    raf.readUnsignedByte() != 0xFF) {
                throw new IOException("Missing JPEG SOI marker");
            }
            int inspect = (int) Math.min(length, TAIL_SCAN_LIMIT);
            byte[] tail = new byte[inspect];
            raf.seek(length - inspect);
            raf.readFully(tail);
            int end = inspect - 1;
            while (end >= 2 && tail[end] == 0) end--;
            if (end < 1 || (tail[end - 1] & 0xFF) != 0xFF || (tail[end] & 0xFF) != 0xD9) {
                throw new IOException("Missing JPEG EOI marker");
            }
        }
        Bitmap bitmap = null;
        try {
            bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file), (decoder, info, src) -> {
                if (!"image/jpeg".equals(info.getMimeType())) {
                    throw new IllegalArgumentException("Unexpected MIME: " + info.getMimeType());
                }
                Size size = info.getSize();
                if (size == null || size.getWidth() <= 0 || size.getHeight() <= 0) {
                    throw new IllegalArgumentException("Invalid image size");
                }
                int max = Math.max(size.getWidth(), size.getHeight());
                if (max > 2048) decoder.setTargetSampleSize(1 + (max - 1) / 2048);
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            });
            if (bitmap == null || bitmap.getWidth() <= 0 || bitmap.getHeight() <= 0) {
                throw new IOException("Decoded JPEG empty");
            }
        } catch (RuntimeException e) {
            throw new IOException("Invalid JPEG content", e);
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
        return length;
    }

    static Uri publish(ContentResolver resolver, File file) throws IOException {
        if (resolver == null) throw new IOException("ContentResolver unavailable");
        long expected = check(file);
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, file.getName());
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, DIR);
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri uri;
        try {
            uri = resolver.insert(IMAGES, values);
        } catch (RuntimeException e) {
            throw new IOException("MediaStore insert failed", e);
        }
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
            if (copied != expected || file.length() != expected) throw new IOException("Short copy");
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (resolver.update(uri, values, null, null) != 1) throw new IOException("Publish failed");
            committed = true;
            return uri;
        } catch (RuntimeException e) {
            throw new IOException("MediaStore publish failed", e);
        } finally {
            if (!committed) {
                try { resolver.delete(uri, null, null); } catch (RuntimeException ignored) {}
            }
        }
    }
}
