package com.qqcache.cleaner;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;

/** Minimal read-only ContentProvider to hand off staged preview MP4 to system video players (HEVC/H.265 support). */
public final class VideoProvider extends ContentProvider {
    static final String AUTHORITY = "com.qqcache.cleaner.video";

    @Override public boolean onCreate() { return true; }

    @Override public String getType(Uri uri) { return "video/mp4"; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = CacheScanner.previewVideoFile(getContext());
        if (f == null || !f.isFile()) throw new FileNotFoundException("preview video not ready");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] proj, String sel, String[] selArgs, String sort) {
        File f = CacheScanner.previewVideoFile(getContext());
        String[] cols = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor mc = new MatrixCursor(cols);
        mc.addRow(new Object[]{"qq_preview.mp4", f != null && f.isFile() ? f.length() : 0L});
        return mc;
    }

    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
