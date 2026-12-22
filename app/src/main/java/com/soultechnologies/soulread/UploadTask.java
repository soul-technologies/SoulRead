package com.soultechnologies.soulread;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import com.soultechnologies.soulread.core.FsEntry;
import com.soultechnologies.soulread.core.NtfsWriter;
import com.soultechnologies.soulread.core.WritableFs;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Copies files from the phone onto the drive with conflict policy support,
 * free-space check, and clean cancellation handling.
 */
final class UploadTask {
    interface Listener {
        void onProgress(int done, int total, String name, long bytesDone, long bytesTotal);

        boolean isCancelled();
    }

    static final class Result {
        int files;
        int skipped;
        int verified;
        long bytes;
        List<String> written = new ArrayList<>();
    }

    private UploadTask() {
    }

    /** Total bytes of the picked files, for the size warning before a long upload. */
    static long totalBytes(ContentResolver resolver, List<Uri> uris) {
        long total = 0;
        for (Uri uri : uris) {
            long size = sizeOf(resolver, uri);
            if (size > 0) {
                total += size;
            }
        }
        return total;
    }

    static Result upload(ContentResolver resolver, WritableFs fs, FsEntry dir, List<Uri> uris,
                         File cacheDir, int conflictPolicy, boolean verify, Listener listener)
            throws IOException {
        Result result = new Result();
        long totalBytes = 0;
        final List<long[]> sizes = new ArrayList<>();
        final List<String> names = new ArrayList<>();
        final List<File> staged = new ArrayList<>();
        try {
            for (Uri uri : uris) {
                if (listener != null && listener.isCancelled()) {
                    throw new IOException("cancelled");
                }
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

            long free = fs.freeBytes();
            if (free > 0 && totalBytes > free) {
                throw new IOException("المساحة الفاضية على الهارد مش كفاية (" + Fmt.size(free)
                        + " فاضي، مطلوب " + Fmt.size(totalBytes) + ")");
            }

            Map<String, FsEntry> takenMap = new HashMap<>();
            for (FsEntry e : fs.list(dir)) {
                takenMap.put(e.name.toLowerCase(Locale.ROOT), e);
            }

            long bytesDone = 0;
            for (int i = 0; i < uris.size(); i++) {
                if (listener != null && listener.isCancelled()) {
                    throw new IOException("cancelled");
                }
                String origName = names.get(i);
                long size = sizes.get(i)[0];
                String lower = origName.toLowerCase(Locale.ROOT);
                FsEntry clash = takenMap.get(lower);
                String name = origName;
                if (clash != null) {
                    if (conflictPolicy == AppPrefs.CONFLICT_SKIP) {
                        result.skipped++;
                        bytesDone += size;
                        continue;
                    } else if (conflictPolicy == AppPrefs.CONFLICT_OVERWRITE && !clash.directory) {
                        fs.delete(dir, clash);
                        takenMap.remove(lower);
                    } else {
                        name = unique(origName, takenMap.keySet());
                    }
                }
                if (listener != null) {
                    listener.onProgress(i, uris.size(), name, bytesDone, totalBytes);
                }
                // Open source BEFORE creating destination entry
                InputStream in = staged.get(i) != null
                        ? new FileInputStream(staged.get(i))
                        : resolver.openInputStream(uris.get(i));
                if (in == null) {
                    throw new IOException("the phone would not open " + name);
                }
                OutputStream out = null;
                FsEntry created = null;
                boolean finished = false;
                java.security.MessageDigest written = null;
                try {
                    if (verify) {
                        written = java.security.MessageDigest.getInstance("SHA-256");
                    }
                } catch (java.security.NoSuchAlgorithmException e) {
                    throw new IOException("SHA-256 is not available on this phone");
                }
                NtfsWriter tx = fs instanceof NtfsWriter ? (NtfsWriter) fs : null;
                if (tx != null) {
                    tx.beginTransaction();
                }
                try {
                    created = fs.createFile(dir, name, size);
                    out = fs.openWrite(created);
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (listener != null && listener.isCancelled()) {
                            throw new IOException("cancelled");
                        }
                        out.write(buf, 0, n);
                        if (written != null) {
                            written.update(buf, 0, n);
                        }
                        bytesDone += n;
                        if (listener != null) {
                            listener.onProgress(i, uris.size(), name, bytesDone, totalBytes);
                        }
                    }
                    finished = true;
                } finally {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                    if (out != null) {
                        try {
                            out.close();
                        } catch (IOException ignored) {
                        }
                    }
                    if (!finished && created != null) {
                        try {
                            fs.delete(dir, created);
                        } catch (IOException ignored) {
                            // best effort cleanup of cancelled upload
                        }
                    }
                    if (tx != null) {
                        if (finished) {
                            tx.endTransaction();
                        } else {
                            tx.abortTransaction();
                        }
                    }
                }
                if (verify && created != null) {
                    // Read the file back off the drive and compare. A silent bad write is the one
                    // failure that only shows up when he needs the file, so it is caught here.
                    if (listener != null) {
                        listener.onProgress(i, uris.size(), "بتحقق من " + name, bytesDone, totalBytes);
                    }
                    boolean same;
                    try {
                        same = matches(fs, created, written);
                    } catch (IOException e) {
                        same = false;
                    }
                    if (!same) {
                        try {
                            fs.delete(dir, created);
                        } catch (IOException ignored) {
                            // the bad copy is reported either way
                        }
                        throw new IOException("الملف " + name + " مااتكتبش صح على الهارد (التحقق فشل)، واتشال");
                    }
                    result.verified++;
                }
                takenMap.put(name.toLowerCase(Locale.ROOT), created);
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

    private static boolean matches(WritableFs fs, FsEntry file, java.security.MessageDigest expected)
            throws IOException {
        if (expected == null) {
            return true;
        }
        java.security.MessageDigest actual;
        try {
            actual = java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            return false;
        }
        byte[] buf = new byte[64 * 1024];
        try (InputStream in = fs.open(file)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                actual.update(buf, 0, n);
            }
        }
        return java.util.Arrays.equals(expected.digest(), actual.digest());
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
        String out = name.replace('/', '-').replace('\\', '-').replace(':', '-').replace('\u0000', '-')
                .replace('*', '-').replace('?', '-').replace('"', '-')
                .replace('<', '-').replace('>', '-').replace('|', '-').trim();
        while (out.endsWith(".") && out.length() > 1) {
            out = out.substring(0, out.length() - 1).trim();
        }
        if (out.isEmpty() || out.equals(".") || out.equals("..")) {
            return "file";
        }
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
        try (OutputStream out = new FileOutputStream(temp)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
        return total;
    }

    private static String unique(String name, Set<String> taken) {
        if (!taken.contains(name.toLowerCase(Locale.ROOT))) {
            return name;
        }
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; i < 1000; i++) {
            String candidate = base + " (" + i + ")" + ext;
            if (!taken.contains(candidate.toLowerCase(Locale.ROOT))) {
                return candidate;
            }
        }
        return base + " (" + System.currentTimeMillis() + ")" + ext;
    }
}
