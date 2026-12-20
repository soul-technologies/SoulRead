package com.soultechnologies.soulread.core;

import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;

/**
 * Spec-compliant partition formatter for FAT32 and exFAT.
 * Always double-confirm with the user before invoking: formatting erases all data on the volume.
 */
public final class DiskFormatter {
    public interface Progress {
        void onStep(String message, int percent);
    }

    private DiskFormatter() {
    }

    public static void formatFat32(BlockDevice dev, String rawLabel, Progress progress) throws IOException {
        if (!dev.writable()) {
            throw new IOException("the drive is read-only");
        }
        int bps = dev.blockSize();
        if (bps < 512 || bps > 4096 || Integer.bitCount(bps) != 1) {
            throw new IOException("unsupported sector size: " + bps);
        }
        long totalSectors = dev.blockCount();
        long totalBytes = totalSectors * bps;
        if (totalBytes < 34L * 1024 * 1024) {
            throw new IOException("المساحة أقل من 34 ميجا؛ FAT32 محتاج حجم أكبر.");
        }

        int clusterBytes;
        if (totalBytes <= 260L * 1024 * 1024) {
            clusterBytes = Math.max(bps, 512);
        } else if (totalBytes <= 8L * 1024 * 1024 * 1024) {
            clusterBytes = Math.max(bps, 4096);
        } else if (totalBytes <= 16L * 1024 * 1024 * 1024) {
            clusterBytes = Math.max(bps, 8192);
        } else if (totalBytes <= 32L * 1024 * 1024 * 1024) {
            clusterBytes = Math.max(bps, 16384);
        } else {
            clusterBytes = Math.max(bps, 32768);
        }
        int spc = clusterBytes / bps;
        long reserved = 32;
        long numFats = 2;
        long fatSize;
        long clusterCount;
        while (true) {
            long tmp1 = totalSectors - reserved;
            long tmp2 = (256L * spc + numFats) / 2L;
            fatSize = (tmp1 + tmp2 - 1) / tmp2;
            long dataSectors = totalSectors - reserved - numFats * fatSize;
            clusterCount = dataSectors / spc;
            long neededFat = ((clusterCount + 2) * 4L + bps - 1) / bps;
            if (fatSize < neededFat) {
                fatSize = neededFat;
                dataSectors = totalSectors - reserved - numFats * fatSize;
                clusterCount = dataSectors / spc;
            }
            if (clusterCount >= 65525 || spc == 1) {
                break;
            }
            spc /= 2;
        }
        if (clusterCount < 65525) {
            throw new IOException("حجم البارتيشن صغير على FAT32.");
        }
        if (clusterCount > 0x0FFFFFF4L) {
            throw new IOException("حجم البارتيشن كبير على FAT32؛ اختار exFAT.");
        }

        if (progress != null) progress.onStep("بكتب قطاع الإقلاع FAT32…", 5);
        byte[] label = fatLabel(rawLabel);
        byte[] boot = new byte[bps];
        boot[0] = (byte) 0xEB;
        boot[1] = 0x58;
        boot[2] = (byte) 0x90;
        putAscii(boot, 3, "MSDOS5.0");
        put16(boot, 11, bps);
        boot[13] = (byte) spc;
        put16(boot, 14, (int) reserved);
        boot[16] = (byte) numFats;
        put16(boot, 17, 0);
        put16(boot, 19, 0);
        boot[21] = (byte) 0xF8;
        put16(boot, 22, 0);
        put16(boot, 24, 63);
        put16(boot, 26, 255);
        put32(boot, 28, 0);
        put32(boot, 32, totalSectors);
        put32(boot, 36, fatSize);
        put16(boot, 40, 0);
        put16(boot, 42, 0);
        put32(boot, 44, 2);
        put16(boot, 48, 1);
        put16(boot, 50, 6);
        boot[64] = (byte) 0x80;
        boot[66] = 0x29;
        put32(boot, 67, new Random().nextInt() & 0xFFFFFFFFL);
        System.arraycopy(label, 0, boot, 71, 11);
        putAscii(boot, 82, "FAT32   ");
        boot[510] = 0x55;
        boot[511] = (byte) 0xAA;

        byte[] fsInfo = new byte[bps];
        put32(fsInfo, 0, 0x41615252L);
        put32(fsInfo, 484, 0x61417272L);
        put32(fsInfo, 488, clusterCount - 1);
        put32(fsInfo, 492, 3);
        fsInfo[510] = 0x55;
        fsInfo[511] = (byte) 0xAA;

        byte[] trailSig = new byte[bps];
        trailSig[510] = 0x55;
        trailSig[511] = (byte) 0xAA;

        byte[] zeros = new byte[bps];
        for (long s = 0; s < reserved; s++) {
            dev.write(s, zeros, 0, bps);
        }
        dev.write(0, boot, 0, bps);
        dev.write(1, fsInfo, 0, bps);
        dev.write(2, trailSig, 0, bps);
        dev.write(6, boot, 0, bps);
        dev.write(7, fsInfo, 0, bps);
        dev.write(8, trailSig, 0, bps);

        // Zero both FAT tables in large chunks
        int chunkSectors = Math.max(1, (128 * 1024) / bps);
        byte[] chunk = new byte[chunkSectors * bps];
        long totalFatSectors = numFats * fatSize;
        long written = 0;
        for (long copy = 0; copy < numFats; copy++) {
            long start = reserved + copy * fatSize;
            long left = fatSize;
            long cur = start;
            while (left > 0) {
                int take = (int) Math.min(chunkSectors, left);
                dev.write(cur, chunk, 0, take * bps);
                cur += take;
                left -= take;
                written += take;
                if (progress != null) {
                    int pct = 10 + (int) ((written * 80L) / Math.max(1, totalFatSectors));
                    progress.onStep("بصفّر جدول FAT (" + (copy + 1) + "/2)…", pct);
                }
            }
            byte[] fatHead = new byte[bps];
            put32(fatHead, 0, 0x0FFFFFF8L);
            put32(fatHead, 4, 0x0FFFFFFFL);
            put32(fatHead, 8, 0x0FFFFFFFL);
            dev.write(start, fatHead, 0, bps);
        }

        if (progress != null) progress.onStep("بجهّز المجلد الرئيسي…", 94);
        long rootSector = reserved + numFats * fatSize;
        byte[] root = new byte[spc * bps];
        String trimmedLabel = rawLabel == null ? "" : rawLabel.trim();
        if (!trimmedLabel.isEmpty()) {
            System.arraycopy(label, 0, root, 0, 11);
            root[11] = 0x08; // Volume Label attribute
        }
        dev.write(rootSector, root, 0, root.length);
        dev.flush();
        if (progress != null) progress.onStep("تمت التهيئة بنجاح", 100);
    }

    public static void formatExFat(BlockDevice dev, String rawLabel, Progress progress) throws IOException {
        if (!dev.writable()) {
            throw new IOException("the drive is read-only");
        }
        int bps = dev.blockSize();
        if (bps < 512 || bps > 4096 || Integer.bitCount(bps) != 1) {
            throw new IOException("unsupported sector size: " + bps);
        }
        int sectorShift = Integer.numberOfTrailingZeros(bps);
        long totalSectors = dev.blockCount();
        long totalBytes = totalSectors * bps;
        if (totalBytes < 8L * 1024 * 1024) {
            throw new IOException("المساحة صغيرة جدًا على exFAT.");
        }

        int targetCluster;
        if (totalBytes <= 256L * 1024 * 1024) {
            targetCluster = Math.max(bps, 4096);
        } else if (totalBytes <= 32L * 1024 * 1024 * 1024) {
            targetCluster = Math.max(bps, 32768);
        } else {
            targetCluster = Math.max(bps, 131072);
        }
        int clusterShift = Integer.numberOfTrailingZeros(targetCluster) - sectorShift;
        if (clusterShift < 0) clusterShift = 0;
        if (sectorShift + clusterShift > 25) clusterShift = 25 - sectorShift;
        int spc = 1 << clusterShift;
        int clusterSize = bps * spc;

        long fatOffset = 24;
        long estClusters = Math.max(1, (totalSectors - fatOffset) / spc);
        long fatLength = ((estClusters + 2) * 4L + bps - 1) / bps;
        long heapOffset = fatOffset + fatLength;
        long clusterCount = (totalSectors - heapOffset) / spc;
        if (clusterCount < 16) {
            throw new IOException("المساحة غير كافية لتهيئة exFAT.");
        }

        long bitmapBytes = (clusterCount + 7) / 8;
        long bitmapClusters = (bitmapBytes + clusterSize - 1) / clusterSize;
        byte[] upcaseBytes = buildExFatUpcase();
        long upcaseChecksum = exFatChecksum32(upcaseBytes);
        long upcaseClusters = (upcaseBytes.length + clusterSize - 1) / clusterSize;

        long bitmapStart = 2;
        long upcaseStart = bitmapStart + bitmapClusters;
        long rootCluster = upcaseStart + upcaseClusters;
        long usedClusters = bitmapClusters + upcaseClusters + 1;
        if (rootCluster >= clusterCount + 2) {
            throw new IOException("حجم البارتيشن صغير جدًا على exFAT.");
        }
        int percentInUse = (int) Math.min(100, (usedClusters * 100L) / clusterCount);

        if (progress != null) progress.onStep("بكتب قطاع الإقلاع exFAT…", 8);
        // Build sectors 0..10 for boot region
        byte[][] region = new byte[12][bps];
        byte[] vbr = region[0];
        vbr[0] = (byte) 0xEB;
        vbr[1] = 0x76;
        vbr[2] = (byte) 0x90;
        putAscii(vbr, 3, "EXFAT   ");
        put64(vbr, 64, 0);
        put64(vbr, 72, totalSectors);
        put32(vbr, 80, fatOffset);
        put32(vbr, 84, fatLength);
        put32(vbr, 88, heapOffset);
        put32(vbr, 92, clusterCount);
        put32(vbr, 96, rootCluster);
        put32(vbr, 100, new Random().nextInt() & 0xFFFFFFFFL);
        put16(vbr, 104, 0x0100);
        put16(vbr, 106, 0);
        vbr[108] = (byte) sectorShift;
        vbr[109] = (byte) clusterShift;
        vbr[110] = 1;
        vbr[111] = (byte) 0x80;
        vbr[112] = (byte) percentInUse;
        vbr[510] = 0x55;
        vbr[511] = (byte) 0xAA;

        // Extended boot sectors (1..8)
        for (int s = 1; s <= 8; s++) {
            region[s][bps - 2] = 0x55;
            region[s][bps - 1] = (byte) 0xAA;
        }
        // Sector 9 (OEM params) and Sector 10 (Reserved) stay zero

        // Sector 11: Boot Checksum
        long sum = 0;
        for (int s = 0; s < 11; s++) {
            byte[] sec = region[s];
            for (int i = 0; i < bps; i++) {
                if (s == 0 && (i == 106 || i == 107 || i == 112)) {
                    continue;
                }
                sum = (((sum & 1) != 0 ? 0x80000000L : 0L) + (sum >>> 1) + (sec[i] & 0xFF)) & 0xFFFFFFFFL;
            }
        }
        for (int i = 0; i < bps; i += 4) {
            put32(region[11], i, sum);
        }

        // Write main (0..11) and backup (12..23) boot regions
        for (int s = 0; s < 12; s++) {
            dev.write(s, region[s], 0, bps);
            dev.write(12 + s, region[s], 0, bps);
        }

        // Zero FAT in chunks and write system chains
        int chunkSectors = Math.max(1, (128 * 1024) / bps);
        byte[] chunk = new byte[chunkSectors * bps];
        long left = fatLength;
        long cur = fatOffset;
        while (left > 0) {
            int take = (int) Math.min(chunkSectors, left);
            dev.write(cur, chunk, 0, take * bps);
            cur += take;
            left -= take;
            if (progress != null) {
                int pct = 15 + (int) (((fatLength - left) * 45L) / Math.max(1, fatLength));
                progress.onStep("بصفّر جدول exFAT…", pct);
            }
        }
        writeFatChain(dev, fatOffset, bps, bitmapStart, bitmapClusters, upcaseStart, upcaseClusters, rootCluster);

        if (progress != null) progress.onStep("بكتب خريطة المساحة وجدول الحروف…", 72);
        // Write Allocation Bitmap
        long bitSectors = bitmapClusters * spc;
        long writtenBitmap = 0;
        long totalBitsToMark = usedClusters;
        byte[] bmBuf = new byte[bps];
        long bmStartSector = heapOffset + (bitmapStart - 2) * spc;
        for (long s = 0; s < bitSectors; s++) {
            Arrays.fill(bmBuf, (byte) 0);
            if (writtenBitmap < totalBitsToMark) {
                for (int i = 0; i < bps && writtenBitmap < totalBitsToMark; i++) {
                    int b = 0;
                    for (int bit = 0; bit < 8 && writtenBitmap < totalBitsToMark; bit++) {
                        b |= (1 << bit);
                        writtenBitmap++;
                    }
                    bmBuf[i] = (byte) b;
                }
            }
            dev.write(bmStartSector + s, bmBuf, 0, bps);
        }

        // Write Upcase Table
        long upcaseStartSector = heapOffset + (upcaseStart - 2) * spc;
        byte[] upBuf = new byte[(int) (upcaseClusters * clusterSize)];
        System.arraycopy(upcaseBytes, 0, upBuf, 0, upcaseBytes.length);
        dev.write(upcaseStartSector, upBuf, 0, upBuf.length);

        if (progress != null) progress.onStep("بجهّز المجلد الرئيسي…", 90);
        // Write Root Directory
        byte[] root = new byte[clusterSize];
        String label = rawLabel == null ? "" : rawLabel.trim();
        if (label.length() > 11) label = label.substring(0, 11);
        int off = 0;
        if (!label.isEmpty()) {
            root[off] = (byte) 0x83;
            root[off + 1] = (byte) label.length();
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                root[off + 2 + i * 2] = (byte) (c & 0xFF);
                root[off + 3 + i * 2] = (byte) ((c >> 8) & 0xFF);
            }
            off += 32;
        }
        // Allocation Bitmap Entry (0x81)
        root[off] = (byte) 0x81;
        root[off + 1] = 0;
        put32(root, off + 20, bitmapStart);
        put64(root, off + 24, bitmapBytes);
        off += 32;
        // Upcase Table Entry (0x82)
        root[off] = (byte) 0x82;
        put32(root, off + 4, upcaseChecksum);
        put32(root, off + 20, upcaseStart);
        put64(root, off + 24, upcaseBytes.length);
        dev.write(heapOffset + (rootCluster - 2) * spc, root, 0, root.length);

        dev.flush();
        if (progress != null) progress.onStep("تمت التهيئة بنجاح", 100);
    }

    private static void writeFatChain(BlockDevice dev, long fatOffset, int bps,
                                      long bitmapStart, long bitmapClusters,
                                      long upcaseStart, long upcaseClusters,
                                      long rootCluster) throws IOException {
        setFat32Entry(dev, fatOffset, bps, 0, 0xFFFFFFF8L);
        setFat32Entry(dev, fatOffset, bps, 1, 0xFFFFFFFFL);
        for (long i = 0; i < bitmapClusters; i++) {
            long c = bitmapStart + i;
            setFat32Entry(dev, fatOffset, bps, c, i + 1 < bitmapClusters ? c + 1 : 0xFFFFFFFFL);
        }
        for (long i = 0; i < upcaseClusters; i++) {
            long c = upcaseStart + i;
            setFat32Entry(dev, fatOffset, bps, c, i + 1 < upcaseClusters ? c + 1 : 0xFFFFFFFFL);
        }
        setFat32Entry(dev, fatOffset, bps, rootCluster, 0xFFFFFFFFL);
    }

    private static void setFat32Entry(BlockDevice dev, long fatOffset, int bps, long index, long value)
            throws IOException {
        long byteOff = index * 4L;
        long sec = fatOffset + byteOff / bps;
        int inSec = (int) (byteOff % bps);
        byte[] buf = new byte[bps];
        dev.read(sec, buf, 0, bps);
        put32(buf, inSec, value);
        dev.write(sec, buf, 0, bps);
    }

    private static byte[] buildExFatUpcase() {
        byte[] out = new byte[65536 * 2];
        for (int c = 0; c < 65536; c++) {
            int up = c;
            if (c >= 'a' && c <= 'z') {
                up = c - 32;
            } else if ((c >= 0xE0 && c <= 0xF6) || (c >= 0xF8 && c <= 0xFE)) {
                up = c - 32;
            } else if (c >= 0x0101 && c <= 0x017E && (c & 1) == 1) {
                up = c - 1;
            } else if (c >= 0x0430 && c <= 0x044F) {
                up = c - 0x20;
            } else if (c >= 0x03B1 && c <= 0x03CB && c != 0x03C2) {
                up = c - 0x20;
            }
            out[c * 2] = (byte) (up & 0xFF);
            out[c * 2 + 1] = (byte) ((up >> 8) & 0xFF);
        }
        return out;
    }

    private static long exFatChecksum32(byte[] data) {
        long sum = 0;
        for (byte datum : data) {
            sum = (((sum & 1) != 0 ? 0x80000000L : 0L) + (sum >>> 1) + (datum & 0xFF)) & 0xFFFFFFFFL;
        }
        return sum;
    }

    private static byte[] fatLabel(String raw) {
        byte[] out = new byte[11];
        Arrays.fill(out, (byte) ' ');
        if (raw == null) {
            System.arraycopy("NO NAME    ".getBytes(), 0, out, 0, 11);
            return out;
        }
        String s = raw.trim().toUpperCase(Locale.US);
        if (s.isEmpty()) {
            System.arraycopy("NO NAME    ".getBytes(), 0, out, 0, 11);
            return out;
        }
        for (int i = 0; i < Math.min(11, s.length()); i++) {
            char c = s.charAt(i);
            if (c < 32 || c > 126 || "\\/:*?\"<>|+,;=[]".indexOf(c) >= 0) {
                out[i] = '_';
            } else {
                out[i] = (byte) c;
            }
        }
        return out;
    }

    private static void putAscii(byte[] b, int o, String s) {
        for (int i = 0; i < s.length(); i++) {
            b[o + i] = (byte) s.charAt(i);
        }
    }

    private static void put16(byte[] b, int o, int v) {
        b[o] = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >> 8) & 0xFF);
    }

    private static void put32(byte[] b, int o, long v) {
        b[o] = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >> 8) & 0xFF);
        b[o + 2] = (byte) ((v >> 16) & 0xFF);
        b[o + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static void put64(byte[] b, int o, long v) {
        put32(b, o, v);
        put32(b, o + 4, v >>> 32);
    }
}
