package com.soultechnologies.soulread;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * Serves a file on the drive to another app by content URI, with a read grant on the intent.
 *
 * Nothing is copied: the descriptor this hands back reads from the drive through DriveFd, so a
 * two-gigabyte video goes to an external player without filling the phone first.
 */
public final class DriveFiles extends ContentProvider {
    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode != null && mode.contains("w")) {
            throw new FileNotFoundException("read only");
        }
        DriveFd.Source source = DriveFd.sourceOf(uri);
        if (source == null) {
            throw new FileNotFoundException("that file is not open any more");
        }
        try {
            ParcelFileDescriptor fd = DriveFd.open(getContext(), source.fs, source.entry);
            if (fd == null) {
                throw new FileNotFoundException("this phone will not make a descriptor for it");
            }
            return fd;
        } catch (IOException e) {
            throw new FileNotFoundException(String.valueOf(e.getMessage()));
        }
    }

    @Override
    public String getType(Uri uri) {
        DriveFd.Source source = DriveFd.sourceOf(uri);
        if (source == null) {
            return null;
        }
        return Fmt.mimeOf(source.entry.name);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        DriveFd.Source source = DriveFd.sourceOf(uri);
        if (source == null) {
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
                values[i] = source.entry.name;
                i++;
            } else if (OpenableColumns.SIZE.equals(col)) {
                validCols[i] = OpenableColumns.SIZE;
                values[i] = source.entry.size;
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
