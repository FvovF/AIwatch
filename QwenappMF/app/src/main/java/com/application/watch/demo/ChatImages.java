package com.application.watch.demo;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import androidx.exifinterface.media.ExifInterface;
import android.net.Uri;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Работа с фото в чате: выбранное из галереи или снятое камерой изображение
 * приводится к компактному JPEG (длинная сторона ≤ MAX_DIM, поворот по EXIF,
 * качество JPEG_QUALITY) и сохраняется в filesDir/images/. В chats.json
 * хранится только путь; на часы файл не уходит — там остаётся текст «📷 Фото».
 */
public final class ChatImages {

    /** Длинная сторона сохранённого фото в пикселях — хватает для чтения текста с фото. */
    static final int MAX_DIM = 1280;
    /** Качество JPEG при сохранении. */
    private static final int JPEG_QUALITY = 80;
    /** Длинная сторона миниатюры в пузыре чата. */
    static final int THUMB_DIM = 640;
    /** Длинная сторона при просмотре фото во весь экран. */
    static final int VIEW_DIM = 1600;

    private ChatImages() {
    }

    /** Каталог хранения фото чата (создаётся при необходимости). */
    static File imagesDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "images");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    /** Скопировать выбранное из галереи изображение во временный файл кеша. */
    public static String copyToTemp(Context ctx, Uri uri) {
        InputStream in = null;
        OutputStream out = null;
        File tmp = null;
        try {
            tmp = new File(ctx.getCacheDir(), "pick_"
                    + System.currentTimeMillis() + "_" + SEQ.incrementAndGet());
            in = ctx.getContentResolver().openInputStream(uri);
            out = new FileOutputStream(tmp);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.close();
            in.close();
            return tmp.getAbsolutePath();
        } catch (Exception e) {
            try {
                if (in != null) in.close();
            } catch (Exception ignored) {
            }
            try {
                if (out != null) out.close();
            } catch (Exception ignored) {
            }
            if (tmp != null) tmp.delete();
            return null;
        }
    }

    /**
     * Привести изображение к компактному JPEG в filesDir/images: уменьшить
     * до MAX_DIM по длинной стороне, повернуть по EXIF (снимки камеры).
     * Возвращает путь к готовому файлу или null, если не прочиталось.
     */
    public static String normalize(Context ctx, String srcPath) {
        Bitmap b = decodeSampled(srcPath, MAX_DIM);
        if (b == null) return null;
        try {
            return saveBitmap(ctx, b);
        } finally {
            if (!b.isRecycled()) b.recycle();
        }
    }

    /** Счётчик для имён файлов: два фото за одну миллисекунду (мультивыбор
     * из галереи) не должны затирать друг друга одинаковым именем. */
    private static final java.util.concurrent.atomic.AtomicLong SEQ =
            new java.util.concurrent.atomic.AtomicLong();

    /** Сохранить готовый bitmap как JPEG в filesDir/images. null — не вышло. */
    public static String saveBitmap(Context ctx, Bitmap b) {
        if (b == null) return null;
        File tmp = null;
        try {
            File dir = imagesDir(ctx);
            File f = new File(dir, "img_" + System.currentTimeMillis()
                    + "_" + SEQ.incrementAndGet() + ".jpg");
            tmp = new File(dir, f.getName() + ".tmp");
            boolean compressed;
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                compressed = b.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out);
            }
            if (!compressed) {
                tmp.delete();
                return null;
            }
            if (!tmp.renameTo(f)) {
                tmp.delete();
                return null;
            }
            return f.getAbsolutePath();
        } catch (Throwable e) {
            if (tmp != null) tmp.delete();
            return null;
        }
    }

    /**
     * Декодировать изображение с уменьшением до maxDim по длинной стороне
     * (inSampleSize) и поворотом по EXIF. null — файл не читается.
     */
    public static Bitmap decodeSampled(String path, int maxDim) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            o.inSampleSize = sampleSize(o.outWidth, o.outHeight, maxDim);
            o.inJustDecodeBounds = false;
            Bitmap b = BitmapFactory.decodeFile(path, o);
            if (b == null) return null;
            b = rotateByExif(path, b);
            // после поворота длинная сторона могла снова стать больше лимита
            int big = Math.max(b.getWidth(), b.getHeight());
            if (big > maxDim) {
                float k = (float) maxDim / big;
                Bitmap s = Bitmap.createScaledBitmap(b,
                        Math.max(1, Math.round(b.getWidth() * k)),
                        Math.max(1, Math.round(b.getHeight() * k)), true);
                if (s != b) b.recycle();
                b = s;
            }
            return b;
        } catch (Throwable e) {
            return null;
        }
    }

    private static int sampleSize(int w, int h, int maxDim) {
        int s = 1;
        int big = Math.max(w, h);
        while (big / (s * 2) >= maxDim) s *= 2;
        return s;
    }

    /** Повернуть bitmap так, как записано в EXIF файла (снимки камеры). */
    private static Bitmap rotateByExif(String path, Bitmap b) {
        try {
            ExifInterface exif = new ExifInterface(path);
            int orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL);
            int deg = 0;
            if (orientation == ExifInterface.ORIENTATION_ROTATE_90) deg = 90;
            else if (orientation == ExifInterface.ORIENTATION_ROTATE_180) deg = 180;
            else if (orientation == ExifInterface.ORIENTATION_ROTATE_270) deg = 270;
            if (deg == 0) return b;
            Matrix m = new Matrix();
            m.postRotate(deg);
            Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
            if (r != b) b.recycle();
            return r;
        } catch (Throwable e) {
            return b; // не JPEG или без EXIF — оставляем как есть
        }
    }

    /** Base64 содержимого файла для data URI в запросе к ИИ. null — не читается. */
    public static String base64(String path) {
        try {
            File f = new File(path);
            if (!f.isFile() || f.length() <= 0 || f.length() > 4L * 1024L * 1024L) return null;
            byte[] buf = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n <= 0) break;
                off += n;
            }
            in.close();
            if (off <= 0) return null;
            return android.util.Base64.encodeToString(buf, 0, off, android.util.Base64.NO_WRAP);
        } catch (Throwable e) {
            return null;
        }
    }
}
