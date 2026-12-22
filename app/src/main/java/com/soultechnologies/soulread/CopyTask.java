package com.soultechnologies.soulread;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import com.soultechnologies.soulread.core.Fs;
import com.soultechnologies.soulread.core.NtfsWriter;
import com.soultechnologies.soulread.core.FsEntry;
import com.soultechnologies.soulread.core.WritableFs;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Copies files from the drive to the phone, extracts ZIP archives safely,
 * and copies entries between two partitions on the same drive.
 */
final class CopyTask {
    interface Listener {
        void onProgress(int filesDone, int filesTotal, String current, long bytesDone, long bytesTotal);

        boolean isCancelled();
    }

    static final class Result {
        int files;
        int skipped;
        int verified;
        long bytes;
        String where = "";
    }

    private CopyTask() {
    }

    static Result copy(Context context, Fs fs, FsEntry entry, String volumeName,
                       String parentPath, Listener listener) throws IOException {
        return copy(context, fs, Collections.singletonList(entry), volumeName, parentPath,
                AppPrefs.CONFLICT_RENAME, false, listener);
    }

    static Result copy(Context context, Fs fs, List<FsEntry> entries, String volumeName,
                       String parentPath, int conflictPolicy, boolean verifyChecksum,
                       Listener listener) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        List<FsEntry> files = new ArrayList<>();
        List<String> relativeDirs = new ArrayList<>();
        for (FsEntry e : entries) {
            collect(fs, e, "", files, relativeDirs);
        }
        long totalBytes = 0;
        for (FsEntry f : files) {
            if (f.size > 0) {
                totalBytes += f.size;
            }
        }
        Result result = new Result();
        result.where = "Download/SoulRead/" + safeSegment(volumeName);
        boolean usedFallback = false;
        int done = 0;
        long bytesDone = 0;
        for (int i = 0; i < files.size(); i++) {
            if (listener != null && listener.isCancelled()) {
                throw new IOException("cancelled");
            }
            FsEntry f = files.get(i);
            String rel = relativeDirs.get(i);
            String dir = join("Download/SoulRead", safeSegment(volumeName), parentPath, rel);
            if (listener != null) {
                listener.onProgress(done, files.size(), f.name, bytesDone, totalBytes);
            }
            long[] written = new long[1];
            boolean[] fallback = new boolean[1];
            boolean[] skipped = new boolean[1];
            boolean[] okVerify = new boolean[1];
            writeFileUri(context, resolver, fs, f, dir, files.size(), done,
                    bytesDone, totalBytes, conflictPolicy, verifyChecksum,
                    listener, written, fallback, skipped, okVerify);
            bytesDone += written[0];
            if (fallback[0]) {
                usedFallback = true;
            }
            if (skipped[0]) {
                result.skipped++;
            } else {
                done++;
                result.files = done;
                if (okVerify[0]) {
                    result.verified++;
                }
            }
            result.bytes = bytesDone;
            if (listener != null) {
                listener.onProgress(done + result.skipped, files.size(), f.name, bytesDone, totalBytes);
            }
        }
        if (usedFallback) {
            File ext = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (ext != null) {
                result.where = ext.getName() + "/SoulRead/" + safeSegment(volumeName);
            }
        }
        return result;
    }

    /** Copies files/folders between two partitions on the same drive. */
    static Result copyToVolume(Fs srcFs, List<FsEntry> entries, WritableFs dstFs,
                               FsEntry dstRootDir, int conflictPolicy, Listener listener) throws IOException {
        Result result = new Result();
        List<FsEntry> allFiles = new ArrayList<>();
        List<String> allPaths = new ArrayList<>();
        for (FsEntry e : entries) {
            collect(srcFs, e, "", allFiles, allPaths);
        }
        long totalBytes = 0;
        for (FsEntry f : allFiles) {
            if (f.size > 0) totalBytes += f.size;
        }
        long free = dstFs.freeBytes();
        if (free > 0 && totalBytes > free) {
            throw new IOException("المساحة الفاضية في القسم الهدف غير كافية (" + Fmt.size(free)
                    + " فاضي، مطلوب " + Fmt.size(totalBytes) + ")");
        }
        Map<String, FsEntry> dirCache = new HashMap<>();
        dirCache.put("", dstRootDir);
        long bytesDone = 0;
        for (int i = 0; i < allFiles.size(); i++) {
            if (listener != null && listener.isCancelled()) {
                throw new IOException("cancelled");
            }
            FsEntry src = allFiles.get(i);
            String relDir = allPaths.get(i);
            FsEntry targetDir = ensureDstDir(dstFs, dstRootDir, relDir, dirCache);
            List<FsEntry> existing = dstFs.list(targetDir);
            Map<String, FsEntry> byLower = new HashMap<>();
            for (FsEntry ex : existing) {
                byLower.put(ex.name.toLowerCase(Locale.ROOT), ex);
            }
            String targetName = safeSegment(src.name);
            FsEntry clash = byLower.get(targetName.toLowerCase(Locale.ROOT));
            if (clash != null) {
                if (conflictPolicy == AppPrefs.CONFLICT_SKIP) {
                    result.skipped++;
                    bytesDone += Math.max(0, src.size);
                    continue;
                } else if (conflictPolicy == AppPrefs.CONFLICT_OVERWRITE && !clash.directory) {
                    dstFs.delete(targetDir, clash);
                } else {
                    targetName = uniqueName(targetName, byLower.keySet());
                }
            }
            if (listener != null) {
                listener.onProgress(i, allFiles.size(), targetName, bytesDone, totalBytes);
            }
            FsEntry created = null;
            boolean finished = false;
            // creating the file and writing its bytes is one change to be able to take back
            NtfsWriter tx = dstFs instanceof NtfsWriter ? (NtfsWriter) dstFs : null;
            if (tx != null) {
                tx.beginTransaction();
            }
            try (InputStream in = srcFs.open(src)) {
                created = dstFs.createFile(targetDir, targetName, src.size);
                try (OutputStream out = dstFs.openWrite(created)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (listener != null && listener.isCancelled()) {
                            throw new IOException("cancelled");
                        }
                        out.write(buf, 0, n);
                        bytesDone += n;
                        if (listener != null) {
                            listener.onProgress(i, allFiles.size(), targetName, bytesDone, totalBytes);
                        }
                    }
                }
                finished = true;
                result.files++;
                result.bytes += src.size;
            } finally {
                if (!finished && created != null) {
                    try {
                        dstFs.delete(targetDir, created);
                    } catch (IOException ignored) {
                        // best effort cleanup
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
        }
        return result;
    }

    private static FsEntry ensureDstDir(WritableFs dstFs, FsEntry root, String relPath,
                                        Map<String, FsEntry> cache) throws IOException {
        if (relPath == null || relPath.isEmpty()) {
            return root;
        }
        if (cache.containsKey(relPath)) {
            return cache.get(relPath);
        }
        String[] parts = relPath.split("/");
        FsEntry cur = root;
        StringBuilder acc = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (acc.length() > 0) acc.append('/');
            acc.append(p);
            String key = acc.toString();
            if (cache.containsKey(key)) {
                cur = cache.get(key);
                continue;
            }
            FsEntry found = null;
            for (FsEntry e : dstFs.list(cur)) {
                if (e.directory && e.name.equalsIgnoreCase(p)) {
                    found = e;
                    break;
                }
            }
            if (found == null) {
                found = dstFs.createDirectory(cur, p);
            }
            cache.put(key, found);
            cur = found;
        }
        return cur;
    }

    /** Safely extracts a ZIP archive from the drive into Download/SoulRead/&lt;vol&gt;/&lt;zipName&gt;. */
    static Result extractZip(Context context, Fs fs, FsEntry zipEntry, String volumeName,
                             Listener listener) throws IOException {
        String baseFolder = zipEntry.name;
        int dot = baseFolder.lastIndexOf('.');
        if (dot > 0) baseFolder = baseFolder.substring(0, dot);
        baseFolder = safeSegment(baseFolder);
        String rootRel = join("Download/SoulRead", safeSegment(volumeName), baseFolder);
        Result result = new Result();
        result.where = rootRel;
        ContentResolver resolver = context.getContentResolver();
        int count = 0;
        long totalBytes = 0;
        try (InputStream raw = fs.open(zipEntry);
             ZipInputStream zis = new ZipInputStream(raw)) {
            ZipEntry ze;
            byte[] buf = new byte[64 * 1024];
            while ((ze = zis.getNextEntry()) != null) {
                if (listener != null && listener.isCancelled()) {
                    throw new IOException("cancelled");
                }
                if (ze.isDirectory()) {
                    zis.closeEntry();
                    continue;
                }
                String entryName = ze.getName().replace('\\', '/');
                if (entryName.startsWith("/") || entryName.contains("../") || entryName.equals("..")) {
                    // Zip Slip protection
                    zis.closeEntry();
                    continue;
                }
                String[] parts = entryName.split("/");
                if (parts.length == 0) {
                    zis.closeEntry();
                    continue;
                }
                String fileName = safeSegment(parts[parts.length - 1]);
                String subDir = "";
                for (int i = 0; i < parts.length - 1; i++) {
                    String seg = parts[i].trim();
                    if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) continue;
                    subDir = subDir.isEmpty() ? safeSegment(seg) : subDir + "/" + safeSegment(seg);
                }
                String targetDir = subDir.isEmpty() ? rootRel : rootRel + "/" + subDir;
                if (listener != null) {
                    listener.onProgress(count, 0, fileName, totalBytes, zipEntry.size);
                }
                Uri target = null;
                File diskFile = null;
                boolean fallback = false;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
                    values.put(MediaStore.MediaColumns.MIME_TYPE, Fmt.mimeOf(fileName));
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH, targetDir);
                    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    try {
                        target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    } catch (RuntimeException e) {
                        target = null;
                    }
                }
                boolean completed = false;
                try {
                    OutputStream out;
                    if (target != null) {
                        out = resolver.openOutputStream(target);
                        if (out == null) throw new IOException("cannot open output");
                    } else {
                        File dir = null;
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                            File pub = new File(Environment.getExternalStorageDirectory(), targetDir);
                            if (pub.exists() || pub.mkdirs() || pub.isDirectory()) {
                                if (pub.canWrite()) dir = pub;
                            }
                        }
                        if (dir == null) {
                            File ext = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                            File base = ext != null ? ext : context.getFilesDir();
                            dir = new File(base, targetDir);
                            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) {
                                throw new IOException("cannot create folder");
                            }
                            fallback = true;
                        }
                        diskFile = uniqueFile(dir, fileName);
                        out = new FileOutputStream(diskFile);
                    }
                    try {
                        int n;
                        while ((n = zis.read(buf)) > 0) {
                            if (listener != null && listener.isCancelled()) {
                                throw new IOException("cancelled");
                            }
                            out.write(buf, 0, n);
                            totalBytes += n;
                        }
                        out.flush();
                        completed = true;
                    } finally {
                        out.close();
                    }
                } finally {
                    if (!completed) {
                        if (target != null) {
                            try {
                                resolver.delete(target, null, null);
                            } catch (RuntimeException ignored) {
                            }
                        }
                        if (diskFile != null) {
                            //noinspection ResultOfMethodCallIgnored
                            diskFile.delete();
                        }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && target != null) {
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    resolver.update(target, done, null, null);
                } else if (diskFile != null && !fallback) {
                    MediaScannerConnection.scanFile(context,
                            new String[]{diskFile.getAbsolutePath()},
                            new String[]{Fmt.mimeOf(fileName)}, null);
                }
                count++;
                result.files = count;
                result.bytes = totalBytes;
                zis.closeEntry();
            }
        }
        return result;
    }

    private static void collect(Fs fs, FsEntry entry, String prefix, List<FsEntry> files, List<String> dirs)
            throws IOException {
        if (!entry.directory) {
            files.add(entry);
            dirs.add(prefix);
            return;
        }
        String safe = safeSegment(entry.name);
        String base = prefix.isEmpty() ? safe : prefix + "/" + safe;
        for (FsEntry child : fs.list(entry)) {
            collect(fs, child, base, files, dirs);
        }
    }

    private static Uri findMediaStoreFile(ContentResolver resolver, String relativeDir, String displayName) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return null;
        }
        String relWithSlash = relativeDir.endsWith("/") ? relativeDir : relativeDir + "/";
        Cursor c = null;
        try {
            c = resolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.MediaColumns._ID},
                    MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                    new String[]{relWithSlash, displayName},
                    null);
            if (c != null && c.moveToFirst()) {
                long id = c.getLong(0);
                return ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id);
            }
        } catch (RuntimeException ignored) {
            // fall back
        } finally {
            if (c != null) {
                c.close();
            }
        }
        return null;
    }

    private static long sizeOfUri(ContentResolver resolver, Uri uri) {
        try (android.os.ParcelFileDescriptor pfd = resolver.openFileDescriptor(uri, "r")) {
            if (pfd != null) {
                long n = pfd.getStatSize();
                if (n > 0) {
                    return n;
                }
            }
        } catch (Exception ignored) {
            // fall through: an unreadable row is treated as empty
        }
        return -1;
    }

    /** base (2).ext, base (3).ext ... until nothing in that folder has the name. */
    private static String uniqueName(ContentResolver resolver, String relativeDir, String name) {
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; i < 1000; i++) {
            String candidate = base + " (" + i + ")" + ext;
            if (findMediaStoreFile(resolver, relativeDir, candidate) == null) {
                return candidate;
            }
        }
        return base + " (" + System.currentTimeMillis() + ")" + ext;
    }

    /** Reads one file from a byte offset, so an interrupted copy can continue where it stopped. */
    private static InputStream streamFrom(Fs fs, FsEntry entry, long offset) throws IOException {
        if (offset <= 0) {
            return fs.open(entry);
        }
        final com.soultechnologies.soulread.core.RandomAccess ra = fs.randomAccess(entry);
        return new InputStream() {
            private long pos = offset;

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n <= 0 ? -1 : (one[0] & 0xFF);
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n = ra.readAt(pos, b, off, len);
                if (n > 0) {
                    pos += n;
                }
                return n <= 0 ? -1 : n;
            }

            @Override
            public void close() throws IOException {
                ra.close();
            }
        };
    }

    private static void feed(InputStream in, MessageDigest digest) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            digest.update(buf, 0, n);
        }
    }

    private static void writeFileUri(Context context, ContentResolver resolver, Fs fs, FsEntry entry,
                                     String relativeDir, int filesTotal, int filesDone,
                                     long bytesBefore, long bytesTotal, int conflictPolicy,
                                     boolean verifyChecksum, Listener listener,
                                     long[] outWritten, boolean[] outFallback,
                                     boolean[] outSkipped, boolean[] outVerified)
            throws IOException {
        String safeName = safeSegment(entry.name);
        String mime = Fmt.mimeOf(safeName);
        String resumeKey = relativeDir + "/" + safeName;
        Uri target = null;
        File diskFile = null;
        long resumeFrom = 0;
        boolean isMediaStore = false;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Uri existing = findMediaStoreFile(resolver, relativeDir, safeName);
            if (existing != null) {
                if (conflictPolicy == AppPrefs.CONFLICT_SKIP) {
                    outSkipped[0] = true;
                    return;
                } else if (conflictPolicy == AppPrefs.CONFLICT_OVERWRITE) {
                    try {
                        resolver.delete(existing, null, null);
                    } catch (RuntimeException ignored) {
                        // Scoped storage may forbid deleting files not owned by app
                    }
                } else {
                    safeName = uniqueName(resolver, relativeDir, safeName);
                }
            }
            String partName = safeName + ".srpart";
            Uri part = findMediaStoreFile(resolver, relativeDir, partName);
            if (part != null) {
                long onDisk = sizeOfUri(resolver, part);
                resumeFrom = Resume.usableFrom(context, resumeKey, entry.size, entry.modifiedMillis, onDisk);
                if (resumeFrom > 0) {
                    target = part;
                } else {
                    try {
                        resolver.delete(part, null, null);
                    } catch (RuntimeException ignored) {
                        // starting over anyway
                    }
                }
            }
            if (target == null) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, partName);
                values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir);
                values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                try {
                    target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                } catch (RuntimeException e) {
                    target = null;
                }
            }
            isMediaStore = target != null;
        } else {
            File dir = null;
            File publicDir = new File(Environment.getExternalStorageDirectory(), relativeDir);
            if (publicDir.exists() || publicDir.mkdirs() || publicDir.isDirectory()) {
                if (publicDir.canWrite()) {
                    dir = publicDir;
                }
            }
            if (dir == null) {
                File appExt = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                File base = appExt != null ? appExt : context.getFilesDir();
                dir = new File(base, relativeDir);
                if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) {
                    throw new IOException("could not create destination folder");
                }
                outFallback[0] = true;
            }
            File candidate = new File(dir, safeName);
            if (candidate.exists()) {
                if (conflictPolicy == AppPrefs.CONFLICT_SKIP) {
                    outSkipped[0] = true;
                    return;
                } else if (conflictPolicy == AppPrefs.CONFLICT_RENAME) {
                    candidate = uniqueFile(dir, safeName);
                    safeName = candidate.getName();
                }
            }
            File partFile = new File(dir, safeName + ".srpart");
            long onDisk = partFile.isFile() ? partFile.length() : 0;
            resumeFrom = Resume.usableFrom(context, resumeKey, entry.size, entry.modifiedMillis, onDisk);
            if (resumeFrom <= 0) {
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
            }
            diskFile = partFile;
        }

        MessageDigest srcDigest = null;
        if (verifyChecksum) {
            try {
                srcDigest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException ignored) {
                srcDigest = null;
            }
        }

        boolean completed = false;
        boolean wasCancel = false;
        long copied = resumeFrom;
        try {
            if (srcDigest != null && resumeFrom > 0) {
                // what is already in the partial file counts towards the whole-file checksum
                InputStream prior = null;
                try {
                    prior = isMediaStore ? resolver.openInputStream(target)
                            : new java.io.FileInputStream(diskFile);
                    if (prior != null) {
                        feed(prior, srcDigest);
                    }
                } finally {
                    if (prior != null) {
                        try {
                            prior.close();
                        } catch (IOException ignored) {
                        }
                    }
                }
            }
            InputStream rawIn = streamFrom(fs, entry, resumeFrom);
            InputStream in = srcDigest != null ? new DigestInputStream(rawIn, srcDigest) : rawIn;
            OutputStream out = null;
            if (isMediaStore) {
                try {
                    out = resumeFrom > 0
                            ? resolver.openOutputStream(target, "wa")
                            : resolver.openOutputStream(target);
                } catch (RuntimeException e) {
                    out = null;
                } catch (IOException e) {
                    out = null;
                }
                if (out == null) {
                    // this provider will not append: start the part again from zero
                    try {
                        resolver.delete(target, null, null);
                    } catch (RuntimeException ignored) {
                        // already gone
                    }
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, safeName + ".srpart");
                    values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir);
                    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (target == null) {
                        throw new IOException("could not open the destination");
                    }
                    in.close();
                    resumeFrom = 0;
                    copied = 0;
                    rawIn = streamFrom(fs, entry, 0);
                    srcDigest = null;
                    if (verifyChecksum) {
                        try {
                            srcDigest = MessageDigest.getInstance("SHA-256");
                        } catch (NoSuchAlgorithmException ignored) {
                            srcDigest = null;
                        }
                    }
                    in = srcDigest != null ? new DigestInputStream(rawIn, srcDigest) : rawIn;
                    out = resolver.openOutputStream(target);
                    if (out == null) {
                        throw new IOException("could not open the destination");
                    }
                }
            } else {
                out = new FileOutputStream(diskFile, resumeFrom > 0);
                target = Uri.fromFile(diskFile);
            }
            try {
                byte[] buf = new byte[128 * 1024];
                int n;
                long lastNotify = 0;
                while ((n = in.read(buf)) > 0) {
                    if (listener != null && listener.isCancelled()) {
                        throw new IOException("cancelled");
                    }
                    out.write(buf, 0, n);
                    copied += n;
                    if (listener != null && copied - lastNotify >= 256 * 1024) {
                        lastNotify = copied;
                        listener.onProgress(filesDone, filesTotal, entry.name, bytesBefore + copied, bytesTotal);
                    }
                }
                out.flush();
                outWritten[0] = copied;
                completed = true;
            } finally {
                out.close();
                in.close();
            }
        } catch (IOException e) {
            wasCancel = "cancelled".equals(e.getMessage());
            throw e;
        } finally {
            if (!completed) {
                if (wasCancel) {
                    // he stopped it on purpose: do not leave a part behind
                    Resume.clear(context, resumeKey);
                    if (isMediaStore && target != null) {
                        try {
                            resolver.delete(target, null, null);
                        } catch (RuntimeException ignored) {
                            // nothing to remove
                        }
                    } else if (diskFile != null) {
                        //noinspection ResultOfMethodCallIgnored
                        diskFile.delete();
                    }
                } else if (copied > 0 && copied < entry.size) {
                    // keep what landed so the next attempt continues from here
                    Resume.record(context, resumeKey, entry.size, entry.modifiedMillis, copied);
                }
            }
        }

        if (outSkipped[0]) {
            return;
        }

        // the part is complete: give it its real name and let the rest of the phone see it
        if (isMediaStore) {
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.DISPLAY_NAME, safeName);
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            try {
                resolver.update(target, done, null, null);
            } catch (RuntimeException ignored) {
                // the file is on disk either way; the name is cosmetic
            }
            Resume.clear(context, resumeKey);
        } else if (diskFile != null) {
            File finalFile = new File(diskFile.getParentFile(), safeName);
            if (diskFile.getName().endsWith(".srpart")) {
                if (finalFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    finalFile.delete();
                }
                if (!diskFile.renameTo(finalFile)) {
                    throw new IOException("could not give the copied file its name");
                }
                diskFile = finalFile;
            }
            Resume.clear(context, resumeKey);
            if (!outFallback[0]) {
                MediaScannerConnection.scanFile(context, new String[]{diskFile.getAbsolutePath()},
                        new String[]{mime}, null);
            }
        }

        if (srcDigest != null && target != null) {
            byte[] expected = srcDigest.digest();
            byte[] actual = null;
            try (InputStream check = "content".equals(target.getScheme())
                    ? resolver.openInputStream(target)
                    : new java.io.FileInputStream(diskFile)) {
                if (check != null) {
                    actual = DriveTools.sha256(check);
                }
            }
            if (actual != null && Arrays.equals(expected, actual)) {
                outVerified[0] = true;
            } else {
                throw new IOException("فشل التحقق من سلامة النسخ (Checksum) للملف: " + entry.name);
            }
        }
    }

    static String safeSegment(String name) {
        if (name == null) {
            return "file";
        }
        String s = name.replace('\\', '_').replace('/', '_').replace('\u0000', '_')
                .replace(':', '_').replace('*', '_').replace('?', '_')
                .replace('"', '_').replace('<', '_').replace('>', '_').replace('|', '_')
                .trim();
        while (s.endsWith(".") && s.length() > 1) {
            s = s.substring(0, s.length() - 1).trim();
        }
        if (s.isEmpty() || s.equals(".") || s.equals("..")) {
            return "file";
        }
        return s;
    }

    private static String uniqueName(String name, Set<String> takenLower) {
        if (!takenLower.contains(name.toLowerCase(Locale.ROOT))) {
            return name;
        }
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; i < 10000; i++) {
            String candidate = base + " (" + i + ")" + ext;
            if (!takenLower.contains(candidate.toLowerCase(Locale.ROOT))) {
                return candidate;
            }
        }
        return base + " (" + System.currentTimeMillis() + ")" + ext;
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
        return new File(dir, base + " (" + System.currentTimeMillis() + ")" + ext);
    }

    private static String join(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p == null || p.isEmpty()) {
                continue;
            }
            String[] segments = p.replace('\\', '/').split("/");
            for (String seg : segments) {
                if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append('/');
                }
                sb.append(safeSegment(seg));
            }
        }
        return sb.toString();
    }
}
