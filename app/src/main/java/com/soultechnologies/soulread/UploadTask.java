package com.soultechnologies.soulread;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import com.soultechnologies.soulread.core.FsEntry;
import com.soultechnologies.soulread.core.WritableFs;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Copies files from the phone onto the drive.
 *
 * The filesystems here need to know a file's size before its bytes go in, so a file whose
 * provider does not report a size is first staged in the app's cache, then written.
 */
final class UploadTask {
    interface Listener {
        void onProgress(int done, int total, String name, long bytesDone, long bytesTotal);

        boolean isCancelled();
    }

    static final class Result {
        int files;
        long bytes;
        List<String> written = new ArrayList<>();
    }

    private UploadTask() {
    }

    static Result upload(ContentResolver resolver, WritableFs fs, FsEntry dir, List<Uri> uris,
                         File cacheDir, Listener listener) throws IOException {
        Result result = new Result();
        long totalBytes = 0;
        final List<long[]> sizes = new ArrayList<>();
        final List<String> names = new ArrayList<>();
        final List<File> staged = new ArrayList<>();
        try {
            for (Uri uri : uris) {
                String name = displayName(resolver, uri);
                long size = sizeOf(resolver, uri);
                File temp = null;
                if (size < 0) {
                    temp = File.createTempFile("upload", ".tmp", cacheDir);
                    size = stage(resolver, uri, temp);
                }
                names.add(name);
                sizes.add(new long[]{size});
                staged.add(temp);
                totalBytes += size;
            }

            Set<String> taken = new HashSet<>();
            for (FsEntry e : fs.list(dir)) {
                taken.add(e.name.toLowerCase());
            }

            long bytesDone = 0;
            for (int i = 0; i < uris.size(); i++) {
                if (listener != null && listener.isCancelled()) {
                    throw new IOException("cancelled");
                }
                String name = unique(names.get(i), taken);
                taken.add(name.toLowerCase());
                long size = sizes.get(i)[0];
                if (listener != null) {
                    listener.onProgress(i, uris.size(), name, bytesDone, totalBytes);
                }
                FsEntry file = fs.createFile(dir, name, size);
                OutputStream out = fs.openWrite(file);
                InputStream in = staged.get(i) != null
                        ? new FileInputStream(staged.get(i))
                        : resolver.openInputStream(uris.get(i));
                if (in == null) {
                    throw new IOException("the phone would not open " + name);
                }
                try {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        bytesDone += n;
                        if (listener != null) {
                            listener.onProgress(i, uris.size(), name, bytesDone, totalBytes);
                            if (listener.isCancelled()) {
                                throw new IOException("cancelled");
                            }
                        }
                    }
                } finally {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                        // the read is over either way
                    }
                    out.close();
                }
                result.files++;
                result.bytes += size;
                result.written.add(name);
            }
            return result;
        } finally {
            for (File f : staged) {
                if (f != null) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
    }

    private static String displayName(ContentResolver resolver, Uri uri) {
        Cursor c = null;
        try {
            c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null && !name.trim().isEmpty()) {
                    return clean(name);
                }
            }
        } catch (RuntimeException ignored) {
            // fall through to the path
        } finally {
            if (c != null) {
                c.close();
            }
        }
        String last = uri.getLastPathSegment();
        if (last == null || last.trim().isEmpty()) {
            return "file";
        }
        int slash = last.lastIndexOf('/');
        return clean(slash >= 0 ? last.substring(slash + 1) : last);
    }

    private static String clean(String name) {
        String out = name.replace('/', '-').replace('\\', '-').replace(':', '-').replace('\u0000', '-');
        if (out.length() > 200) {
            out = out.substring(0, 200);
        }
        return out;
    }

    private static long sizeOf(ContentResolver resolver, Uri uri) {
        Cursor c = null;
        try {
            c = resolver.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null);
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                return c.getLong(0);
            }
        } catch (RuntimeException ignored) {
            // the provider does not answer; stage it instead
        } finally {
            if (c != null) {
                c.close();
            }
        }
        return -1;
    }

    private static long stage(ContentResolver resolver, Uri uri, File temp) throws IOException {
        InputStream in = resolver.openInputStream(uri);
        if (in == null) {
            throw new IOException("the phone would not open the file");
        }
        long total = 0;
        try {
            OutputStream out = new FileOutputStream(temp);
            try {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    total += n;
                }
            } finally {
                out.close();
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // done reading
            }
        }
        return total;
    }

    private static String unique(String name, Set<String> taken) {
        if (!taken.contains(name.toLowerCase())) {
            return name;
        }
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; i < 1000; i++) {
            String candidate = base + " (" + i + ")" + ext;
            if (!taken.contains(candidate.toLowerCase())) {
                return candidate;
            }
        }
        return base + " (" + System.currentTimeMillis() + ")" + ext;
    }
}
