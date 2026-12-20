package com.soultechnologies.soulread;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * Hands a file from the app's own cache to another app (a PDF viewer, say) as a content URI.
 * Nothing outside this app can read the drive directly, so a document that needs a real file
 * gets one copy in a dedicated preview subdirectory, and only for as long as it is being opened.
 */
public final class CacheFiles extends ContentProvider {
    private static final String PREVIEW_DIR = "preview";

    static File previewDir(Context context) {
        File dir = new File(context.getCacheDir(), PREVIEW_DIR);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    static Uri uriFor(Context context, File file) {
        return new Uri.Builder()
                .scheme("content")
                .authority(context.getPackageName() + ".cache")
                .appendPath(file.getName())
                .build();
    }

    private File resolveFile(Uri uri) throws FileNotFoundException {
        Context context = getContext();
        if (context == null || uri == null) {
            throw new FileNotFoundException("no context");
        }
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty() || name.contains("/") || name.contains("\\")
                || name.contains("..") || name.indexOf('\u0000') >= 0) {
            throw new FileNotFoundException("bad name");
        }
        File dir = previewDir(context);
        File file = new File(dir, name);
        try {
            String dirPath = dir.getCanonicalPath() + File.separator;
            String filePath = file.getCanonicalPath();
            if (!filePath.startsWith(dirPath)) {
                throw new FileNotFoundException("bad path");
            }
        } catch (IOException e) {
            throw new FileNotFoundException("bad path");
        }
        return file;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(resolveFile(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        String name = uri == null ? null : uri.getLastPathSegment();
        return name == null ? null : Fmt.mimeOf(name);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        File file;
        try {
            file = resolveFile(uri);
        } catch (FileNotFoundException e) {
            return null;
        }
        if (!file.isFile()) {
            return null;
        }
        String[] cols = projection == null
                ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}
                : projection;
        String[] validCols = new String[cols.length];
        Object[] values = new Object[cols.length];
        int i = 0;
        for (String col : cols) {
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                validCols[i] = OpenableColumns.DISPLAY_NAME;
                values[i] = file.getName();
                i++;
            } else if (OpenableColumns.SIZE.equals(col)) {
                validCols[i] = OpenableColumns.SIZE;
                values[i] = file.length();
                i++;
            }
        }
        validCols = java.util.Arrays.copyOf(validCols, i);
        values = java.util.Arrays.copyOf(values, i);
        MatrixCursor cursor = new MatrixCursor(validCols, 1);
        cursor.addRow(values);
        return cursor;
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
