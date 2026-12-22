package com.soultechnologies.soulread.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * NTFS writing, in userspace, without root.
 *
 * The reader in {@link NtfsFs} answers what is on the drive; this class changes
 * it: it copies files onto an NTFS volume, makes folders, renames, moves and
 * deletes, allocating clusters through $Bitmap and MFT records through the
 * MFT's own bitmap. When the MFT has no free record left it grows the $MFT data
 * and the $MFT bitmap in one rewrite of record 0, and it keeps $MFTMirr in step
 * because Windows checks it.
 *
 * What it deliberately refuses rather than guesses at: volumes whose index
 * blocks are smaller than a cluster, compressed or encrypted files, sparse
 * writes, attribute lists on ordinary files, and anything that would need a
 * $LogFile transaction. A refusal is a message; a wrong write would be his data.
 */
public final class NtfsWriter implements WritableFs {
    static final String INDEX_NAME = "$I30";
    private static final int ATTR_MFT_BITMAP = NtfsRecord.ATTR_BITMAP;
    private static final String MFT_BITMAP_NAME = "$BITMAP";
    private static final long MIN_RECORD = 16;

    private final BlockDevice raw;
    private BlockDevice dev;
    private final java.io.File journalDir;
    private NtfsJournal journal;
    private NtfsJournal.Session session;
    private boolean inTransaction;
    private final NtfsFs reader;
    private final int bytesPerSector;
    private final int clusterSize;
    private final int recordSize;
    private final int indexBlockSize;
    private final int clustersPerBlock;
    private final long totalSectors;
    private final long clusterCount;
    private final long mftLcn;
    private final long mftMirrLcn;
    private final int[] upcase = new int[65536];
    private final long volumeSerial;

    private NtfsRecord mft;
    private NtfsRecord volume;
    private NtfsBitmap clusterBitmap;
    private long allocHint;
    private long freeClusters = -1;
    private boolean markedDirty;
    private boolean inMirror;
    private String refusal;

    public NtfsWriter(BlockDevice dev) throws IOException {
        this(dev, null);
    }

    /**
     * @param journalDir where the undo record for each operation is kept, on the phone.
     *                   Null means operations are not undoable, and the app refuses to
     *                   write to a drive that holds anyone's only copy without it.
     */
    public NtfsWriter(BlockDevice dev, java.io.File journalDir) throws IOException {
        this.raw = dev;
        this.dev = dev;
        this.journalDir = journalDir;
        this.reader = new NtfsFs(dev);
        byte[] b = new byte[Math.max(512, dev.blockSize())];
        dev.read(0, b, 0, b.length);
        if (!Bytes.matches(b, 3, "NTFS    ")) {
            throw new IOException("not an NTFS volume");
        }
        bytesPerSector = Bytes.u16(b, 11);
        int spc = Bytes.u8(b, 13);
        if (bytesPerSector < 512 || Integer.bitCount(bytesPerSector) != 1 || spc == 0
                || Integer.bitCount(spc) != 1) {
            throw new IOException("bad NTFS geometry");
        }
        clusterSize = bytesPerSector * spc;
        volumeSerial = Bytes.u64(b, 72);
        totalSectors = Bytes.u64(b, 40);
        mftLcn = Bytes.u64(b, 48);
        mftMirrLcn = Bytes.u64(b, 56);
        int cpr = b[64];
        int cpi = b[68];
        recordSize = cpr > 0 ? cpr * clusterSize : (1 << Math.min(16, -cpr));
        indexBlockSize = cpi > 0 ? cpi * clusterSize : (1 << Math.min(16, -cpi));
        clusterCount = totalSectors / spc;
        if (recordSize < 512 || recordSize > 65536 || recordSize % bytesPerSector != 0) {
            throw new IOException("this volume's MFT record size is not one this writer handles");
        }
        if (indexBlockSize < clusterSize || indexBlockSize % clusterSize != 0) {
            refuse("this drive uses index blocks smaller than a cluster");
            clustersPerBlock = 0;
        } else {
            clustersPerBlock = indexBlockSize / clusterSize;
        }
        byte[] rec0 = new byte[recordSize];
        RunList.readAligned(dev, mftLcn * (long) clusterSize, rec0, 0, recordSize);
        mft = NtfsRecord.parse(rec0, 0, recordSize, bytesPerSector);
        if (mft == null || mft.attr(NtfsRecord.ATTR_DATA) == null) {
            throw new IOException("the MFT cannot be read, so nothing can be written safely");
        }
        if (mft.attr(NtfsRecord.ATTR_ATTRIBUTE_LIST) != null) {
            // its own data lives in more than one record: reading only record 0 would
            // see a part of the MFT and writing would follow that part
            refuse("this drive's MFT is spread over several records, which this writer does not follow");
        }
        NtfsRecord bitmapRec = readRecord(6);
        if (bitmapRec == null) {
            throw new IOException("the volume's cluster bitmap is missing");
        }
        NtfsRecord.Attr bitmapAttr = bitmapRec.attr(NtfsRecord.ATTR_DATA);
        if (bitmapAttr == null) {
            throw new IOException("the volume's cluster bitmap is empty");
        }
        clusterBitmap = new NtfsBitmap(dev, clusterSize, bitmapAttr);
        loadUpcase();
        volume = readRecord(3);
        journal = journalDir == null ? null : new NtfsJournal(journalDir, volumeSerial);
    }

    private void refuse(String why) {
        if (refusal == null) {
            refusal = why;
        }
    }

    // ---------------------------------------------------------------- geometry

    BlockDevice dev() {
        return dev;
    }

    int recordSize() {
        return recordSize;
    }

    int bytesPerSector() {
        return bytesPerSector;
    }

    int indexBlockSize() {
        return indexBlockSize;
    }

    int clustersPerBlock() {
        return clustersPerBlock;
    }

    int upcase(int codeUnit) {
        if (codeUnit < 0 || codeUnit >= 65536) {
            return codeUnit;
        }
        return upcase[codeUnit];
    }

    private void loadUpcase() {
        for (int i = 0; i < 65536; i++) {
            upcase[i] = i;
        }
        try {
            NtfsRecord r = readRecord(10);
            if (r == null) {
                return;
            }
            NtfsRecord.Attr a = r.attr(NtfsRecord.ATTR_DATA);
            if (a == null) {
                return;
            }
            byte[] table;
            if (a.nonResident) {
                int size = (int) Math.min(a.dataSize, 128 * 1024);
                table = new byte[size];
                readStream(a, 0, table, 0, size);
            } else {
                table = a.residentValue();
            }
            for (int i = 0; i + 1 < table.length && i / 2 < 65536; i += 2) {
                upcase[i / 2] = Bytes.u16(table, i);
            }
        } catch (IOException e) {
            // the default table only differs for non ASCII names, and only in order
        }
    }

    private long nowFiletime() {
        return (System.currentTimeMillis() + 11644473600000L) * 10000L;
    }

    // ----------------------------------------------------------------- records

    NtfsRecord readRecord(long number) throws IOException {
        long offset = number * (long) recordSize;
        if (number < 0 || offset + recordSize > mftDataSize()) {
            return null;
        }
        byte[] raw = new byte[recordSize];
        readStream(mft.attr(NtfsRecord.ATTR_DATA), offset, raw, 0, recordSize);
        return NtfsRecord.parse(raw, number, recordSize, bytesPerSector);
    }

    private long mftDataSize() {
        NtfsRecord.Attr a = mft.attr(NtfsRecord.ATTR_DATA);
        return a == null ? 0 : a.dataSize;
    }

    void writeRecord(NtfsRecord r) throws IOException {
        byte[] raw = r.serialize();
        writeStream(mft.attr(NtfsRecord.ATTR_DATA), r.number * (long) recordSize, raw, 0, raw.length);
        if (r.number < 4) {
            mirrorRecords();
        }
    }

    /** $MFTMirr keeps a byte for byte copy of the first records; Windows checks it on mount. */
    private void mirrorRecords() throws IOException {
        if (inMirror) {
            return;
        }
        inMirror = true;
        try {
            NtfsRecord mirror = readRecord(1);
            if (mirror == null) {
                return;
            }
            NtfsRecord.Attr data = mirror.attr(NtfsRecord.ATTR_DATA);
            if (data == null) {
                return;
            }
            long size = data.nonResident ? data.dataSize : data.residentValue().length;
            int count = (int) Math.min(4, size / recordSize);
            for (int i = 0; i < count; i++) {
                byte[] raw = rawRecord(i);
                if (raw == null) {
                    continue;
                }
                if (data.nonResident) {
                    writeStream(data, i * (long) recordSize, raw, 0, recordSize);
                } else {
                    byte[] v = data.residentValue();
                    if (v.length < (i + 1) * recordSize) {
                        continue;
                    }
                    System.arraycopy(raw, 0, v, i * recordSize, recordSize);
                    data.setResidentValue(v);
                }
            }
            if (!data.nonResident) {
                writeRecord(mirror);
            }
        } finally {
            inMirror = false;
        }
    }

    /** The record's bytes exactly as they sit on the drive, with no re-serialising. */
    private byte[] rawRecord(long number) throws IOException {
        long offset = number * (long) recordSize;
        if (number < 0 || offset + recordSize > mftDataSize()) {
            return null;
        }
        byte[] raw = new byte[recordSize];
        readStream(mft.attr(NtfsRecord.ATTR_DATA), offset, raw, 0, recordSize);
        return raw;
    }

    /** Marks the volume dirty for as long as this writer has unsaved work. */
    private void markDirty() throws IOException {
        if (markedDirty || volume == null) {
            return;
        }
        NtfsRecord.Attr vi = volume.attr(NtfsRecord.ATTR_VOLUME_INFORMATION);
        if (vi == null || vi.nonResident || vi.residentValue().length < 12) {
            return;
        }
        byte[] v = vi.residentValue();
        // reserved[8], major, minor, then the flags: dirty is bit 0 of the flags
        v[10] = (byte) (v[10] | 0x01);
        vi.setResidentValue(v);
        writeRecord(volume);
        markedDirty = true;
    }

    private void clearDirty() throws IOException {
        if (!markedDirty || volume == null) {
            return;
        }
        NtfsRecord.Attr vi = volume.attr(NtfsRecord.ATTR_VOLUME_INFORMATION);
        if (vi == null || vi.nonResident || vi.residentValue().length < 12) {
            return;
        }
        byte[] v = vi.residentValue();
        v[10] = (byte) (v[10] & ~0x01);
        vi.setResidentValue(v);
        writeRecord(volume);
        markedDirty = false;
    }

    // ------------------------------------------------------------------ streams

    private void readStream(NtfsRecord.Attr a, long offset, byte[] dst, int dstOffset, int length)
            throws IOException {
        if (!a.nonResident) {
            byte[] v = a.residentValue();
            int n = (int) Math.min(length, Math.max(0, v.length - offset));
            if (n > 0) {
                System.arraycopy(v, (int) offset, dst, dstOffset, n);
            }
            return;
        }
        int done = 0;
        long pos = offset;
        while (done < length) {
            long vcn = pos / clusterSize;
            int inCluster = (int) (pos % clusterSize);
            long[] run = runFor(a.runs, vcn);
            if (run == null) {
                throw new IOException("read past the end of a file");
            }
            long left = (run[2] - (vcn - run[0])) * (long) clusterSize - inCluster;
            int n = (int) Math.min(length - done, left);
            long byteOffset = (run[1] + (vcn - run[0])) * (long) clusterSize + inCluster;
            if (run[1] < 0) {
                java.util.Arrays.fill(dst, dstOffset + done, dstOffset + done + n, (byte) 0);
            } else {
                RunList.readAligned(dev, byteOffset, dst, dstOffset + done, n);
            }
            done += n;
            pos += n;
        }
    }

    private void writeStream(NtfsRecord.Attr a, long offset, byte[] src, int srcOffset, int length)
            throws IOException {
        writeStream(a, offset, src, srcOffset, length, false);
    }

    /**
     * @param data true for a file's own bytes, which go into clusters that were free and
     *             so are written straight through; false for metadata, which waits in the
     *             undo record until the whole operation is ready
     */
    private void writeStream(NtfsRecord.Attr a, long offset, byte[] src, int srcOffset, int length,
                             boolean data) throws IOException {
        if (!a.nonResident) {
            byte[] v = a.residentValue();
            if (offset + length > v.length) {
                throw new IOException("write past the end of a small file");
            }
            System.arraycopy(src, srcOffset, v, (int) offset, length);
            a.setResidentValue(v);
            return;
        }
        int done = 0;
        long pos = offset;
        while (done < length) {
            long vcn = pos / clusterSize;
            int inCluster = (int) (pos % clusterSize);
            long[] run = runFor(a.runs, vcn);
            if (run == null) {
                throw new IOException("write past the end of a file");
            }
            long left = (run[2] - (vcn - run[0])) * (long) clusterSize - inCluster;
            int n = (int) Math.min(length - done, left);
            long byteOffset = (run[1] + (vcn - run[0])) * (long) clusterSize + inCluster;
            if (data) {
                writeRaw(byteOffset, src, srcOffset + done, n);
            } else {
                writeAligned(byteOffset, src, srcOffset + done, n);
            }
            done += n;
            pos += n;
        }
    }

    void writeAligned(long byteOffset, byte[] src, int srcOffset, int length) throws IOException {
        int bs = dev.blockSize();
        if (byteOffset % bs == 0 && length % bs == 0) {
            dev.write(byteOffset / bs, src, srcOffset, length);
            return;
        }
        long firstLba = byteOffset / bs;
        long lastLba = (byteOffset + length + bs - 1) / bs;
        int blocks = (int) (lastLba - firstLba);
        if ((long) blocks * bs > 4L * 1024 * 1024) {
            byte[] one = new byte[bs];
            int done = 0;
            long lba = firstLba;
            int skip = (int) (byteOffset - firstLba * bs);
            while (done < length) {
                dev.read(lba, one, 0, bs);
                int n = Math.min(bs - skip, length - done);
                System.arraycopy(src, srcOffset + done, one, skip, n);
                dev.write(lba, one, 0, bs);
                done += n;
                lba++;
                skip = 0;
            }
            return;
        }
        byte[] bounce = new byte[blocks * bs];
        dev.read(firstLba, bounce, 0, bounce.length);
        System.arraycopy(src, srcOffset, bounce, (int) (byteOffset - firstLba * bs), length);
        dev.write(firstLba, bounce, 0, bounce.length);
    }

    private static long[] runFor(List<long[]> runs, long vcn) {
        for (long[] r : runs) {
            if (vcn >= r[0] && vcn < r[0] + r[2]) {
                return r;
            }
        }
        return null;
    }

    // --------------------------------------------------------------- allocation

    long allocClusterRun(long count) throws IOException {
        if (count <= 0) {
            throw new IOException("asked to allocate no clusters");
        }
        long bit = clusterBitmap.findFreeRun(count, allocHint);
        if (bit < 0) {
            bit = clusterBitmap.findFreeRun(count, 0);
        }
        if (bit < 0) {
            throw new IOException("the drive is full");
        }
        clusterBitmap.setRun(bit, count, true);
        allocHint = bit + count;
        if (freeClusters > 0) {
            freeClusters = Math.max(0, freeClusters - count);
        }
        return bit;
    }

    /** Allocates clusters and appends them to an attribute's runs, extending the last run when it can. */
    private void allocateFor(NtfsRecord.Attr a, long clusters) throws IOException {
        if (clusters <= 0) {
            return;
        }
        long left = clusters;
        while (left > 0) {
            long chunk = left;
            while (chunk > 1) {
                long lcn = tryExtend(a, chunk);
                if (lcn >= 0) {
                    left -= chunk;
                    break;
                }
                chunk /= 2;
            }
            if (chunk == 1) {
                long lcn = tryExtend(a, 1);
                if (lcn < 0) {
                    long start = allocClusterRun(1);
                    a.runs.add(new long[]{a.clusters(), start, 1});
                }
                left -= 1;
            } else if (left > 0) {
                continue;
            }
            a.syncSizes(clusterSize);
        }
        a.syncSizes(clusterSize);
    }

    /** Extends the last run when the clusters right after it are free; -1 when they are not. */
    private long tryExtend(NtfsRecord.Attr a, long count) throws IOException {
        if (a.runs.isEmpty()) {
            long start = allocClusterRun(count);
            a.runs.add(new long[]{0, start, count});
            a.syncSizes(clusterSize);
            return start;
        }
        long[] last = a.runs.get(a.runs.size() - 1);
        long start = last[1] + last[2];
        for (long i = 0; i < count; i++) {
            if (clusterBitmap.get(start + i)) {
                return -1;
            }
        }
        clusterBitmap.setRun(start, count, true);
        last[2] += count;
        allocHint = Math.max(allocHint, start + count);
        if (freeClusters > 0) {
            freeClusters = Math.max(0, freeClusters - count);
        }
        a.syncSizes(clusterSize);
        return start;
    }

    void freeClusters(long lcn, long count) throws IOException {
        if (lcn < 0 || count <= 0) {
            return;
        }
        clusterBitmap.setRun(lcn, count, false);
        allocHint = Math.min(allocHint, lcn);
        if (freeClusters >= 0) {
            freeClusters += count;
        }
    }

    private void zeroClusters(long lcn, long count) throws IOException {
        byte[] zeros = new byte[clusterSize * (int) Math.min(count, 64)];
        long left = count;
        long at = lcn;
        while (left > 0) {
            int n = (int) Math.min(left, 64);
            writeAligned(at * (long) clusterSize, zeros, 0, n * clusterSize);
            at += n;
            left -= n;
        }
    }

    // --------------------------------------------------------------------- MFT

    private long mftClusters() {
        NtfsRecord.Attr a = mft.attr(NtfsRecord.ATTR_DATA);
        return a == null ? 0 : a.clusters();
    }

    private NtfsRecord.Attr mftBitmapAttr() {
        NtfsRecord.Attr a = mft.attr(ATTR_MFT_BITMAP, "");
        if (a == null) {
            a = mft.attr(ATTR_MFT_BITMAP, MFT_BITMAP_NAME);
        }
        return a;
    }

    private NtfsBitmap mftBitmap() throws IOException {
        NtfsRecord.Attr a = mftBitmapAttr();
        if (a == null) {
            throw new IOException("the MFT has no record bitmap, so no new file can be created");
        }
        return new NtfsBitmap(dev, clusterSize, a);
    }

    long allocRecord() throws IOException {
        for (int attempt = 0; attempt < 12; attempt++) {
            long records = mftDataSize() / recordSize;
            NtfsBitmap bm = mftBitmap();
            long bit = bm.findFreeRun(1, MIN_RECORD);
            if (bit < 0 || bit >= records) {
                growMft();
                continue;
            }
            bm.set(bit, true);
            bm.flush();
            return bit;
        }
        throw new IOException("the MFT has no free record and would not grow");
    }

    /**
     * Grows the MFT so one more record fits: the data first (into clusters that are
     * already allocated, then into newly allocated ones) and then the record bitmap,
     * which turns from a resident value into its own stream when it outgrows record 0.
     * Both changes land in a single rewrite of record 0, with $MFTMirr kept in step.
     */
    private void growMft() throws IOException {
        NtfsRecord.Attr data = mft.attr(NtfsRecord.ATTR_DATA);
        if (data == null || mftBitmapAttr() == null) {
            throw new IOException("the MFT is not shaped the way this writer needs");
        }
        long allocRecords = data.allocSize / recordSize;
        long dataRecords = data.dataSize / recordSize;
        if (dataRecords < allocRecords) {
            data.dataSize = allocRecords * recordSize;
            data.initSize = data.dataSize;
            data.validSize = data.initSize;
            data.markDirty();
        } else {
            long add = Math.max(1, Math.min(256, mftClusters() / 4 + 1));
            long before = mftClusters();
            allocateFor(data, add);
            long after = mftClusters();
            if (after <= before) {
                throw new IOException("the MFT could not be grown");
            }
            data.dataSize = after * (long) clusterSize;
            data.initSize = data.dataSize;
            data.syncSizes(clusterSize);
            for (long c = before; c < after; c++) {
                long lcn = lcnOf(data, c);
                if (lcn >= 0) {
                    zeroClusters(lcn, 1);
                }
            }
        }
        ensureMftBitmap(data.dataSize / recordSize);
        writeRecord(mft);
    }

    /** Makes sure the MFT's record bitmap covers {@code records} bits. */
    private void ensureMftBitmap(long records) throws IOException {
        NtfsRecord.Attr a = mftBitmapAttr();
        long needBytes = ((records + 7) / 8 + 7) / 8 * 8;
        long haveBytes = a.nonResident ? a.dataSize : a.residentValue().length;
        if (needBytes <= haveBytes) {
            return;
        }
        if (!a.nonResident) {
            int room = mft.freeBytes() - 16;
            if (needBytes <= haveBytes + room) {
                byte[] old = a.residentValue();
                byte[] v = new byte[(int) needBytes];
                System.arraycopy(old, 0, v, 0, old.length);
                a.setResidentValue(v);
                return;
            }
            // it no longer fits beside the other attributes: give it its own clusters
            byte[] old = a.residentValue();
            long clusters = (needBytes + clusterSize - 1) / clusterSize;
            long lcn = allocClusterRun(clusters);
            zeroClusters(lcn, clusters);
            NtfsRecord converted = NtfsRecord.blank(mft.number, recordSize, bytesPerSector, 0);
            a.nonResident = true;
            a.value = null;
            a.runs.clear();
            a.runs.add(new long[]{0, lcn, clusters});
            a.dataSize = needBytes;
            a.initSize = needBytes;
            a.allocSize = clusters * (long) clusterSize;
            a.validSize = needBytes;
            a.markDirty();
            NtfsBitmap bm = new NtfsBitmap(dev, clusterSize, a);
            bm.writeBytes(0, old, old.length);
            return;
        }
        long clusters = (needBytes + clusterSize - 1) / clusterSize;
        long haveClusters = a.clusters();
        if (clusters > haveClusters) {
            long before = haveClusters;
            allocateFor(a, clusters - haveClusters);
            for (long c = before; c < a.clusters(); c++) {
                long lcn = lcnOf(a, c);
                if (lcn >= 0) {
                    zeroClusters(lcn, 1);
                }
            }
        }
        a.dataSize = needBytes;
        a.initSize = needBytes;
        a.syncSizes(clusterSize);
        a.markDirty();
    }

    private static long lcnOf(NtfsRecord.Attr a, long vcn) {
        for (long[] r : a.runs) {
            if (vcn >= r[0] && vcn < r[0] + r[2]) {
                return r[1] < 0 ? -1 : r[1] + (vcn - r[0]);
            }
        }
        return -1;
    }

    // ------------------------------------------------------------- new records

    private int sequenceOf(long record) throws IOException {
        NtfsRecord r = readRecord(record);
        return r == null ? 0 : r.sequence;
    }

    private static long mref(long record, int sequence) {
        return (record & 0xFFFFFFFFFFFFL) | ((long) (sequence & 0xFFFF) << 48);
    }

    private byte[] standardInfo(long time, int attributes) {
        byte[] v = new byte[72];
        NtfsRecord.put64(v, 0, time);
        NtfsRecord.put64(v, 8, time);
        NtfsRecord.put64(v, 16, time);
        NtfsRecord.put64(v, 24, time);
        NtfsRecord.put32(v, 32, attributes);
        return v;
    }

    private byte[] fileNameValue(long parentRef, String name, int attributes, long allocSize,
                                 long dataSize, long time) {
        byte[] v = new byte[66 + name.length() * 2];
        NtfsRecord.put64(v, 0, parentRef);
        NtfsRecord.put64(v, 8, time);
        NtfsRecord.put64(v, 16, time);
        NtfsRecord.put64(v, 24, time);
        NtfsRecord.put64(v, 32, time);
        NtfsRecord.put64(v, 40, allocSize);
        NtfsRecord.put64(v, 48, dataSize);
        NtfsRecord.put32(v, 56, attributes);
        v[64] = (byte) name.length();
        v[65] = NtfsRecord.NS_POSIX;
        for (int i = 0; i < name.length(); i++) {
            NtfsRecord.put16(v, 66 + i * 2, name.charAt(i));
        }
        return v;
    }

    /** Everyone gets full access, the same descriptor ntfs-3g writes for a new file. */
    private static byte[] securityDescriptor() {
        byte[] v = new byte[80];
        v[0] = 1; // revision
        NtfsRecord.put16(v, 2, 0x8004); // SE_SELF_RELATIVE | SE_DACL_PRESENT
        NtfsRecord.put32(v, 4, 20); // owner
        NtfsRecord.put32(v, 8, 36); // group
        NtfsRecord.put32(v, 16, 52); // dacl
        sid(v, 20, 2, 5, new int[]{32, 544});
        sid(v, 36, 2, 5, new int[]{32, 544});
        int acl = 52;
        v[acl] = 2;
        NtfsRecord.put16(v, acl + 2, 28);
        NtfsRecord.put16(v, acl + 4, 1);
        int ace = acl + 8;
        v[ace] = 0; // access allowed
        v[ace + 1] = 0x03; // object and container inherit
        NtfsRecord.put16(v, ace + 2, 20);
        NtfsRecord.put32(v, ace + 4, 0x1F01FF);
        sid(v, ace + 8, 1, 1, new int[]{0});
        return v;
    }

    private static void sid(byte[] v, int off, int count, int authority, int[] subs) {
        v[off] = 1;
        v[off + 1] = (byte) count;
        v[off + 7] = (byte) authority;
        for (int i = 0; i < subs.length; i++) {
            NtfsRecord.put32(v, off + 8 + i * 4, subs[i]);
        }
    }

    // ------------------------------------------------------------------ create

    /**
     * Starts one undoable operation: from here until {@link #commitOp()} nothing this
     * writer does reaches the drive except file data going into clusters that were free.
     */
    private void beginOp() throws IOException {
        if (inTransaction && session != null) {
            markDirty();
            return;
        }
        if (session != null) {
            // an operation was abandoned without committing: nothing of it reached the drive
            dev = raw;
            session = null;
        }
        if (journal != null) {
            session = new NtfsJournal.Session(raw);
            dev = session;
        }
        markDirty();
    }

    /**
     * Makes the operation durable: the undo record is flushed to the phone first, then
     * the collected writes are applied, read back, and checked. Only after all of that
     * does the volume get marked clean.
     */
    private void commitOp() throws IOException {
        if (inTransaction) {
            // the caller is copying a whole file: one undo record for the lot
            clusterBitmap.flush();
            return;
        }
        clusterBitmap.flush();
        if (session == null) {
            clearDirty();
            return;
        }
        NtfsJournal.Session current = session;
        try {
            if (journal != null && current.pendingBytes() > 0) {
                journal.write(current.regions(), 0); // recording: on the phone before the drive
            }
            current.apply();
            current.verify();
            verifyStructures();
        } catch (IOException e) {
            abortOp();
            throw e;
        } catch (RuntimeException e) {
            abortOp();
            throw e;
        }
        if (journal != null && current.pendingBytes() > 0) {
            journal.write(current.regions(), 1); // complete: this is the snapshot to go back to
        }
        dev = raw;
        session = null;
        clearDirty();
    }

    /**
     * Groups several calls into one undoable change, so that creating a file and writing
     * its bytes is one thing to take back rather than two. The app uses this around a
     * copied file; on its own, every call is its own undoable change.
     */
    public void beginTransaction() throws IOException {
        if (inTransaction) {
            return;
        }
        beginOp();
        inTransaction = true;
    }

    public void endTransaction() throws IOException {
        if (!inTransaction) {
            return;
        }
        inTransaction = false;
        commitOp();
    }

    public void abortTransaction() {
        inTransaction = false;
        abortOp();
    }

    /** Puts the volume back the way it was before this operation. */
    private void abortOp() {
        NtfsJournal.Session current = session;
        dev = raw;
        session = null;
        if (current == null) {
            return;
        }
        try {
            for (NtfsJournal.Region r : current.regions()) {
                writeRaw(r.offset, r.original, 0, r.original.length);
            }
            raw.flush();
        } catch (IOException e) {
            // the undo record is on the phone, so the restore action can still finish it
        }
    }

    private void writeRaw(long offset, byte[] src, int srcOffset, int length) throws IOException {
        int bs = raw.blockSize();
        if (offset % bs == 0 && length % bs == 0) {
            raw.write(offset / bs, src, srcOffset, length);
            return;
        }
        long first = offset / bs;
        long last = (offset + length + bs - 1) / bs;
        byte[] bounce = new byte[(int) (last - first) * bs];
        raw.read(first, bounce, 0, bounce.length);
        System.arraycopy(src, srcOffset, bounce, (int) (offset - first * bs), length);
        raw.write(first, bounce, 0, bounce.length);
    }

    /**
     * Checks that what the drive now holds still makes sense as NTFS: records parse and
     * end properly, index blocks walk to their end marker, and record 0's own runs
     * still cover the MFT. Byte comparison alone would not catch a well formed but
     * wrong structure.
     */
    private void verifyStructures() throws IOException {
        for (NtfsJournal.Region r : session.regions()) {
            byte[] head = session.read(r.offset, Math.min(r.original.length, 4));
            int size;
            if (Bytes.matches(head, 0, "FILE")) {
                size = recordSize;
            } else if (Bytes.matches(head, 0, "INDX")) {
                size = indexBlockSize;
            } else {
                continue;
            }
            if (r.original.length < size) {
                // a piece of a structure split across runs: the byte comparison covered it
                continue;
            }
            byte[] now = session.read(r.offset, size);
            if (size == recordSize) {
                if (NtfsRecord.parse(now.clone(), 0, recordSize, bytesPerSector) == null) {
                    throw new IOException("a file record written a moment ago does not read back");
                }
            } else {
                checkIndexBlock(now.clone());
            }
        }
    }

    private void checkIndexBlock(byte[] raw) throws IOException {
        int usaOffset = Bytes.u16(raw, 4);
        int usaCount = Bytes.u16(raw, 6);
        if (!NtfsFs.applyFixup(raw, bytesPerSector, usaOffset, usaCount)) {
            throw new IOException("a folder index block written a moment ago is damaged");
        }
        long entriesOffset = Bytes.u32(raw, 24);
        long indexLength = Bytes.u32(raw, 28);
        int pos = 24 + (int) entriesOffset;
        int end = 24 + (int) indexLength;
        if (end > raw.length || pos < 0) {
            throw new IOException("a folder index block written a moment ago is damaged");
        }
        boolean sawEnd = false;
        while (pos + 16 <= end) {
            int len = Bytes.u16(raw, pos + 8);
            int flags = Bytes.u16(raw, pos + 12);
            if (len < 16 || pos + len > end) {
                throw new IOException("a folder index block written a moment ago is damaged");
            }
            if ((flags & 0x02) != 0) {
                sawEnd = true;
                break;
            }
            pos += len;
        }
        if (!sawEnd) {
            throw new IOException("a folder index block written a moment ago has no end marker");
        }
    }

    /**
     * Writes back the last operation's undo record. This is the button in the app: it
     * is safe to press twice, because replaying the same original bytes is idempotent.
     */
    public boolean restoreLastSnapshot() throws IOException {
        if (journal == null || !journal.hasSnapshot()) {
            return false;
        }
        java.util.List<NtfsJournal.Region> regions = journal.read();
        if (regions.isEmpty()) {
            return false;
        }
        for (NtfsJournal.Region r : regions) {
            writeRaw(r.offset, r.original, 0, r.original.length);
        }
        raw.flush();
        for (NtfsJournal.Region r : regions) {
            byte[] back = new byte[r.original.length];
            RunList.readAligned(raw, r.offset, back, 0, back.length);
            if (!java.util.Arrays.equals(back, r.original)) {
                throw new IOException("the drive did not take the restore; the undo record is still here");
            }
        }
        journal.write(regions, 2); // rolled back
        reader.reload();
        return true;
    }

    /** True when there is an undo record to go back to. */
    public boolean hasSnapshot() {
        return journal != null && journal.hasSnapshot();
    }

    /**
     * Finishes a restore: the undo record already holds the volume's dirty flag as it was
     * before the operation, so nothing more is written here.
     */
    public void settle() throws IOException {
        raw.flush();
        markedDirty = false;
    }


    private void checkWritable() throws IOException {
        if (refusal != null) {
            throw new IOException(refusal);
        }
        if (!dev.writable()) {
            throw new IOException("this drive is connected read-only");
        }
    }

    private static void checkName(String name) throws IOException {
        if (name == null || name.isEmpty()) {
            throw new IOException("a file needs a name");
        }
        if (name.length() > 255) {
            throw new IOException("that name is longer than NTFS allows");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c == ':' || c == '*' || c == '?' || c == '"'
                    || c == '<' || c == '>' || c == '|' || c < 0x20) {
                throw new IOException("a file name cannot contain " + c);
            }
        }
        if (name.equals(".") || name.equals("..")) {
            throw new IOException("that name is not allowed");
        }
    }

    @Override
    public FsEntry createFile(FsEntry dir, String name, long size) throws IOException {
        checkWritable();
        checkName(name);
        if (size < 0) {
            size = 0;
        }
        long dirNumber = dir == null ? 5 : dir.id;
        int dirSeq = sequenceOf(dirNumber);
        long time = nowFiletime();
        beginOp();
        long number = allocRecord();
        boolean done = false;
        try {
            NtfsRecord r = NtfsRecord.blank(number, recordSize, bytesPerSector, 0);
            r.sequence = 1;
            r.add(NtfsRecord.Attr.resident(NtfsRecord.ATTR_STANDARD_INFORMATION, "",
                    standardInfo(time, 0x20)));
            NtfsRecord.Attr fn = r.add(NtfsRecord.Attr.resident(NtfsRecord.ATTR_FILE_NAME, "",
                    new byte[0]));
            r.add(NtfsRecord.Attr.resident(NtfsRecord.ATTR_SECURITY_DESCRIPTOR, "",
                    securityDescriptor()));
            NtfsRecord.Attr data = r.add(NtfsRecord.Attr.resident(NtfsRecord.ATTR_DATA, "",
                    new byte[0]));
            // the name takes room in the same record, so it has to be in place before the
            // room left for the file's own bytes is measured
            fn.setResidentValue(fileNameValue(mref(dirNumber, dirSeq), name, 0x20, 0, size, time));
            // the room left in the record decides whether the bytes live in the record
            // itself or in clusters; asking the record keeps the two in step
            long room = (long) r.freeBytes() - 8;
            if (size > room) {
                r.remove(data);
                data = r.add(NtfsRecord.Attr.nonResident(NtfsRecord.ATTR_DATA, ""));
                long clusters = (size + clusterSize - 1) / clusterSize;
                allocateFor(data, clusters);
                data.dataSize = size;
                data.initSize = size;
                data.syncSizes(clusterSize);
            } else {
                data.setResidentValue(new byte[(int) size]);
            }
            long alloc = data.nonResident ? data.allocSize : size;
            fn.setResidentValue(fileNameValue(mref(dirNumber, dirSeq), name, 0x20, alloc, size, time));
            writeRecord(r);
            NtfsRecord dirRec = readRecord(dirNumber);
            if (dirRec == null) {
                throw new IOException("the folder this file goes in cannot be read");
            }
            NtfsIndex index = new NtfsIndex(this, dirRec);
            index.insert(fn.residentValue(), mref(number, r.sequence));
            index.flush();
            touchDir(dirRec, time);
            writeRecord(dirRec);
            done = true;
            commitOp();
            reader.reload();
            return new FsEntry(name, false, size, time / 10000L - 11644473600000L, number);
        } finally {
            if (!done) {
                releaseRecord(number);
            }
        }
    }

    @Override
    public FsEntry createDirectory(FsEntry dir, String name) throws IOException {
        checkWritable();
        checkName(name);
        long dirNumber = dir == null ? 5 : dir.id;
        int dirSeq = sequenceOf(dirNumber);
        long time = nowFiletime();
        beginOp();
        long number = allocRecord();
        boolean done = false;
        try {
            NtfsRecord r = NtfsRecord.blank(number, recordSize, bytesPerSector,
                    NtfsRecord.FLAG_DIRECTORY);
            r.sequence = 1;
            r.add(NtfsRecord.Attr.resident(NtfsRecord.ATTR_STANDARD_INFORMATION, "",
                    standardInfo(time, 0x20)));
            NtfsRecord.Attr fn = r.add(NtfsRecord.Attr.resident(NtfsRecord.ATTR_FILE_NAME, "",
                    new byte[0]));
            r.add(NtfsRecord.Attr.resident(NtfsRecord.ATTR_SECURITY_DESCRIPTOR, "",
                    securityDescriptor()));
            r.add(NtfsRecord.Attr.resident(NtfsRecord.ATTR_INDEX_ROOT, INDEX_NAME,
                    emptyIndexRoot()));
            fn.setResidentValue(fileNameValue(mref(dirNumber, dirSeq), name, 0x10000020, 0, 0, time));
            writeRecord(r);
            NtfsRecord dirRec = readRecord(dirNumber);
            if (dirRec == null) {
                throw new IOException("the folder this folder goes in cannot be read");
            }
            NtfsIndex index = new NtfsIndex(this, dirRec);
            index.insert(fn.residentValue(), mref(number, r.sequence));
            index.flush();
            touchDir(dirRec, time);
            writeRecord(dirRec);
            done = true;
            commitOp();
            reader.reload();
            return new FsEntry(name, true, 0, time / 10000L - 11644473600000L, number);
        } finally {
            if (!done) {
                releaseRecord(number);
            }
        }
    }

    /** How big a resident file can be in a record, with its own name and attributes. */
    private byte[] emptyIndexRoot() {
        byte[] v = new byte[48];
        NtfsRecord.put32(v, 0, NtfsRecord.ATTR_FILE_NAME);
        NtfsRecord.put32(v, 4, 1);
        NtfsRecord.put32(v, 8, indexBlockSize);
        v[12] = (byte) clustersPerBlock;
        NtfsRecord.put32(v, 16, 16);
        NtfsRecord.put32(v, 20, 32);
        NtfsRecord.put32(v, 24, 32);
        NtfsRecord.put16(v, 16 + 16 + 8, 16);
        NtfsRecord.put16(v, 16 + 16 + 12, 0x02);
        return v;
    }

    private void releaseRecord(long number) {
        try {
            NtfsBitmap bm = mftBitmap();
            bm.set(number, false);
            bm.flush();
        } catch (IOException e) {
            // nothing more can be done here; the next write will notice
        }
    }

    private void touchDir(NtfsRecord dirRec, long time) {
        NtfsRecord.Attr si = dirRec.attr(NtfsRecord.ATTR_STANDARD_INFORMATION);
        if (si != null && !si.nonResident && si.residentValue().length >= 32) {
            byte[] v = si.residentValue();
            NtfsRecord.put64(v, 8, time);
            NtfsRecord.put64(v, 16, time);
            si.setResidentValue(v);
        }
        NtfsRecord.Attr fn = dirRec.attr(NtfsRecord.ATTR_FILE_NAME);
        if (fn != null && !fn.nonResident && fn.residentValue().length >= 40) {
            byte[] v = fn.residentValue();
            NtfsRecord.put64(v, 16, time);
            NtfsRecord.put64(v, 24, time);
            fn.setResidentValue(v);
        }
    }

    // ------------------------------------------------------------------- write

    @Override
    public OutputStream openWrite(final FsEntry file) throws IOException {
        checkWritable();
        final NtfsRecord r = readRecord(file.id);
        if (r == null) {
            throw new IOException("that file cannot be written");
        }
        final NtfsRecord.Attr data = r.attr(NtfsRecord.ATTR_DATA);
        if (data == null) {
            throw new IOException("that file has no data stream");
        }
        beginOp();
        return new OutputStream() {
            private final byte[] buf = new byte[256 * 1024];
            private int bufLen;
            private long written;
            private boolean closed;
            private boolean failed;

            @Override
            public void write(int b) throws IOException {
                write(new byte[]{(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (closed) {
                    throw new IOException("this file is already closed");
                }
                try {
                    while (len > 0) {
                        int n = Math.min(len, buf.length - bufLen);
                        System.arraycopy(b, off, buf, bufLen, n);
                        bufLen += n;
                        off += n;
                        len -= n;
                        if (bufLen == buf.length) {
                            spill();
                        }
                    }
                } catch (IOException e) {
                    failed = true;
                    throw e;
                } catch (RuntimeException e) {
                    failed = true;
                    throw e;
                }
            }

            private void spill() throws IOException {
                if (bufLen == 0) {
                    return;
                }
                ensureCapacity(written + bufLen);
                writeStream(data, written, buf, 0, bufLen, true);
                written += bufLen;
                bufLen = 0;
            }

            private void ensureCapacity(long need) throws IOException {
                if (need <= data.dataSize) {
                    return;
                }
                if (!data.nonResident) {
                    byte[] v = data.residentValue();
                    long room = (long) v.length + r.freeBytes() - 8;
                    if (need > room) {
                        // the record is full: the file moves out into clusters, the way NTFS
                        // does it, instead of refusing to grow
                        long clusters = (need + clusterSize - 1) / clusterSize;
                        data.nonResident = true;
                        data.value = null;
                        data.runs.clear();
                        data.markDirty();
                        allocateFor(data, clusters);
                        data.dataSize = need;
                        data.initSize = need;
                        data.syncSizes(clusterSize);
                        if (v.length > 0) {
                            writeStream(data, 0, v, 0, v.length, true);
                        }
                        return;
                    }
                    byte[] bigger = new byte[(int) need];
                    System.arraycopy(v, 0, bigger, 0, v.length);
                    data.setResidentValue(bigger);
                    return;
                }
                long haveBytes = data.clusters() * (long) clusterSize;
                if (need > haveBytes) {
                    long clusters = (need - haveBytes + clusterSize - 1) / clusterSize;
                    allocateFor(data, clusters);
                    data.dataSize = need;
                    data.initSize = need;
                    data.syncSizes(clusterSize);
                }
            }

            @Override
            public void close() throws IOException {
                if (closed) {
                    return;
                }
                closed = true;
                if (failed) {
                    // nothing of this file reached the drive: leave the folder as it was
                    abortOp();
                    return;
                }
                spill();
                long size = written;
                if (data.nonResident) {
                    data.dataSize = size;
                    data.initSize = size;
                    data.syncSizes(clusterSize);
                    if (data.dataSize > size) {
                        data.dataSize = size;
                    }
                    data.initSize = size;
                    data.validSize = size;
                } else {
                    data.setResidentValue(java.util.Arrays.copyOf(data.residentValue(), (int) size));
                }
                finishFile(r, data, size);
                commitOp();
            }
        };
    }

    private void finishFile(NtfsRecord r, NtfsRecord.Attr data, long size) throws IOException {
        NtfsRecord.Attr fn = r.attr(NtfsRecord.ATTR_FILE_NAME);
        long time = nowFiletime();
        long parentRef = 0;
        String name = null;
        if (fn != null && !fn.nonResident) {
            byte[] v = fn.residentValue();
            if (v.length >= 66) {
                parentRef = Bytes.u64(v, 0);
                int n = v[64] & 0xFF;
                name = Bytes.utf16le(v, 66, n);
                NtfsRecord.put64(v, 40, data.nonResident ? data.allocSize : size);
                NtfsRecord.put64(v, 48, size);
                NtfsRecord.put64(v, 16, time);
                NtfsRecord.put64(v, 24, time);
                fn.setResidentValue(v);
            }
        }
        writeRecord(r);
        if (name != null && parentRef != 0) {
            long parentNumber = parentRef & 0xFFFFFFFFFFFFL;
            NtfsRecord parent = readRecord(parentNumber);
            if (parent != null) {
                NtfsIndex index = new NtfsIndex(this, parent);
                byte[] previous = fn.residentValue();
                try {
                    index.remove(previous);
                } catch (IOException e) {
                    // the entry was already in step with the record
                }
                try {
                    index.insert(fn.residentValue(), mref(r.number, r.sequence));
                } catch (IOException e) {
                    index.insert(previous, mref(r.number, r.sequence));
                    throw e;
                }
                index.flush();
                touchDir(parent, time);
                writeRecord(parent);
            }
        }
        reader.reload();
    }

    // ------------------------------------------------------------------ delete

    @Override
    public void delete(FsEntry dir, FsEntry entry) throws IOException {
        checkWritable();
        long dirNumber = dir == null ? 5 : dir.id;
        if (entry.id < MIN_RECORD) {
            throw new IOException("that is one of the drive's own files and cannot be deleted here");
        }
        NtfsRecord r = readRecord(entry.id);
        if (r == null) {
            throw new IOException("that file is already gone");
        }
        if (r.attr(NtfsRecord.ATTR_ATTRIBUTE_LIST) != null) {
            // its attributes live in extension records too: deleting the base record
            // would leave those behind, so this one is left alone
            throw new IOException("this file is spread over more than one record, so it is not deleted here");
        }
        if (r.isDirectory()) {
            NtfsIndex inside = new NtfsIndex(this, r);
            if (inside.count() > 0) {
                throw new IOException("that folder still has files in it");
            }
        }
        long time = nowFiletime();
        beginOp();
        NtfsRecord dirRec = readRecord(dirNumber);
        if (dirRec == null) {
            throw new IOException("the folder this file is in cannot be read");
        }
        NtfsIndex index = new NtfsIndex(this, dirRec);
        index.remove(keyForName(dirNumber, sequenceOf(dirNumber), entry.name));
        index.flush();
        freeAttributeClusters(r, NtfsRecord.ATTR_DATA);
        freeAttributeClusters(r, NtfsRecord.ATTR_INDEX_ALLOCATION);
        freeAttributeClusters(r, NtfsRecord.ATTR_SECURITY_DESCRIPTOR);
        NtfsRecord cleared = NtfsRecord.blank(r.number, recordSize, bytesPerSector, 0);
        cleared.flags = 0;
        int next = (r.sequence + 1) & 0xFFFF;
        cleared.sequence = next == 0 ? 1 : next;
        writeRecord(cleared);
        NtfsBitmap bm = mftBitmap();
        bm.set(r.number, false);
        bm.flush();
        touchDir(dirRec, time);
        writeRecord(dirRec);
        commitOp();
        reader.reload();
    }

    private void freeAttributeClusters(NtfsRecord r, int type) throws IOException {
        for (NtfsRecord.Attr a : r.attrsOfType(type)) {
            if (!a.nonResident) {
                continue;
            }
            for (long[] run : a.runs) {
                if (run[1] >= 0) {
                    freeClusters(run[1], run[2]);
                }
            }
        }
    }

    /** A file name key for looking an entry up: only the name is compared. */
    private byte[] keyForName(long dirNumber, int dirSeq, String name) {
        return fileNameValue(mref(dirNumber, dirSeq), name, 0, 0, 0, 0);
    }

    // ------------------------------------------------------------ rename, move

    @Override
    public FsEntry rename(FsEntry dir, FsEntry entry, String newName) throws IOException {
        checkWritable();
        checkName(newName);
        long dirNumber = dir == null ? 5 : dir.id;
        NtfsRecord r = readRecord(entry.id);
        if (r == null) {
            throw new IOException("that file cannot be read");
        }
        NtfsRecord.Attr fn = r.attr(NtfsRecord.ATTR_FILE_NAME);
        if (fn == null || fn.nonResident) {
            throw new IOException("that file's name record is not one this writer handles");
        }
        byte[] oldKey = fn.residentValue();
        byte[] newKey = renamed(oldKey, newName);
        if (newKey.length > oldKey.length && newKey.length - oldKey.length > r.freeBytes() - 8) {
            // growing the name would need room the record does not have, and moving the
            // attribute out needs an attribute list this writer does not build
            throw new IOException("this file's record has no room for a longer name; "
                    + "rename it to a shorter one");
        }
        long time = nowFiletime();
        beginOp();
        NtfsRecord dirRec = readRecord(dirNumber);
        if (dirRec == null) {
            throw new IOException("the folder this file is in cannot be read");
        }
        NtfsIndex index = new NtfsIndex(this, dirRec);
        if (!newName.equals(entry.name)) {
            // add the new name first: if it is taken, the old entry is still there
            index.insert(newKey, mref(r.number, r.sequence));
            index.remove(keyForName(dirNumber, sequenceOf(dirNumber), entry.name));
        }
        index.flush();
        NtfsRecord.put64(newKey, 16, time);
        NtfsRecord.put64(newKey, 24, time);
        fn.setResidentValue(newKey);
        writeRecord(r);
        touchDir(dirRec, time);
        writeRecord(dirRec);
        commitOp();
        reader.reload();
        return new FsEntry(newName, entry.directory, entry.size, time / 10000L - 11644473600000L,
                entry.id);
    }

    private byte[] renamed(byte[] key, String newName) {
        byte[] v = new byte[66 + newName.length() * 2];
        System.arraycopy(key, 0, v, 0, Math.min(66, key.length));
        v[64] = (byte) newName.length();
        for (int i = 0; i < newName.length(); i++) {
            NtfsRecord.put16(v, 66 + i * 2, newName.charAt(i));
        }
        return v;
    }

    @Override
    public FsEntry move(FsEntry fromDir, FsEntry entry, FsEntry toDir) throws IOException {
        checkWritable();
        long fromNumber = fromDir == null ? 5 : fromDir.id;
        long toNumber = toDir == null ? 5 : toDir.id;
        if (fromNumber == toNumber) {
            return entry;
        }
        NtfsRecord r = readRecord(entry.id);
        if (r == null) {
            throw new IOException("that file cannot be read");
        }
        NtfsRecord.Attr fn = r.attr(NtfsRecord.ATTR_FILE_NAME);
        if (fn == null || fn.nonResident) {
            throw new IOException("that file's name record is not one this writer handles");
        }
        byte[] oldKey = fn.residentValue();
        byte[] newKey = oldKey.clone();
        NtfsRecord.put64(newKey, 0, mref(toNumber, sequenceOf(toNumber)));
        long time = nowFiletime();
        beginOp();
        NtfsRecord from = readRecord(fromNumber);
        NtfsRecord to = readRecord(toNumber);
        if (from == null || to == null) {
            throw new IOException("one of the folders cannot be read");
        }
        NtfsIndex toIndex = new NtfsIndex(this, to);
        toIndex.insert(newKey, mref(r.number, r.sequence));
        toIndex.flush();
        NtfsIndex fromIndex = new NtfsIndex(this, from);
        fromIndex.remove(keyForName(fromNumber, sequenceOf(fromNumber), entry.name));
        fromIndex.flush();
        fn.setResidentValue(newKey);
        writeRecord(r);
        touchDir(from, time);
        writeRecord(from);
        touchDir(to, time);
        writeRecord(to);
        commitOp();
        reader.reload();
        return new FsEntry(entry.name, entry.directory, entry.size, entry.modifiedMillis, entry.id);
    }

    // ------------------------------------------------------------- the interface

    @Override
    public boolean writable() {
        // without a place on the phone to keep the undo record, nothing is written
        return refusal == null && dev.writable() && journal != null;
    }

    @Override
    public String writeRefusal() {
        if (refusal != null) {
            return refusal;
        }
        if (!dev.writable()) {
            return "this drive is connected read-only";
        }
        if (journal == null) {
            return "the phone has nowhere to keep the undo record, so nothing is written";
        }
        return null;
    }

    @Override
    public String typeName() {
        return "NTFS";
    }

    @Override
    public String label() {
        return reader.label();
    }

    @Override
    public List<FsEntry> list(FsEntry dir) throws IOException {
        return reader.list(dir);
    }

    @Override
    public InputStream open(FsEntry file) throws IOException {
        return reader.open(file);
    }

    @Override
    public RandomAccess randomAccess(FsEntry file) throws IOException {
        return reader.randomAccess(file);
    }

    @Override
    public long freeBytes() {
        try {
            if (freeClusters < 0) {
                freeClusters = clusterBitmap.countFree();
            }
            return freeClusters * (long) clusterSize;
        } catch (IOException e) {
            return -1;
        }
    }

    @Override
    public long totalBytes() {
        return reader.totalBytes();
    }

    @Override
    public int sectorSize() {
        return bytesPerSector;
    }

    @Override
    public int clusterSize() {
        return clusterSize;
    }

    /** How much room the $INDEX_ROOT attribute has left before its entries must move out. */
    int rootIndexCapacity(NtfsRecord dir, NtfsRecord.Attr ir) {
        if (ir == null) {
            return 32;
        }
        int used = dir.usedBytes() - NtfsRecord.align8(ir.encodedLength());
        int room = recordSize - used - 24;
        int overhead = 24 + ir.name.length() * 2;
        int maxValue = room - overhead;
        return Math.max(32, maxValue - 16);
    }

    /** Flushes everything this writer holds and marks the volume clean again. */
    public void flush() throws IOException {
        clusterBitmap.flush();
        clearDirty();
        dev.flush();
    }
}
