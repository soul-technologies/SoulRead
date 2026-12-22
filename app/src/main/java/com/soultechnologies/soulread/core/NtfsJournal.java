package com.soultechnologies.soulread.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;

/**
 * The undo record for one NTFS write operation.
 *
 * Every change this writer makes is metadata: boot sector fields, MFT records, index
 * blocks, and bytes of the two bitmaps. Data goes into clusters that were free a
 * moment earlier, so nothing refers to what was there. That makes an operation
 * undoable: before a single metadata byte reaches the drive, the original bytes of
 * every region the operation will touch are written to a file on the phone and
 * flushed, and only then are the new bytes applied and checked. If anything fails,
 * or the check disagrees, the originals are written back.
 *
 * What this is not: a filesystem journal in the NTFS sense. It has no idea about
 * transactions inside the volume, it covers one operation at a time, and it cannot
 * restore a region the operation was never supposed to write. Those limits are
 * stated in the app and in the README rather than papered over.
 */
final class NtfsJournal {
    private static final String MAGIC = "SRJRNL01";
    private static final int HEADER = 64;
    private static final int STATE_RECORDING = 0;
    private static final int STATE_COMPLETE = 1;
    private static final int STATE_ROLLED_BACK = 2;
    private static final long MAX_BYTES = 48L * 1024 * 1024;

    private final File directory;
    private final long volumeSerial;

    NtfsJournal(File directory, long volumeSerial) {
        this.directory = directory;
        this.volumeSerial = volumeSerial;
    }

    File file() {
        return new File(directory, "journal-" + Long.toHexString(volumeSerial) + ".bin");
    }

    /** True when there is a finished record to go back to. */
    boolean hasSnapshot() {
        File f = file();
        return f.isFile() && f.length() > HEADER;
    }

    int snapshotState() {
        try {
            byte[] header = readHeader();
            return header == null ? -1 : (int) Bytes.u32(header, 20);
        } catch (IOException e) {
            return -1;
        }
    }

    private byte[] readHeader() throws IOException {
        File f = file();
        if (!f.isFile() || f.length() < HEADER) {
            return null;
        }
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] header = new byte[HEADER];
            int read = 0;
            while (read < HEADER) {
                int n = in.read(header, read, HEADER - read);
                if (n < 0) {
                    return null;
                }
                read += n;
            }
            if (!Bytes.matches(header, 0, MAGIC) || Bytes.u64(header, 8) != volumeSerial) {
                return null;
            }
            return header;
        } finally {
            in.close();
        }
    }

    /**
     * Writes the record and flushes it to the phone's storage. Nothing is applied to
     * the drive before this returns.
     */
    void write(List<Region> regions, int state) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        long total = 0;
        for (Region r : regions) {
            total += r.original.length;
        }
        if (total > MAX_BYTES) {
            throw new IOException("the change is too large to keep an undo record of");
        }
        byte[] count = new byte[4];
        NtfsRecord.put32(count, 0, regions.size());
        body.write(count, 0, 4);
        for (Region r : regions) {
            byte[] head = new byte[16];
            NtfsRecord.put64(head, 0, r.offset);
            NtfsRecord.put32(head, 8, r.original.length);
            CRC32 crc = new CRC32();
            crc.update(r.original, 0, r.original.length);
            NtfsRecord.put32(head, 12, crc.getValue());
            body.write(head, 0, 16);
            body.write(r.original, 0, r.original.length);
        }
        byte[] payload = body.toByteArray();
        CRC32 whole = new CRC32();
        whole.update(payload, 0, payload.length);
        byte[] header = new byte[HEADER];
        for (int i = 0; i < MAGIC.length(); i++) {
            header[i] = (byte) MAGIC.charAt(i);
        }
        NtfsRecord.put64(header, 8, volumeSerial);
        NtfsRecord.put32(header, 16, 1); // format version
        NtfsRecord.put32(header, 20, state);
        NtfsRecord.put64(header, 24, payload.length);
        NtfsRecord.put32(header, 32, whole.getValue());
        File dir = file().getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("there is nowhere on the phone to keep the undo record");
        }
        File temp = new File(dir, file().getName() + ".tmp");
        FileOutputStream out = new FileOutputStream(temp);
        try {
            out.write(header);
            out.write(payload);
            out.flush();
            out.getFD().sync();
        } finally {
            out.close();
        }
        if (file().exists() && !file().delete()) {
            throw new IOException("the old undo record could not be replaced");
        }
        if (!temp.renameTo(file())) {
            throw new IOException("the undo record could not be put in place");
        }
    }

    /** Reads the regions back out of the record, newest file first. */
    List<Region> read() throws IOException {
        byte[] header = readHeader();
        if (header == null) {
            return new ArrayList<Region>();
        }
        long length = Bytes.u64(header, 24);
        if (length <= 0 || length > MAX_BYTES + 64) {
            throw new IOException("the undo record is not one this app wrote");
        }
        byte[] payload = new byte[(int) length];
        FileInputStream in = new FileInputStream(file());
        try {
            long skipped = in.skip(HEADER);
            if (skipped != HEADER) {
                throw new IOException("the undo record is damaged");
            }
            int read = 0;
            while (read < payload.length) {
                int n = in.read(payload, read, payload.length - read);
                if (n < 0) {
                    throw new IOException("the undo record is damaged");
                }
                read += n;
            }
        } finally {
            in.close();
        }
        CRC32 whole = new CRC32();
        whole.update(payload, 0, payload.length);
        if (whole.getValue() != Bytes.u32(header, 32)) {
            throw new IOException("the undo record does not match its checksum");
        }
        int count = (int) Bytes.u32(payload, 0);
        List<Region> regions = new ArrayList<Region>();
        int p = 4;
        for (int i = 0; i < count; i++) {
            if (p + 16 > payload.length) {
                throw new IOException("the undo record is damaged");
            }
            long offset = Bytes.u64(payload, p);
            int len = (int) Bytes.u32(payload, p + 8);
            long crc = Bytes.u32(payload, p + 12);
            p += 16;
            if (len < 0 || p + len > payload.length) {
                throw new IOException("the undo record is damaged");
            }
            byte[] original = new byte[len];
            System.arraycopy(payload, p, original, 0, len);
            p += len;
            CRC32 c = new CRC32();
            c.update(original, 0, len);
            if (c.getValue() != crc) {
                throw new IOException("the undo record is damaged");
            }
            regions.add(new Region(offset, original));
        }
        return regions;
    }

    /** One original range of the volume, with the bytes it held before the operation. */
    static final class Region {
        final long offset;
        final byte[] original;

        Region(long offset, byte[] original) {
            this.offset = offset;
            this.original = original;
        }
    }

    /**
     * Collects an operation's metadata writes before any of them reach the drive, and
     * keeps the original bytes of every region they touch. Reads see what has been
     * written so far, so an operation that reads back its own work still works.
     */
    static final class Session implements BlockDevice {
        private final BlockDevice dev;
        private final TreeMap<Long, byte[]> pending = new TreeMap<Long, byte[]>();
        private final TreeMap<Long, byte[]> originals = new TreeMap<Long, byte[]>();
        private long pendingBytes;

        Session(BlockDevice dev) {
            this.dev = dev;
        }

        BlockDevice device() {
            return dev;
        }

        @Override
        public int blockSize() {
            return dev.blockSize();
        }

        @Override
        public long blockCount() {
            return dev.blockCount();
        }

        @Override
        public boolean writable() {
            return dev.writable();
        }

        @Override
        public void flush() throws IOException {
            // the collected writes are applied together at commit, not one by one
        }

        @Override
        public void close() {
            // the drive is not ours to close
        }

        /** Every write that reaches this device is metadata, so it is kept back. */
        @Override
        public void write(long lba, byte[] src, int srcOffset, int length) throws IOException {
            write(lba * (long) dev.blockSize(), src, srcOffset, length, true);
        }

        @Override
        public void read(long lba, byte[] dst, int dstOffset, int length) throws IOException {
            byte[] bytes = read(lba * (long) dev.blockSize(), length);
            System.arraycopy(bytes, 0, dst, dstOffset, length);
        }

        /** A file's own bytes, going into clusters that were free a moment ago. */
        void writeDirect(long offset, byte[] src, int srcOffset, int length) throws IOException {
            write(offset, src, srcOffset, length, false);
        }

        long pendingBytes() {
            return pendingBytes;
        }

        void write(long offset, byte[] src, int srcOffset, int length, boolean metadata) throws IOException {
            if (!metadata) {
                dev.write(offset / dev.blockSize(), src, srcOffset, length);
                return;
            }
            remember(originals, offset, length);
            byte[] copy = new byte[length];
            System.arraycopy(src, srcOffset, copy, 0, length);
            merge(pending, offset, copy);
            pendingBytes += length;
            if (pendingBytes > MAX_BYTES) {
                throw new IOException("this change is too large to keep an undo record of");
            }
        }

        /** Fills the map with the bytes on the drive for a range not seen yet. */
        private void remember(TreeMap<Long, byte[]> map, long offset, int length) throws IOException {
            long end = offset + length;
            long p = offset;
            while (p < end) {
                Map.Entry<Long, byte[]> before = map.floorEntry(p);
                if (before != null) {
                    long covered = before.getKey() + before.getValue().length;
                    if (covered > p) {
                        p = covered;
                        continue;
                    }
                }
                Map.Entry<Long, byte[]> after = map.ceilingEntry(p);
                long stop = end;
                if (after != null && after.getKey() < stop) {
                    stop = after.getKey();
                }
                int bs = dev.blockSize();
                long start = p - (p % bs);
                long stopAligned = stop + ((bs - (stop % bs)) % bs);
                if (stopAligned > end + bs) {
                    stopAligned = end + bs;
                }
                int len = (int) (stopAligned - start);
                byte[] bytes = new byte[len];
                RunList.readAligned(dev, start, bytes, 0, len);
                map.put(start, bytes);
                p = stopAligned;
            }
        }

        private static void merge(TreeMap<Long, byte[]> map, long offset, byte[] data) {
            // writes here never overlap; when they do, the later one wins for its range
            map.put(offset, data);
        }

        /** Reads through the writes that have not been applied yet. */
        byte[] read(long offset, int length) throws IOException {
            byte[] out = new byte[length];
            int bs = dev.blockSize();
            long start = offset - (offset % bs);
            long end = offset + length;
            long stop = start + (((end - start) + bs - 1) / bs) * bs;
            byte[] raw = new byte[(int) (stop - start)];
            RunList.readAligned(dev, start, raw, 0, raw.length);
            System.arraycopy(raw, (int) (offset - start), out, 0, length);
            for (Map.Entry<Long, byte[]> e : pending.entrySet()) {
                long p = e.getKey();
                long pe = p + e.getValue().length;
                long from = Math.max(p, start);
                long to = Math.min(pe, stop);
                if (from < to) {
                    System.arraycopy(e.getValue(), (int) (from - p), raw, (int) (from - start),
                            (int) (to - from));
                }
            }
            System.arraycopy(raw, (int) (offset - start), out, 0, length);
            return out;
        }

        List<Region> regions() {
            List<Region> out = new ArrayList<Region>();
            for (Map.Entry<Long, byte[]> e : originals.entrySet()) {
                out.add(new Region(e.getKey(), e.getValue()));
            }
            return out;
        }

        /** Pushes the collected writes to the drive, in ascending offset order. */
        void apply() throws IOException {
            for (Map.Entry<Long, byte[]> e : pending.entrySet()) {
                long offset = e.getKey();
                byte[] data = e.getValue();
                int bs = dev.blockSize();
                if (offset % bs == 0 && data.length % bs == 0) {
                    dev.write(offset / bs, data, 0, data.length);
                } else {
                    // never happens for metadata, but a wrong write here must not be silent
                    throw new IOException("an unaligned metadata write is not something this writer does");
                }
            }
            dev.flush();
        }

        /** Reads every written region back and compares it with what was meant to be there. */
        void verify() throws IOException {
            for (Map.Entry<Long, byte[]> e : pending.entrySet()) {
                byte[] back = new byte[e.getValue().length];
                RunList.readAligned(dev, e.getKey(), back, 0, back.length);
                if (!java.util.Arrays.equals(back, e.getValue())) {
                    throw new IOException("the drive did not keep what was written to it");
                }
            }
        }

        void clear() {
            pending.clear();
            originals.clear();
            pendingBytes = 0;
        }
    }
}
