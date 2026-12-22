package com.soultechnologies.soulread.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Read-only NTFS: boot sector, MFT, attribute parsing, B-tree directory indexes and data runs. */
public final class NtfsFs implements Fs {
    private static final int ATTR_ATTRIBUTE_LIST = 0x20;
    private static final int ATTR_VOLUME_NAME = 0x60;
    private static final int ATTR_DATA = 0x80;
    private static final int ATTR_INDEX_ROOT = 0x90;
    private static final int ATTR_INDEX_ALLOCATION = 0xA0;

    private final BlockDevice dev;
    private final int bytesPerSector;
    private final int clusterSize;
    private final int recordSize;
    private final int indexBufferSize;
    private final long totalSectors;
    private RunList mftRuns;
    private long mftDataSize;
    private long mftLcn;
    private String label;
    private final Map<Long, Record> cache = new LinkedHashMap<Long, Record>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Record> eldest) {
            return size() > 192;
        }
    };
    private Record rootRecord;

    public NtfsFs(BlockDevice dev) throws IOException {
        this.dev = dev;
        byte[] b = new byte[Math.max(512, dev.blockSize())];
        dev.read(0, b, 0, b.length);
        if (!Bytes.matches(b, 3, "NTFS    ")) {
            throw new IOException("القرص ده مش NTFS");
        }
        bytesPerSector = Bytes.u16(b, 11);
        int spc = Bytes.u8(b, 13);
        if (bytesPerSector < 512 || bytesPerSector > 4096 || Integer.bitCount(bytesPerSector) != 1
                || spc == 0 || Integer.bitCount(spc) != 1) {
            throw new IOException("بيانات تقسيمة NTFS على القرص مش سليمة");
        }
        clusterSize = bytesPerSector * spc;
        // NTFS boot sector: total sectors at 0x28, MFT LCN at 0x30, MFT mirror at 0x38,
        // clusters per file record at 0x40 (signed), per index buffer at 0x44 (signed).
        totalSectors = Bytes.u64(b, 40);
        mftLcn = Bytes.u64(b, 48);
        int cpr = b[64];
        int cpi = b[68];
        recordSize = cpr > 0 ? cpr * clusterSize : (1 << Math.min(16, -cpr));
        indexBufferSize = cpi > 0 ? cpi * clusterSize : (1 << Math.min(16, -cpi));
        if (recordSize < 512 || recordSize > 65536 || indexBufferSize < 512 || indexBufferSize > 65536) {
            throw new IOException("حجم سجل NTFS على القرص غريب");
        }
        byte[] rec0 = new byte[recordSize];
        RunList.readAligned(dev, mftLcn * (long) clusterSize, rec0, 0, recordSize);
        Record r0 = new Record(0, rec0, bytesPerSector);
        if (!r0.valid) {
            throw new IOException("أول سجل في جدول الملفات (MFT) تالف");
        }
        Attr data = r0.firstAttr(ATTR_DATA);
        if (data == null || !data.nonResident || data.runs == null) {
            throw new IOException("جدول الملفات مش في المكان اللي بيقول عليه قطاع البداية");
        }
        mftRuns = data.runs;
        mftDataSize = data.dataSize;
        cache.put(0L, r0);
        rootRecord = record(5);
        label = readLabel();
    }

    /**
     * Re-reads what a writer changed: the MFT's own runs, the root folder and the
     * label. Called after every write, because the MFT can move and grow.
     */
    public void reload() throws IOException {
        cache.clear();
        byte[] rec0 = new byte[recordSize];
        RunList.readAligned(dev, mftLcn * (long) clusterSize, rec0, 0, recordSize);
        Record r0 = new Record(0, rec0, bytesPerSector);
        if (!r0.valid) {
            throw new IOException("أول سجل في جدول الملفات (MFT) تالف");
        }
        Attr data = r0.firstAttr(ATTR_DATA);
        if (data == null || !data.nonResident || data.runs == null) {
            throw new IOException("جدول الملفات مش في المكان اللي بيقول عليه قطاع البداية");
        }
        mftRuns = data.runs;
        mftDataSize = data.dataSize;
        cache.put(0L, r0);
        rootRecord = record(5);
        label = readLabel();
    }

    @Override
    public String typeName() {
        return "NTFS";
    }

    @Override
    public String label() {
        return label;
    }

    @Override
    public long totalBytes() {
        return totalSectors * bytesPerSector;
    }

    @Override
    public long freeBytes() {
        // counting the $Bitmap over USB is slow; the browser shows "unknown" instead of lying
        return -1;
    }

    @Override
    public int sectorSize() {
        return bytesPerSector;
    }

    @Override
    public int clusterSize() {
        return clusterSize;
    }

    private String readLabel() {
        try {
            Record r = record(3);
            if (r == null) {
                return "";
            }
            Attr a = r.firstAttr(ATTR_VOLUME_NAME);
            if (a == null || a.value == null) {
                return "";
            }
            byte[] v = a.resident();
            if (v.length < 2) {
                return "";
            }
            return Bytes.utf16le(v, 0, v.length / 2).trim();
        } catch (IOException e) {
            return "";
        }
    }

    private Record record(long number) throws IOException {
        Record cached = cache.get(number);
        if (cached != null) {
            return cached;
        }
        long offset = number * (long) recordSize;
        if (number < 0 || offset + recordSize > mftDataSize) {
            return null;
        }
        byte[] raw = new byte[recordSize];
        mftRuns.read(dev, clusterSize, offset, raw, 0, recordSize);
        Record r = new Record(number, raw, bytesPerSector);
        if (!r.valid) {
            return null;
        }
        cache.put(number, r);
        return r;
    }

    @Override
    public List<FsEntry> list(FsEntry dir) throws IOException {
        Record rec = dir == null ? rootRecord : record(dir.id);
        if (rec == null) {
            throw new IOException("مش قادر أقرا الفولدر ده");
        }
        List<FsEntry> out = new ArrayList<>();
        Attr ir = rec.firstAttr(ATTR_INDEX_ROOT);
        if (ir == null || ir.value == null) {
            return out;
        }
        Attr ia = rec.firstAttr(ATTR_INDEX_ALLOCATION);
        byte[] root = ir.resident();
        if (root.length < 32) {
            return out;
        }
        int header = 16;
        long entriesOffset = Bytes.u32(root, header);
        long indexLength = Bytes.u32(root, header + 4);
        int start = header + (int) entriesOffset;
        int end = header + (int) indexLength;
        if (start < 0 || start >= root.length) {
            return out;
        }
        if (end > root.length) {
            end = root.length;
        }
        enumerate(root, start, end, ia, out, 0, new java.util.HashSet<Long>());
        return out;
    }

    private void enumerate(byte[] buf, int start, int end, Attr ia, List<FsEntry> out, int depth,
                           java.util.Set<Long> visited) throws IOException {
        if (depth > 8) {
            return;
        }
        int pos = start;
        while (pos + 16 <= end) {
            long fileRef = Bytes.u64(buf, pos) & 0xFFFFFFFFFFFFL;
            int entryLen = Bytes.u16(buf, pos + 8);
            int keyLen = Bytes.u16(buf, pos + 10);
            int entryFlags = Bytes.u16(buf, pos + 12);
            if (entryLen < 16 || pos + entryLen > end) {
                break;
            }
            if ((entryFlags & 0x01) != 0) {
                long vcn = Bytes.u64(buf, pos + entryLen - 8);
                if (visited.add(vcn)) {
                    byte[] indx = readIndexRecord(ia, vcn);
                    if (indx != null) {
                        int ih = 24;
                        long eo = Bytes.u32(indx, ih);
                        long il = Bytes.u32(indx, ih + 4);
                        int s = ih + (int) eo;
                        int e = ih + (int) il;
                        if (e > indx.length) {
                            e = indx.length;
                        }
                        if (s >= 0 && s < e) {
                            enumerate(indx, s, e, ia, out, depth + 1, visited);
                        }
                    }
                }
            }
            if ((entryFlags & 0x02) == 0) {
                FsEntry e = fileNameEntry(buf, pos + 16, keyLen, fileRef);
                // every directory index carries its own "." entry, and the root also
                // carries NTFS's own files; neither belongs in a file list
                if (e != null && !e.name.equals(".") && !e.name.equals("..")) {
                    out.add(e);
                }
            }
            pos += entryLen;
        }
    }

    private byte[] readIndexRecord(Attr ia, long vcn) throws IOException {
        if (ia == null || ia.runs == null) {
            return null;
        }
        byte[] rec = new byte[indexBufferSize];
        // On volumes where clusterSize > indexBufferSize (e.g. 8KB-64KB clusters),
        // NTFS subnode VCNs are counted in 512-byte blocks instead of clusters.
        long unit = clusterSize > indexBufferSize ? 512L : clusterSize;
        try {
            ia.runs.read(dev, clusterSize, vcn * unit, rec, 0, indexBufferSize);
        } catch (IOException e) {
            return null;
        }
        if (!Bytes.matches(rec, 0, "INDX")) {
            return null;
        }
        int usaOffset = Bytes.u16(rec, 4);
        int usaCount = Bytes.u16(rec, 6);
        if (!applyFixup(rec, bytesPerSector, usaOffset, usaCount)) {
            return null;
        }
        return rec;
    }

    private static FsEntry fileNameEntry(byte[] buf, int keyOff, int keyLen, long fileRef) {
        if (keyLen < 66 || keyOff + 66 > buf.length) {
            return null;
        }
        int nameLength = buf[keyOff + 64] & 0xFF;
        int namespace = buf[keyOff + 65] & 0xFF;
        if (namespace == 2) {
            // DOS 8.3 alias of a long name
            return null;
        }
        if (nameLength <= 0 || nameLength > 255 || keyOff + 66 + nameLength * 2 > buf.length) {
            return null;
        }
        long realSize = Bytes.u64(buf, keyOff + 48);
        long fnFlags = Bytes.u32(buf, keyOff + 56);
        long modified = filetime(Bytes.u64(buf, keyOff + 16));
        String name = Bytes.utf16le(buf, keyOff + 66, nameLength);
        if (fileRef < 16 && name.startsWith("$")) {
            // $MFT, $Bitmap, $LogFile and the rest of NTFS's own files
            return null;
        }
        boolean isDir = (fnFlags & 0x10000000L) != 0;
        return new FsEntry(name, isDir, realSize, modified, fileRef);
    }

    private static long filetime(long ft) {
        if (ft <= 0) {
            return 0L;
        }
        long ms = ft / 10000L - 11644473600000L;
        return ms < 0 ? 0 : ms;
    }

    @Override
    public RandomAccess randomAccess(FsEntry file) throws IOException {
        Record rec = record(file.id);
        if (rec == null) {
            throw new IOException("مش قادر أقرا الملف ده");
        }
        List<Attr> extents = dataExtents(rec);
        if (extents.isEmpty()) {
            final byte[] empty = new byte[0];
            return new RandomAccess() {
                @Override
                public int readAt(long position, byte[] dst, int dstOffset, int length) {
                    return -1;
                }

                @Override
                public long size() {
                    return empty.length;
                }

                @Override
                public void close() {
                }
            };
        }
        Attr first = extents.get(0);
        if (!first.nonResident) {
            final byte[] data = first.resident();
            return new RandomAccess() {
                @Override
                public int readAt(long position, byte[] dst, int dstOffset, int length) {
                    if (position >= data.length) {
                        return -1;
                    }
                    int n = (int) Math.min(length, data.length - position);
                    System.arraycopy(data, (int) position, dst, dstOffset, n);
                    return n;
                }

                @Override
                public long size() {
                    return data.length;
                }

                @Override
                public void close() {
                }
            };
        }
        for (Attr a : extents) {
            if ((a.flags & 0x0001) != 0) {
                throw new IOException("الملفات المضغوطة على NTFS مش بتتشغل على طول من الهارد");
            }
        }
        long size = 0;
        for (Attr a : extents) {
            size = Math.max(size, a.dataSize);
        }
        final RunList runs;
        if (extents.size() == 1) {
            runs = first.runs;
        } else {
            List<RunList> parts = new ArrayList<>();
            for (Attr a : extents) {
                if (a.runs != null) {
                    parts.add(a.runs);
                }
            }
            runs = RunList.concat(parts);
        }
        final long length = size;
        return new RandomAccess() {
            @Override
            public int readAt(long position, byte[] dst, int dstOffset, int len) throws IOException {
                if (position >= length) {
                    return -1;
                }
                int n = (int) Math.min(len, length - position);
                runs.read(dev, clusterSize, position, dst, dstOffset, n);
                return n;
            }

            @Override
            public long size() {
                return length;
            }

            @Override
            public void close() {
            }
        };
    }

    @Override
    public InputStream open(FsEntry file) throws IOException {
        Record rec = record(file.id);
        if (rec == null) {
            throw new IOException("مش قادر أقرا الملف ده");
        }
        List<Attr> extents = dataExtents(rec);
        if (extents.isEmpty()) {
            return new ByteArrayInputStream(new byte[0]);
        }
        Attr first = extents.get(0);
        if (!first.nonResident) {
            return new ByteArrayInputStream(first.resident());
        }
        for (Attr a : extents) {
            if ((a.flags & 0x0001) != 0) {
                throw new IOException("الملفات المضغوطة على NTFS مش مدعومة لحد دلوقتي");
            }
        }
        long size = 0;
        for (Attr a : extents) {
            size = Math.max(size, a.dataSize);
        }
        if (extents.size() == 1) {
            return new RunListInputStream(first.runs, size, clusterSize, dev);
        }
        List<RunList> parts = new ArrayList<>();
        for (Attr a : extents) {
            if (a.runs != null) {
                parts.add(a.runs);
            }
        }
        return new RunListInputStream(RunList.concat(parts), size, clusterSize, dev);
    }

    /** The unnamed $DATA extents of a record, including ones listed in an $ATTRIBUTE_LIST. */
    private List<Attr> dataExtents(Record rec) throws IOException {
        List<Attr> out = new ArrayList<>();
        for (Attr a : rec.attrs) {
            if (a.type == ATTR_DATA && a.name.isEmpty()) {
                out.add(a);
            }
        }
        Attr list = rec.firstAttr(ATTR_ATTRIBUTE_LIST);
        if (list != null) {
            byte[] data;
            if (!list.nonResident) {
                data = list.resident();
            } else if (list.runs != null) {
                long size = Math.min(list.dataSize, 1024 * 1024);
                data = new byte[(int) size];
                list.runs.read(dev, clusterSize, 0, data, 0, data.length);
            } else {
                data = new byte[0];
            }
            int off = 0;
            while (off + 26 <= data.length) {
                int type = (int) Bytes.u32(data, off);
                int len = Bytes.u16(data, off + 4);
                if (len < 26 || off + len > data.length) {
                    break;
                }
                int attrNameLen = data[off + 6] & 0xFF;
                long baseRef = Bytes.u64(data, off + 16) & 0xFFFFFFFFFFFFL;
                int id = Bytes.u16(data, off + 24);
                if (type == ATTR_DATA && attrNameLen == 0 && baseRef != rec.number) {
                    Record ext = record(baseRef);
                    if (ext != null) {
                        for (Attr a : ext.attrs) {
                            if (a.type == ATTR_DATA && a.id == id && a.name.isEmpty()) {
                                out.add(a);
                            }
                        }
                    }
                }
                off += len;
            }
        }
        if (out.size() > 1) {
            java.util.Collections.sort(out, new java.util.Comparator<Attr>() {
                @Override
                public int compare(Attr x, Attr y) {
                    return Long.compare(x.lowestVcn, y.lowestVcn);
                }
            });
        }
        return out;
    }

    static boolean applyFixup(byte[] rec, int sectorSize, int usaOffset, int usaCount) {
        if (usaOffset < 0 || usaCount <= 0 || usaOffset + usaCount * 2 > rec.length) {
            return false;
        }
        // The update sequence number is two bytes, and the last two bytes of every
        // sector carry both of them; comparing them as one byte rejects every real
        // record whose USN is above 0xFF.
        int usn0 = rec[usaOffset] & 0xFF;
        int usn1 = rec[usaOffset + 1] & 0xFF;
        for (int i = 1; i < usaCount; i++) {
            int pos = i * sectorSize - 2;
            if (pos < 0 || pos + 1 >= rec.length) {
                return false;
            }
            if ((rec[pos] & 0xFF) != usn0 || (rec[pos + 1] & 0xFF) != usn1) {
                return false;
            }
            rec[pos] = rec[usaOffset + i * 2];
            rec[pos + 1] = rec[usaOffset + i * 2 + 1];
        }
        return true;
    }

    static final class Record {
        final long number;
        final boolean valid;
        final int flags;
        final List<Attr> attrs = new ArrayList<>();

        Record(long number, byte[] raw, int sectorSize) {
            this.number = number;
            boolean ok = Bytes.matches(raw, 0, "FILE");
            if (ok) {
                int usaOffset = Bytes.u16(raw, 4);
                int usaCount = Bytes.u16(raw, 6);
                ok = applyFixup(raw, sectorSize, usaOffset, usaCount);
            }
            this.valid = ok;
            this.flags = ok ? Bytes.u16(raw, 22) : 0;
            if (!ok) {
                return;
            }
            int off = Bytes.u16(raw, 20);
            while (off + 8 <= raw.length) {
                int type = (int) Bytes.u32(raw, off);
                if (type == -1 || type == 0) {
                    break;
                }
                int len = (int) Bytes.u32(raw, off + 4);
                if (len < 24 || off + len > raw.length) {
                    break;
                }
                attrs.add(new Attr(raw, off, len));
                off += len;
            }
        }

        Attr firstAttr(int type) {
            for (Attr a : attrs) {
                if (a.type == type) {
                    return a;
                }
            }
            return null;
        }

        boolean isDirectory() {
            return (flags & 0x0002) != 0;
        }
    }

    static final class Attr {
        final int offset;
        final int type;
        final boolean nonResident;
        final int flags;
        final int id;
        final String name;
        final byte[] value;
        final int valueOffset;
        final int valueStart;
        final int valueLength;
        final RunList runs;
        final long dataSize;
        final long lowestVcn;

        Attr(byte[] raw, int off, int len) {
            offset = off;
            type = (int) Bytes.u32(raw, off);
            nonResident = (raw[off + 8] & 0xFF) != 0;
            int nameLen = raw[off + 9] & 0xFF;
            int nameOff = Bytes.u16(raw, off + 10);
            flags = Bytes.u16(raw, off + 12);
            id = Bytes.u16(raw, off + 14);
            name = nameLen > 0 && off + nameOff + nameLen * 2 <= raw.length
                    ? Bytes.utf16le(raw, off + nameOff, nameLen)
                    : "";
            if (!nonResident) {
                int vl = (int) Bytes.u32(raw, off + 16);
                int vo = Bytes.u16(raw, off + 20);
                int vs = off + vo;
                if (vl < 0 || vs < 0 || vs + vl > raw.length) {
                    valueLength = 0;
                    valueOffset = 0;
                    valueStart = 0;
                } else {
                    valueLength = vl;
                    valueOffset = vo;
                    valueStart = vs;
                }
                value = raw;
                runs = null;
                dataSize = valueLength;
                lowestVcn = 0;
            } else if (off + 56 <= raw.length) {
                lowestVcn = Bytes.u64(raw, off + 16);
                int runOff = Bytes.u16(raw, off + 32);
                dataSize = Bytes.u64(raw, off + 48);
                runs = (runOff > 0 && off + runOff <= off + len)
                        ? RunList.decode(raw, off + runOff, off + len)
                        : new RunList();
                value = null;
                valueOffset = 0;
                valueStart = 0;
                valueLength = 0;
            } else {
                lowestVcn = 0;
                dataSize = 0;
                runs = new RunList();
                value = null;
                valueOffset = 0;
                valueStart = 0;
                valueLength = 0;
            }
        }

        byte[] resident() {
            byte[] out = new byte[valueLength];
            if (valueLength > 0 && value != null) {
                System.arraycopy(value, valueStart, out, 0, valueLength);
            }
            return out;
        }
    }

    /** Streams a non-resident attribute through its run list. */
    static final class RunListInputStream extends InputStream {
        private final RunList runs;
        private final long size;
        private final int clusterSize;
        private final BlockDevice dev;
        private long position;
        private byte[] buffer;
        private int bufferPos;
        private int bufferLen;

        RunListInputStream(RunList runs, long size, int clusterSize, BlockDevice dev) {
            this.runs = runs;
            this.size = size;
            this.clusterSize = clusterSize;
            this.dev = dev;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n <= 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (position >= size) {
                return -1;
            }
            if (buffer == null || bufferPos >= bufferLen) {
                long left = size - position;
                int chunk = (int) Math.min(left, 256 * 1024);
                buffer = new byte[chunk];
                runs.read(dev, clusterSize, position, buffer, 0, chunk);
                bufferPos = 0;
                bufferLen = chunk;
            }
            int n = Math.min(len, bufferLen - bufferPos);
            n = (int) Math.min(n, size - position);
            System.arraycopy(buffer, bufferPos, b, off, n);
            bufferPos += n;
            position += n;
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = 0;
            byte[] junk = new byte[8192];
            while (skipped < n) {
                int got = read(junk, 0, (int) Math.min(junk.length, n - skipped));
                if (got <= 0) {
                    break;
                }
                skipped += got;
            }
            return skipped;
        }
    }
}
