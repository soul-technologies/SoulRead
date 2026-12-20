package com.soultechnologies.soulread;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Environment;
import android.os.StatFs;

import com.soultechnologies.soulread.core.BlockDevice;
import com.soultechnologies.soulread.core.Fs;
import com.soultechnologies.soulread.core.FsEntry;
import com.soultechnologies.soulread.core.WritableFs;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Drive analysis helpers: speed test, largest files, duplicate finder, SHA-256, battery & phone free space. */
final class DriveTools {
    interface ScanListener {
        void onProgress(String status);

        boolean isCancelled();
    }

    static final class FileItem {
        final FsEntry entry;
        final FsEntry parent;
        final String fullPath;

        FileItem(FsEntry entry, FsEntry parent, String fullPath) {
            this.entry = entry;
            this.parent = parent;
            this.fullPath = fullPath;
        }
    }

    static final class DuplicateGroup {
        final long sizeEach;
        final List<FileItem> items;

        DuplicateGroup(long sizeEach, List<FileItem> items) {
            this.sizeEach = sizeEach;
            this.items = items;
        }

        long wastedBytes() {
            return sizeEach * Math.max(0, items.size() - 1);
        }
    }

    static final class SpeedResult {
        double readMbps;
        double writeMbps; // -1 when not tested
        long readBytes;
        long writeBytes;
    }

    private DriveTools() {
    }

    static long phoneFreeBytes(Context ctx) {
        try {
            File target = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (target == null || !target.exists()) {
                target = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            }
            if (target == null) {
                target = ctx.getFilesDir();
            }
            StatFs stat = new StatFs(target.getAbsolutePath());
            return stat.getAvailableBytes();
        } catch (RuntimeException e) {
            return -1;
        }
    }

    static boolean isBatteryLow(Context ctx) {
        try {
            Intent intent = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (intent == null) return false;
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            if (charging || level < 0 || scale <= 0) return false;
            return (level * 100) / scale <= 15;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static int batteryPercent(Context ctx) {
        try {
            Intent intent = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (intent == null) return -1;
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            if (level < 0 || scale <= 0) return -1;
            return (level * 100) / scale;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    static byte[] sha256(InputStream in) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable");
        }
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            md.update(buf, 0, n);
        }
        return md.digest();
    }

    static String sha256Hex(InputStream in) throws IOException {
        byte[] d = sha256(in);
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte b : d) {
            sb.append(String.format(java.util.Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }

    static SpeedResult runSpeedTest(BlockDevice bd, WritableFs writer, boolean testWrite,
                                    ScanListener listener) throws IOException {
        SpeedResult r = new SpeedResult();
        r.writeMbps = -1;
        int bs = bd.blockSize();
        long maxBytes = Math.min(8L * 1024 * 1024, (bd.blockCount() * (long) bs) / 2);
        int chunk = Math.min(128 * 1024, Math.max(bs, (128 * 1024 / bs) * bs));
        int chunkBlocks = chunk / bs;
        if (maxBytes < chunk) {
            throw new IOException("مساحة الهارد صغيرة على اختبار السرعة.");
        }
        byte[] buf = new byte[chunk];
        if (listener != null) listener.onProgress("بقيس سرعة القراءة…");
        long t0 = System.nanoTime();
        long read = 0;
        long lba = 0;
        while (read < maxBytes) {
            if (listener != null && listener.isCancelled()) {
                throw new IOException("cancelled");
            }
            bd.read(lba, buf, 0, chunk);
            read += chunk;
            lba += chunkBlocks;
        }
        long dt = Math.max(1L, System.nanoTime() - t0);
        r.readBytes = read;
        r.readMbps = (read / (1024.0 * 1024.0)) / (dt / 1_000_000_000.0);

        if (testWrite && writer != null) {
            long writeSize = 2L * 1024 * 1024;
            long free = writer.freeBytes();
            if (free > 0 && free < writeSize * 2) {
                throw new IOException("المساحة الفاضية قليلة على اختبار الكتابة.");
            }
            String tempName = ".soulread_spd_" + (System.currentTimeMillis() % 100000) + ".tmp";
            if (listener != null) listener.onProgress("بقيس سرعة الكتابة…");
            byte[] wbuf = new byte[64 * 1024];
            Arrays.fill(wbuf, (byte) 0x5A);
            FsEntry tmp = null;
            try {
                long tw0 = System.nanoTime();
                tmp = writer.createFile(null, tempName, writeSize);
                try (OutputStream out = writer.openWrite(tmp)) {
                    long written = 0;
                    while (written < writeSize) {
                        if (listener != null && listener.isCancelled()) {
                            throw new IOException("cancelled");
                        }
                        int take = (int) Math.min(wbuf.length, writeSize - written);
                        out.write(wbuf, 0, take);
                        written += take;
                    }
                }
                bd.flush();
                long dtw = Math.max(1L, System.nanoTime() - tw0);
                r.writeBytes = writeSize;
                r.writeMbps = (writeSize / (1024.0 * 1024.0)) / (dtw / 1_000_000_000.0);
            } finally {
                if (tmp != null) {
                    try {
                        writer.delete(null, tmp);
                        bd.flush();
                    } catch (IOException ignored) {
                        // cleanup best effort
                    }
                }
            }
        }
        return r;
    }

    static List<FileItem> walkFiles(Fs fs, int maxFiles, ScanListener listener) throws IOException {
        List<FileItem> out = new ArrayList<>();
        ArrayDeque<Object[]> stack = new ArrayDeque<>();
        stack.push(new Object[]{null, ""});
        Set<Long> visitedDirs = new HashSet<>();
        int scanned = 0;
        while (!stack.isEmpty()) {
            if (listener != null && listener.isCancelled()) {
                throw new IOException("cancelled");
            }
            Object[] node = stack.pop();
            FsEntry dir = (FsEntry) node[0];
            String path = (String) node[1];
            if (dir != null && !visitedDirs.add(dir.id)) {
                continue;
            }
            List<FsEntry> children;
            try {
                children = fs.list(dir);
            } catch (IOException ignored) {
                continue;
            }
            for (FsEntry e : children) {
                String full = path.isEmpty() ? "/" + e.name : path + "/" + e.name;
                if (e.directory) {
                    stack.push(new Object[]{e, full});
                } else {
                    out.add(new FileItem(e, dir, full));
                    scanned++;
                    if (listener != null && scanned % 50 == 0) {
                        listener.onProgress("فحصت " + scanned + " ملف…");
                    }
                    if (scanned >= maxFiles) {
                        return out;
                    }
                }
            }
        }
        return out;
    }

    static List<FileItem> findLargestFiles(Fs fs, int limit, ScanListener listener) throws IOException {
        List<FileItem> all = walkFiles(fs, 8000, listener);
        Collections.sort(all, new Comparator<FileItem>() {
            @Override
            public int compare(FileItem a, FileItem b) {
                return Long.compare(b.entry.size, a.entry.size);
            }
        });
        return all.size() > limit ? new ArrayList<>(all.subList(0, limit)) : all;
    }

    static List<DuplicateGroup> findDuplicates(Fs fs, ScanListener listener) throws IOException {
        List<FileItem> all = walkFiles(fs, 5000, listener);
        Map<Long, List<FileItem>> bySize = new HashMap<>();
        for (FileItem item : all) {
            if (item.entry.size <= 0) continue;
            List<FileItem> list = bySize.get(item.entry.size);
            if (list == null) {
                list = new ArrayList<>();
                bySize.put(item.entry.size, list);
            }
            list.add(item);
        }
        List<DuplicateGroup> groups = new ArrayList<>();
        int hashed = 0;
        for (Map.Entry<Long, List<FileItem>> entry : bySize.entrySet()) {
            if (entry.getValue().size() < 2) continue;
            // Limit per-file hashing size to 64 MB so USB scan stays responsive
            if (entry.getKey() > 64L * 1024 * 1024) continue;
            Map<String, List<FileItem>> byHash = new HashMap<>();
            for (FileItem item : entry.getValue()) {
                if (listener != null && listener.isCancelled()) {
                    throw new IOException("cancelled");
                }
                if (listener != null) {
                    listener.onProgress("بحلل تطابق (" + (++hashed) + "): " + item.entry.name);
                }
                try (InputStream in = fs.open(item.entry)) {
                    String hash = sha256Hex(in);
                    List<FileItem> bucket = byHash.get(hash);
                    if (bucket == null) {
                        bucket = new ArrayList<>();
                        byHash.put(hash, bucket);
                    }
                    bucket.add(item);
                } catch (IOException ignored) {
                    // skip unreadable file
                }
            }
            for (List<FileItem> bucket : byHash.values()) {
                if (bucket.size() >= 2) {
                    groups.add(new DuplicateGroup(entry.getKey(), bucket));
                }
            }
        }
        Collections.sort(groups, new Comparator<DuplicateGroup>() {
            @Override
            public int compare(DuplicateGroup a, DuplicateGroup b) {
                return Long.compare(b.wastedBytes(), a.wastedBytes());
            }
        });
        return groups;
    }
}
