package com.rideledger;

import android.content.ContentResolver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/** The full image and a small square thumbnail, both sized for storage in SQLite. */
final class ReceiptImage {
    // Drafts, SQLite blobs and receipt-v1 frames share this limit, independent of source size.
    static final int MAX_BYTES = 1_000_000;
    private static final long LARGE_ORIGINAL = 32L * 1024 * 1024;
    private static final int MAX_SIDE = 2800, THUMB_SIDE = 108;
    private static final int LARGE_PIXELS = 2048 * 2048, RETRY_PIXELS = 1024 * 1024;
    final byte[] photo, thumb;
    final String digest;

    private ReceiptImage(byte[] photo, byte[] thumb) {
        this.photo = photo;
        this.thumb = thumb;
        digest = hash(photo);
    }

    static byte[] importPhoto(ContentResolver resolver, Uri uri) throws IOException {
        // A cloud provider may omit SIZE. Never buffer the original merely to measure it.
        long size = -1;
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (column >= 0 && !cursor.isNull(column)) size = cursor.getLong(column);
            }
        } catch (RuntimeException unavailable) { /* Reading the photo can still succeed. */ }
        try {
            return importPhoto(resolver, uri, pixelBudget(size));
        } catch (OutOfMemoryError lowMemory) {
            try { return importPhoto(resolver, uri, RETRY_PIXELS); }
            catch (OutOfMemoryError exhausted) { throw new IOException("照片读取失败", exhausted); }
        }
    }

    private static int pixelBudget(long size) {
        int pixels = size <= 0 || size > LARGE_ORIGINAL ? LARGE_PIXELS : MAX_SIDE * MAX_SIDE;
        // Leave room for the UI, EXIF rotation, and a second bitmap during scaling.
        return (int) Math.min(pixels, Runtime.getRuntime().maxMemory() / 16);
    }

    private static double scale(int width, int height, int pixels) {
        double byArea = Math.sqrt(pixels / ((double) width * height));
        return Math.min(1, Math.min(byArea, (double) MAX_SIDE / Math.max(width, height)));
    }

    private static byte[] importPhoto(ContentResolver resolver, Uri uri, int pixels) throws IOException {
        Bitmap bitmap = Build.VERSION.SDK_INT >= 28
                ? ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri), (decoder, info, source) -> {
                    int width = info.getSize().getWidth(), height = info.getSize().getHeight();
                    double factor = scale(width, height, pixels);
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
                    if (factor < 1)
                        decoder.setTargetSize(Math.max(1, (int) (width * factor)),
                                Math.max(1, (int) (height * factor)));
                })
                : decodeLegacy(resolver, uri, pixels);
        if (bitmap == null) throw new IOException("照片读取失败");
        try { return compress(bitmap); }
        finally { bitmap.recycle(); }
    }

    static byte[] importBitmap(Bitmap bitmap) throws IOException {
        try {
            double factor = scale(bitmap.getWidth(), bitmap.getHeight(), pixelBudget(bitmap.getAllocationByteCount()));
            if (factor == 1) return compress(bitmap);
            Bitmap scaled = Bitmap.createScaledBitmap(bitmap, Math.max(1, (int) (bitmap.getWidth() * factor)),
                    Math.max(1, (int) (bitmap.getHeight() * factor)), true);
            try { return compress(scaled); }
            finally { if (scaled != bitmap) scaled.recycle(); }
        } catch (OutOfMemoryError exhausted) { throw new IOException("照片读取失败", exhausted); }
    }

    private static byte[] compress(Bitmap bitmap) throws IOException {
        PhotoBuffer out = new PhotoBuffer();
        if (out.fits(bitmap, 87) || out.fits(bitmap, 72)) return out.photo();
        // Keep text legible: scale from the decoded original, never from a prior JPEG.
        int width = bitmap.getWidth(), height = bitmap.getHeight();
        while (width > 1 || height > 1) {
            double factor = Math.min(0.9, Math.sqrt(0.90 * MAX_BYTES / out.size));
            width = Math.max(1, (int) (width * factor));
            height = Math.max(1, (int) (height * factor));
            Bitmap scaled = Bitmap.createScaledBitmap(bitmap, width, height, true);
            try { if (out.fits(scaled, 75)) return out.photo(); }
            finally { if (scaled != bitmap) scaled.recycle(); }
        }
        throw new IOException("照片保存失败");
    }

    // Count excess encoder output without allocating several oversized temporary JPEGs.
    private static final class PhotoBuffer extends OutputStream {
        private final byte[] bytes = new byte[MAX_BYTES];
        private int size;

        @Override public void write(int value) {
            if (size < bytes.length) bytes[size] = (byte) value;
            size++;
        }

        @Override public void write(byte[] source, int offset, int count) {
            if (size + count <= bytes.length) System.arraycopy(source, offset, bytes, size, count);
            size += count;
        }

        boolean fits(Bitmap source, int quality) throws IOException {
            size = 0;
            if (!source.compress(Bitmap.CompressFormat.JPEG, quality, this)) throw new IOException("照片保存失败");
            return size <= bytes.length;
        }

        byte[] photo() { return Arrays.copyOf(bytes, size); }
    }

    private static Bitmap decodeLegacy(ContentResolver resolver, Uri uri, int pixels) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream stream = resolver.openInputStream(uri)) {
            BitmapFactory.decodeStream(stream, null, options);
        }
        if (options.outWidth <= 0 || options.outHeight <= 0) throw new IOException("照片读取失败");
        options.inSampleSize = 1;
        double factor = scale(options.outWidth, options.outHeight, pixels);
        while (1d / options.inSampleSize > factor)
            options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        Bitmap bitmap;
        try (InputStream stream = resolver.openInputStream(uri)) {
            bitmap = BitmapFactory.decodeStream(stream, null, options);
        }
        if (bitmap == null) return null;
        try (InputStream stream = resolver.openInputStream(uri)) {
            if (stream == null) return bitmap;
            ExifInterface exif = new ExifInterface(stream);
            int orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            Matrix transform = new Matrix();
            switch (orientation) {
                case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: transform.setScale(-1, 1); break;
                case ExifInterface.ORIENTATION_FLIP_VERTICAL: transform.setScale(1, -1); break;
                case ExifInterface.ORIENTATION_ROTATE_90: transform.setRotate(90); break;
                case ExifInterface.ORIENTATION_ROTATE_180: transform.setRotate(180); break;
                case ExifInterface.ORIENTATION_ROTATE_270: transform.setRotate(270); break;
                case ExifInterface.ORIENTATION_TRANSPOSE: transform.setRotate(90); transform.postScale(-1, 1); break;
                case ExifInterface.ORIENTATION_TRANSVERSE: transform.setRotate(270); transform.postScale(-1, 1); break;
                default: return bitmap;
            }
            Bitmap corrected = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), transform, true);
            if (corrected != bitmap) bitmap.recycle();
            return corrected;
        } catch (IOException noOrientation) {
            return bitmap;
        }
    }

    static ReceiptImage fromJpeg(byte[] photo) throws IOException {
        if (photo == null || photo.length == 0 || photo.length > MAX_BYTES)
            throw new IOException("照片尺寸无效");
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(photo, 0, photo.length, options);
        if (!"image/jpeg".equals(options.outMimeType) || options.outWidth <= 0 || options.outHeight <= 0 ||
                Math.max(options.outWidth, options.outHeight) > MAX_SIDE)
            throw new IOException("照片格式无效");
        options.inSampleSize = 1;
        while (Math.min(options.outWidth, options.outHeight) / options.inSampleSize >= THUMB_SIDE * 2 &&
                Math.max(options.outWidth, options.outHeight) / options.inSampleSize > THUMB_SIDE * 2)
            options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        Bitmap preview = BitmapFactory.decodeByteArray(photo, 0, photo.length, options);
        if (preview == null) throw new IOException("缩略图生成失败");
        // Crop before scaling. Very long receipts must not allocate a full-length enlarged strip.
        Bitmap thumb = Bitmap.createBitmap(THUMB_SIDE, THUMB_SIDE, Bitmap.Config.ARGB_8888);
        try {
            int side = Math.min(preview.getWidth(), preview.getHeight());
            int x = (preview.getWidth() - side) / 2, y = (preview.getHeight() - side) / 2;
            new Canvas(thumb).drawBitmap(preview, new Rect(x, y, x + side, y + side),
                    new Rect(0, 0, THUMB_SIDE, THUMB_SIDE), new Paint(Paint.FILTER_BITMAP_FLAG));
            return new ReceiptImage(photo, jpeg(thumb, 80));
        }
        finally {
            thumb.recycle();
            preview.recycle();
        }
    }

    static String hash(byte[] photo) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(photo);
            char[] hex = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                hex[i * 2] = Character.forDigit((digest[i] >>> 4) & 15, 16);
                hex[i * 2 + 1] = Character.forDigit(digest[i] & 15, 16);
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException unavailable) { throw new AssertionError(unavailable); }
    }

    private static byte[] jpeg(Bitmap bitmap, int quality) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, buffer))
            throw new IOException("照片保存失败");
        return buffer.toByteArray();
    }
}
