package com.soultechnologies.soulread;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import com.soultechnologies.soulread.core.Fs;
import com.soultechnologies.soulread.core.FsEntry;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Copies files from the drive to the phone.
 *
 * Files land in Download/SoulRead/&lt;volume&gt;/&lt;path&gt; through MediaStore, which needs
 * no storage permission on Android 10 and shows up in the Files app. If a device refuses
 * the MediaStore insert, the copy falls back to the app's own folder.
 */
final class CopyTask {
    interface Listener {
        void onProgress(int filesDone, int filesTotal, String current, long bytesDone, long bytesTotal);

        boolean isCancelled();
    }

    static final class Result {
        int files;
        long bytes;
        String where;
    }

    private CopyTask() {
    }

    static Result copy(ContentResolver resolver, Fs fs, FsEntry entry, String volumeName,
                       String parentPath, Listener listener) throws IOException {
        List<FsEntry> files = new ArrayList<>();
        List<String> relativeDirs = new ArrayList<>();
        collect(fs, entry, "", files, relativeDirs);
        long totalBytes = 0;
        for (FsEntry f : files) {
            totalBytes += f.size;
        }
        Result result = new Result();
        result.files = files.size();
        result.where = "Download/SoulRead/" + volumeName;
        int done = 0;
        long bytesDone = 0;
        for (int i = 0; i < files.size(); i++) {
            if (listener != null && listener.isCancelled()) {
                throw new IOException("cancelled");
            }
            FsEntry f = files.get(i);
            String rel = relativeDirs.get(i);
            String dir = join("Download/SoulRead", volumeName, parentPath, rel);
            if (listener != null) {
                listener.onProgress(done, files.size(), f.name, bytesDone, totalBytes);
            }
            bytesDone += writeFile(resolver, fs, f, dir);
            done++;
            if (listener != null) {
                listener.onProgress(done, files.size(), f.name, bytesDone, totalBytes);
            }
        }
        return result;
    }

    /** Copies one file and returns the content Uri it landed on, so the app can open it. */
    static Uri copyOne(ContentResolver resolver, Fs fs, FsEntry entry, String volumeName, String parentPath)
            throws IOException {
        String dir = join("Download/SoulRead", volumeName, parentPath);
        return writeFileUri(resolver, fs, entry, dir);
    }

    private static void collect(Fs fs, FsEntry entry, String prefix, List<FsEntry> files, List<String> dirs)
            throws IOException {
        if (!entry.directory) {
            files.add(entry);
            dirs.add(prefix);
            return;
        }
        String base = prefix.isEmpty() ? entry.name : prefix + "/" + entry.name;
        for (FsEntry child : fs.list(entry)) {
            collect(fs, child, base, files, dirs);
        }
    }

    private static long writeFile(ContentResolver resolver, Fs fs, FsEntry entry, String relativeDir)
            throws IOException {
        Uri uri = writeFileUri(resolver, fs, entry, relativeDir);
        return entry.size < 0 ? 0 : entry.size;
    }

    private static Uri writeFileUri(ContentResolver resolver, Fs fs, FsEntry entry, String relativeDir)
            throws IOException {
        String mime = Fmt.mimeOf(entry.name);
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, entry.name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        }
        Uri target = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            } catch (RuntimeException e) {
                target = null;
            }
        }
        try (InputStream in = fs.open(entry)) {
            OutputStream out;
            if (target != null) {
                out = resolver.openOutputStream(target);
                if (out == null) {
                    throw new IOException("could not open the destination");
                }
            } else {
                File dir = new File(Environment.getExternalStorageDirectory(), relativeDir);
                if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) {
                    dir = new File(fs2FallbackDir(), relativeDir);
                    dir.mkdirs();
                }
                File file = uniqueFile(dir, entry.name);
                out = new FileOutputStream(file);
                target = Uri.fromFile(file);
            }
            try {
                byte[] buf = new byte[128 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                out.flush();
            } finally {
                out.close();
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && target != null && "content".equals(target.getScheme())) {
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(target, done, null, null);
        }
        return target;
    }

    private static File fs2FallbackDir() {
        return new File(Environment.getExternalStorageDirectory(), "SoulRead");
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) {
            return f;
        }
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; i < 10000; i++) {
            File candidate = new File(dir, base + " (" + i + ")" + ext);
            if (!candidate.exists()) {
                return candidate;
            }
        }
        return f;
    }

    private static String join(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p == null || p.isEmpty()) {
                continue;
            }
            String cleaned = p.replace('\\', '/');
            while (cleaned.startsWith("/")) {
                cleaned = cleaned.substring(1);
            }
            while (cleaned.endsWith("/")) {
                cleaned = cleaned.substring(0, cleaned.length() - 1);
            }
            if (cleaned.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(cleaned);
        }
        return sb.toString();
    }
}
