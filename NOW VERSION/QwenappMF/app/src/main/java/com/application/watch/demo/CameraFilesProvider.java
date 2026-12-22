package com.application.watch.demo;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Минимальный ContentProvider для выдачи камере файла под снимок
 * (MediaStore.EXTRA_OUTPUT). Отдаёт только файлы в cacheDir/camera.
 */
public class CameraFilesProvider extends ContentProvider {

    static final String AUTHORITY = "com.application.watch.demo.camerafiles";

    @Override
    public boolean onCreate() {
        return true;
    }

    /** Каталог, в который ChatActivity кладёт файл под снимок камеры. */
    static File cameraDir(Context ctx) {
        File dir = new File(ctx.getCacheDir(), "camera");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File dir = cameraDir(getContext());
        File f = new File(dir, String.valueOf(uri.getLastPathSegment()));
        try {
            // только файлы внутри cacheDir/camera — путь из URI проверяем
            String root = dir.getCanonicalPath();
            String path = f.getCanonicalPath();
            if (!path.startsWith(root + File.separator)) {
                throw new FileNotFoundException("Выход за пределы каталога");
            }
        } catch (FileNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new FileNotFoundException("Недопустимый путь");
        }
        int m = ParcelFileDescriptor.MODE_READ_ONLY;
        if (mode != null && mode.indexOf('w') >= 0) {
            m = (mode.indexOf('r') >= 0 ? ParcelFileDescriptor.MODE_READ_WRITE
                    : ParcelFileDescriptor.MODE_WRITE_ONLY)
                    | ParcelFileDescriptor.MODE_CREATE
                    | ParcelFileDescriptor.MODE_TRUNCATE;
        }
        return ParcelFileDescriptor.open(f, m);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null; // камере достаточно открытия файла на запись
    }

    @Override
    public String getType(Uri uri) {
        return "image/jpeg";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
