package com.soultechnologies.soulread.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Read-only exFAT. */
public final class ExFatFs implements WritableFs {
    private static final int MAX_DIRECTORY_BYTES = 32 * 1024 * 1024;

    private final BlockDevice dev;
    private final BlockReader reader;
    private final int bytesPerSector;
    private final int sectorsPerCluster;
    private final int clusterSize;
    private final long fatOffsetSector;
    private final long clusterHeapSector;
    private final long clusterCount;
    private final long rootCluster;
    private final int percentInUse;
    private final String label;
    private final Map<Long, byte[]> fatCache = new LinkedHashMap<Long, byte[]>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, byte[]> eldest) {
            return size() > 32;
        }
    };

    public ExFatFs(BlockDevice dev) throws IOException {
        this.dev = dev;
        this.reader = new BlockReader(dev);
        byte[] b = new byte[512];
        reader.readBytes(0, b, 0, 512);
        if (!Bytes.matches(b, 3, "EXFAT   ")) {
            throw new IOException("not an exFAT volume");
        }
        int sectorShift = Bytes.u8(b, 108);
        int clusterShift = Bytes.u8(b, 109);
        if (sectorShift < 9 || sectorShift > 12 || clusterShift > 25 - sectorShift) {
            throw new IOException("bad exFAT geometry");
        }
        bytesPerSector = 1 << sectorShift;
        sectorsPerCluster = 1 << clusterShift;
        clusterSize = bytesPerSector * sectorsPerCluster;
        fatOffsetSector = Bytes.u32(b, 80);
        clusterHeapSector = Bytes.u32(b, 88);
        clusterCount = Bytes.u32(b, 92);
        rootCluster = Bytes.u32(b, 96);
        percentInUse = Bytes.u8(b, 112);
        label = readLabel();
        if (clusterCount <= 0 || rootCluster < 2) {
            throw new IOException("exFAT volume has no clusters");
        }
    }

    private String readLabel() {
        try {
            for (long c : chain(rootCluster)) {
                byte[] buf = new byte[clusterSize];
                dev.read(clusterToSector(c), buf, 0, clusterSize);
                for (int off = 0; off + 32 <= buf.length; off += 32) {
                    int type = buf[off] & 0xFF;
                    if (type == 0x00) {
                        return "";
                    }
                    if (type == 0x83) {
                        int len = buf[off + 1] & 0xFF;
                        if (len > 11) {
                            len = 11;
                        }
                        String s = Bytes.utf16le(buf, off + 2, len).trim();
                        return s;
                    }
                    if (type == 0x85 || type == 0xC0 || type == 0xC1) {
                        // files can come before the label in a dirty root; keep looking
                        continue;
                    }
                }
                return "";
            }
        } catch (IOException e) {
            return "";
        }
        return "";
    }

    @Override
    public String typeName() {
        return "exFAT";
    }

    @Override
    public String label() {
        return label;
    }

    @Override
    public long totalBytes() {
        return clusterCount * clusterSize;
    }

    @Override
    public long freeBytes() {
        if (percentInUse < 0 || percentInUse > 100) {
            return -1;
        }
        return totalBytes() * (100 - percentInUse) / 100;
    }

    private long clusterToSector(long cluster) {
        return clusterHeapSector + (cluster - 2) * sectorsPerCluster;
    }

    private List<Long> chain(long startCluster) throws IOException {
        List<Long> out = new ArrayList<>();
        long c = startCluster;
        int guard = 0;
        while (c >= 2 && c < clusterCount + 2) {
            out.add(c);
            if (++guard > clusterCount + 2) {
                throw new IOException("exFAT cluster chain loops");
            }
            c = nextCluster(c);
        }
        return out;
    }

    private long nextCluster(long cluster) throws IOException {
        long byteOffset = fatOffsetSector * bytesPerSector + cluster * 4L;
        long index = byteOffset / 4096;
        byte[] chunk = fatCache.get(index);
        if (chunk == null) {
            byte[] buf = new byte[4096];
            reader.readBytes(index * 4096, buf, 0, 4096);
            fatCache.put(index, buf);
            chunk = buf;
        }
        long value = Bytes.u32(chunk, (int) (byteOffset % 4096));
        if (value >= 0xFFFFFFF7L) {
            return -1;
        }
        return value;
    }

    private byte[] readDirectory(long startCluster) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (long c : chain(startCluster)) {
            byte[] buf = new byte[clusterSize];
            dev.read(clusterToSector(c), buf, 0, clusterSize);
            out.write(buf, 0, buf.length);
            if (out.size() > MAX_DIRECTORY_BYTES) {
                throw new IOException("directory is too large to list");
            }
        }
        return out.toByteArray();
    }

    @Override
    public List<FsEntry> list(FsEntry dir) throws IOException {
        long start = dir == null ? rootCluster : dir.id;
        if (dir != null && !dir.directory) {
            throw new IOException("not a directory: " + dir.name);
        }
        if (start < 2) {
            return new ArrayList<>();
        }
        byte[] data = readDirectory(start);
        List<FsEntry> out = new ArrayList<>();
        int i = 0;
        while (i + 32 <= data.length) {
            int type = data[i] & 0xFF;
            if (type == 0x00) {
                // a free slot, not the end: a folder that grew has zeros before later entries
                i += 32;
                continue;
            }
            if (type != 0x85) {
                i += 32;
                continue;
            }
            int secondaryCount = data[i + 1] & 0xFF;
            int attr = Bytes.u16(data, i + 4);
            int modified = (int) Bytes.u32(data, i + 12);
            StringBuilder name = new StringBuilder();
            int nameLength = 0;
            long firstCluster = 0;
            long dataLength = 0;
            long validLength = 0;
            boolean noFatChain = false;
            for (int s = 1; s <= secondaryCount && i + s * 32 + 32 <= data.length; s++) {
                int off = i + s * 32;
                int t = data[off] & 0xFF;
                if (t == 0xC0) {
                    nameLength = data[off + 3] & 0xFF;
                    noFatChain = (data[off + 1] & 0x02) != 0;
                    validLength = Bytes.u64(data, off + 8);
                    firstCluster = Bytes.u32(data, off + 20);
                    dataLength = Bytes.u64(data, off + 24);
                } else if (t == 0xC1) {
                    if (name.length() < nameLength) {
                        int chars = Math.min(15, nameLength - name.length());
                        name.append(Bytes.utf16le(data, off + 2, chars));
                    }
                }
            }
            i += (secondaryCount + 1) * 32;
            String entryName = name.toString();
            if (entryName.isEmpty()) {
                continue;
            }
            boolean isDir = (attr & 0x10) != 0;
            long size = isDir ? 0 : Math.min(dataLength, Long.MAX_VALUE);
            int entryFlags = noFatChain ? 2 : 0;
            FsEntry listed = new FsEntry(entryName, isDir, size, exfatTime(modified), firstCluster, entryFlags);
            listed.parent = dir;
            out.add(listed);
            if (validLength > dataLength) {
                // the copy reads dataLength bytes; anything past validLength is undefined
            }
        }
        return out;
    }

    private static long exfatTime(int packed) {
        if (packed == 0) {
            return 0L;
        }
        int second = packed & 0x1F;
        int minute = (packed >> 5) & 0x3F;
        int hour = (packed >> 11) & 0x1F;
        int day = (packed >> 16) & 0x1F;
        int month = (packed >> 21) & 0x0F;
        int year = 1980 + ((packed >> 25) & 0x7F);
        if (month < 1 || month > 12 || day < 1 || day > 31) {
            return 0L;
        }
        Calendar c = Calendar.getInstance();
        c.clear();
        c.set(year, month - 1, day, hour, minute, second);
        return c.getTimeInMillis();
    }

    @Override
    public RandomAccess randomAccess(FsEntry file) throws IOException {
        final long first = file.id;
        final long size = file.size;
        final boolean contiguous = (file.flags & 2) != 0;
        final java.util.List<Long> chain = contiguous || first < 2 ? null : chain(first);
        return new RandomAccess() {
            @Override
            public int readAt(long position, byte[] dst, int dstOffset, int length) throws IOException {
                if (position >= size) {
                    return -1;
                }
                int left = (int) Math.min(length, size - position);
                int done = 0;
                long pos = position;
                while (done < left) {
                    long index = pos / clusterSize;
                    int within = (int) (pos % clusterSize);
                    long cluster;
                    if (contiguous) {
                        cluster = first + index;
                    } else if (chain != null && index < chain.size()) {
                        cluster = chain.get((int) index);
                    } else {
                        break;
                    }
                    int n = Math.min(left - done, clusterSize - within);
                    reader.readBytes(clusterToSector(cluster) * (long) dev.blockSize() + within,
                            dst, dstOffset + done, n);
                    pos += n;
                    done += n;
                }
                return done;
            }

            @Override
            public long size() {
                return size;
            }

            @Override
            public void close() {
            }
        };
    }

    public InputStream open(FsEntry file) throws IOException {
        if (file.directory) {
            throw new IOException("cannot open a directory as a file: " + file.name);
        }
        return new ExFatInputStream(this, file.id, file.size, (file.flags & 2) == 0);
    }


    // ---------------------------------------------------------------- writing

    private long bitmapStartCluster = -1;
    private long bitmapLength;
    private java.util.List<Long> bitmapClusters;
    private int[] upcase;
    private long freeHint = 2;

    public boolean writable() {
        return dev.writable();
    }

    public String writeRefusal() {
        return dev.writable() ? null : "the drive is open read-only";
    }

    /** Reads the allocation bitmap's location and the upcase table the name hash needs. */
    private void loadWriteStructures() throws IOException {
        if (bitmapClusters != null) {
            return;
        }
        byte[] root = readDirectory(rootCluster);
        bitmapStartCluster = -1;
        long upcaseCluster = -1;
        long upcaseLength = 0;
        for (int i = 0; i + 32 <= root.length; i += 32) {
            int type = root[i] & 0xFF;
            if (type == 0x81 && bitmapStartCluster < 0) {
                bitmapStartCluster = Bytes.u32(root, i + 20);
                bitmapLength = Bytes.u64(root, i + 24);
            } else if (type == 0x82 && upcaseCluster < 0) {
                upcaseCluster = Bytes.u32(root, i + 20);
                upcaseLength = Bytes.u64(root, i + 24);
            }
        }
        if (bitmapStartCluster < 2) {
            throw new IOException("this exFAT volume has no allocation bitmap");
        }
        bitmapClusters = chain(bitmapStartCluster);
        if (upcaseCluster >= 2) {
            upcase = loadUpcase(upcaseCluster, upcaseLength);
        }
    }

    private int[] loadUpcase(long startCluster, long length) throws IOException {
        byte[] raw = readStream(startCluster, (int) Math.min(length, 128 * 1024));
        int[] table = new int[65536];
        int index = 0;
        for (int c = 0; c < 65536 && index + 1 < raw.length / 2; c++) {
            int v = Bytes.u16(raw, index * 2);
            index++;
            if (v == 0xFFFF && index + 1 < raw.length / 2) {
                int count = Bytes.u16(raw, index * 2);
                index++;
                for (int k = 0; k < count && c < 65536; k++, c++) {
                    table[c] = c;
                }
                c--;
            } else {
                table[c] = v;
            }
        }
        return table;
    }

    private byte[] readStream(long startCluster, int length) throws IOException {
        byte[] out = new byte[length];
        int done = 0;
        for (long c : chain(startCluster)) {
            if (done >= length) {
                break;
            }
            byte[] buf = new byte[clusterSize];
            dev.read(clusterToSector(c), buf, 0, clusterSize);
            int n = Math.min(clusterSize, length - done);
            System.arraycopy(buf, 0, out, done, n);
            done += n;
        }
        return out;
    }

    private boolean bitGet(long clusterIndex) throws IOException {
        long bit = clusterIndex - 2;
        long byteOffset = bit / 8;
        byte[] b = bitmapByte(byteOffset, 1);
        return (b[0] & (1 << (bit % 8))) != 0;
    }

    private void bitSet(long clusterIndex, boolean value) throws IOException {
        long bit = clusterIndex - 2;
        long byteOffset = bit / 8;
        byte[] b = bitmapByte(byteOffset, 1);
        if (value) {
            b[0] |= (byte) (1 << (bit % 8));
        } else {
            b[0] &= (byte) ~(1 << (bit % 8));
        }
        writeBitmapByte(byteOffset, b);
    }

    private byte[] bitmapByte(long offset, int length) throws IOException {
        byte[] out = new byte[length];
        long clusterIndex = offset / clusterSize;
        int within = (int) (offset % clusterSize);
        int done = 0;
        while (done < length) {
            if (clusterIndex >= bitmapClusters.size()) {
                throw new IOException("the allocation bitmap is shorter than the volume");
            }
            byte[] buf = new byte[clusterSize];
            dev.read(clusterToSector(bitmapClusters.get((int) clusterIndex)), buf, 0, clusterSize);
            int n = Math.min(length - done, clusterSize - within);
            System.arraycopy(buf, within, out, done, n);
            done += n;
            within = 0;
            clusterIndex++;
        }
        return out;
    }

    private void writeBitmapByte(long offset, byte[] data) throws IOException {
        long clusterIndex = offset / clusterSize;
        int within = (int) (offset % clusterSize);
        if (clusterIndex >= bitmapClusters.size()) {
            throw new IOException("the allocation bitmap is shorter than the volume");
        }
        long sector = clusterToSector(bitmapClusters.get((int) clusterIndex)) + within / bytesPerSector;
        int inSector = within % bytesPerSector;
        byte[] buf = new byte[bytesPerSector];
        dev.read(sector, buf, 0, bytesPerSector);
        buf[inSector] = data[0];
        dev.write(sector, buf, 0, bytesPerSector);
    }

    /** Finds a run of free clusters and marks it used. */
    private long allocRun(long count) throws IOException {
        loadWriteStructures();
        long total = clusterCount + 2;
        long runStart = -1;
        long runLength = 0;
        for (long c = Math.max(2, freeHint); c < total; c++) {
            if (bitGet(c)) {
                runStart = -1;
                runLength = 0;
                continue;
            }
            if (runStart < 0) {
                runStart = c;
            }
            runLength++;
            if (runLength >= count) {
                for (long k = 0; k < count; k++) {
                    bitSet(runStart + k, true);
                    zeroClusterEx(runStart + k);
                }
                freeHint = runStart + count;
                return runStart;
            }
        }
        // one more pass from the start, in case the free space is below the hint
        runStart = -1;
        runLength = 0;
        for (long c = 2; c < Math.max(2, freeHint); c++) {
            if (bitGet(c)) {
                runStart = -1;
                runLength = 0;
                continue;
            }
            if (runStart < 0) {
                runStart = c;
            }
            runLength++;
            if (runLength >= count) {
                for (long k = 0; k < count; k++) {
                    bitSet(runStart + k, true);
                    zeroClusterEx(runStart + k);
                }
                return runStart;
            }
        }
        throw new IOException("the drive has no free space for " + count + " clusters");
    }

    private void zeroClusterEx(long cluster) throws IOException {
        byte[] zeros = new byte[clusterSize];
        dev.write(clusterToSector(cluster), zeros, 0, clusterSize);
    }

    private void freeRun(long startCluster, long count) throws IOException {
        loadWriteStructures();
        for (long k = 0; k < count; k++) {
            bitSet(startCluster + k, false);
        }
    }

    private int upcaseOf(int c) {
        if (upcase == null || c < 0 || c > 0xFFFF) {
            return c;
        }
        return upcase[c];
    }

    /**
     * The exFAT name hash, byte by byte: rotate, add the low byte of the upcased character,
     * rotate, add the high byte. This is the form the kernel, mkfs.exfat and fsck.exfat all
     * agree on, and a file whose hash does not match cannot be opened by name.
     */
    private int nameHash(String name) {
        int hash = 0;
        for (int i = 0; i < name.length(); i++) {
            int c = upcaseOf(name.charAt(i));
            hash = ((hash << 15) | (hash >>> 1)) + (c & 0xFF);
            hash &= 0xFFFF;
            hash = ((hash << 15) | (hash >>> 1)) + ((c >>> 8) & 0xFF);
            hash &= 0xFFFF;
        }
        return hash;
    }

    private static int setChecksum(byte[] entries, int count) {
        return setChecksumAt(entries, 0, count);
    }

    private static int setChecksumAt(byte[] entries, int at, int count) {
        int sum = 0;
        for (int e = 0; e < count; e++) {
            for (int i = 0; i < 32; i++) {
                if (e == 0 && (i == 2 || i == 3)) {
                    continue;
                }
                sum = ((sum << 15) | (sum >>> 1)) + (entries[at + e * 32 + i] & 0xFF);
                sum &= 0xFFFF;
            }
        }
        return sum;
    }

    private byte[] buildEntrySet(String name, boolean directory, long firstCluster, long size) {
        int nameEntries = (name.length() + 14) / 15;
        byte[] out = new byte[(2 + nameEntries) * 32];
        int secondary = 1 + nameEntries;
        out[0] = (byte) 0x85;
        out[1] = (byte) secondary;
        out[4] = (byte) (directory ? 0x10 : 0x20);
        java.util.Calendar c = java.util.Calendar.getInstance();
        int packed = ((c.get(java.util.Calendar.SECOND) / 2) & 0x1F)
                | ((c.get(java.util.Calendar.MINUTE) & 0x3F) << 5)
                | ((c.get(java.util.Calendar.HOUR_OF_DAY) & 0x1F) << 11)
                | ((c.get(java.util.Calendar.DAY_OF_MONTH) & 0x1F) << 16)
                | (((c.get(java.util.Calendar.MONTH) + 1) & 0x0F) << 21)
                | (((c.get(java.util.Calendar.YEAR) - 1980) & 0x7F) << 25);
        put32(out, 8, packed);
        put32(out, 12, packed);
        put32(out, 16, packed);

        int stream = 32;
        out[stream] = (byte) 0xC0;
        out[stream + 1] = (byte) (directory ? 0x01 : 0x03);
        out[stream + 3] = (byte) (name.length() & 0xFF);
        int hash = nameHash(name);
        out[stream + 4] = (byte) (hash & 0xFF);
        out[stream + 5] = (byte) ((hash >> 8) & 0xFF);
        put64(out, stream + 8, size);
        put32(out, stream + 20, firstCluster);
        put64(out, stream + 24, size);

        for (int e = 0; e < nameEntries; e++) {
            int at = (2 + e) * 32;
            out[at] = (byte) 0xC1;
            for (int i = 0; i < 15; i++) {
                int idx = e * 15 + i;
                char ch = idx < name.length() ? name.charAt(idx) : 0;
                out[at + 2 + i * 2] = (byte) (ch & 0xFF);
                out[at + 3 + i * 2] = (byte) ((ch >> 8) & 0xFF);
            }
        }
        int sum = setChecksum(out, 2 + nameEntries);
        out[2] = (byte) (sum & 0xFF);
        out[3] = (byte) ((sum >> 8) & 0xFF);
        return out;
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

    private void addEntrySet(FsEntry dir, byte[] entries) throws IOException {
        long start = dir == null ? rootCluster : dir.id;
        byte[] data = readDirectory(start);
        boolean grew = false;
        int at = findFreeSlots(data, entries.length / 32);
        if (at < 0) {
            grew = true;
            long last = start;
            java.util.List<Long> chain = chain(start);
            if (!chain.isEmpty()) {
                last = chain.get(chain.size() - 1);
            }
            long extra = allocRun(1);
            setNext(last, extra);
            setNext(extra, -1);
            byte[] grown = new byte[data.length + clusterSize];
            System.arraycopy(data, 0, grown, 0, data.length);
            data = grown;
            at = data.length - clusterSize;
        }
        System.arraycopy(entries, 0, data, at, entries.length);
        java.util.List<Long> chain = chain(start);
        for (int i = 0; i < chain.size(); i++) {
            dev.write(clusterToSector(chain.get(i)), data, i * clusterSize, clusterSize);
        }
        if (grew) {
            // a folder that grew has to say so in the entry that points at it
            setDirectorySize(dir, (long) chain.size() * clusterSize);
        }
    }

    private int findFreeSlots(byte[] data, int slots) {
        int run = 0;
        int start = -1;
        for (int off = 0; off + 32 <= data.length; off += 32) {
            if (off % clusterSize == 0) {
                // an entry set must sit inside one cluster so it can be written in one go
                run = 0;
                start = -1;
            }
            int type = data[off] & 0xFF;
            if ((type & 0x80) == 0) {
                if (run == 0) {
                    start = off;
                }
                run++;
                if (run >= slots) {
                    return start;
                }
            } else {
                run = 0;
                start = -1;
            }
        }
        return -1;
    }

    /** Rewrites the size of a folder in the entry that points at it, checksum included. */
    private void setDirectorySize(FsEntry dir, long newSize) throws IOException {
        if (dir == null) {
            return;
        }
        long parentStart = dir.parent == null ? rootCluster : dir.parent.id;
        java.util.List<Long> clusters = chain(parentStart);
        byte[] data = readDirectory(parentStart);
        int i = 0;
        while (i + 64 <= data.length) {
            int type = data[i] & 0xFF;
            if (type != 0x85) {
                i += 32;
                continue;
            }
            int secondary = data[i + 1] & 0xFF;
            int setBytes = (1 + secondary) * 32;
            int stream = i + 32;
            if (stream + 32 <= data.length && (data[stream] & 0xFF) == 0xC0
                    && Bytes.u32(data, stream + 20) == dir.id) {
                put64(data, stream + 8, newSize);
                put64(data, stream + 24, newSize);
                int sum = setChecksumAt(data, i, 1 + secondary);
                data[i + 2] = (byte) (sum & 0xFF);
                data[i + 3] = (byte) ((sum >> 8) & 0xFF);
                int index = i / clusterSize;
                if (index < clusters.size()) {
                    dev.write(clusterToSector(clusters.get(index)), data, index * clusterSize, clusterSize);
                }
                return;
            }
            i += setBytes;
        }
    }

    private void setNext(long cluster, long next) throws IOException {
        long byteOffset = fatOffsetSector * bytesPerSector + cluster * 4L;
        long sector = byteOffset / bytesPerSector;
        int within = (int) (byteOffset % bytesPerSector);
        byte[] buf = new byte[bytesPerSector];
        dev.read(sector, buf, 0, bytesPerSector);
        long value = next < 0 ? 0xFFFFFFFFL : next;
        put32(buf, within, value);
        dev.write(sector, buf, 0, bytesPerSector);
        fatCache.clear();
    }

    public FsEntry createFile(FsEntry dir, String name, long size) throws IOException {
        if (!writable()) {
            throw new IOException(writeRefusal());
        }
        long clusters = size == 0 ? 0 : (size + clusterSize - 1) / clusterSize;
        long first = clusters == 0 ? 0 : allocRun(clusters);
        byte[] entries = buildEntrySet(name, false, first, size);
        addEntrySet(dir, entries);
        FsEntry entry = new FsEntry(name, false, size, System.currentTimeMillis(), first, 2);
        entry.parent = dir;
        return entry;
    }

    public FsEntry createDirectory(FsEntry dir, String name) throws IOException {
        if (!writable()) {
            throw new IOException(writeRefusal());
        }
        long cluster = allocRun(1);
        setNext(cluster, -1);
        byte[] entries = buildEntrySet(name, true, cluster, clusterSize);
        addEntrySet(dir, entries);
        FsEntry entry = new FsEntry(name, true, clusterSize, System.currentTimeMillis(), cluster);
        entry.parent = dir;
        return entry;
    }

    public java.io.OutputStream openWrite(FsEntry file) throws IOException {
        if (!writable()) {
            throw new IOException(writeRefusal());
        }
        final long first = file.id;
        return new java.io.OutputStream() {
            private long position;
            private final byte[] one = new byte[clusterSize];

            @Override
            public void write(int b) throws IOException {
                write(new byte[]{(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                int done = 0;
                while (done < len) {
                    int inCluster = (int) (position % clusterSize);
                    long cluster = first + position / clusterSize;
                    if (inCluster == 0) {
                        java.util.Arrays.fill(one, (byte) 0);
                        if (position > 0) {
                            dev.read(clusterToSector(cluster), one, 0, clusterSize);
                        }
                    }
                    int n = Math.min(len - done, clusterSize - inCluster);
                    System.arraycopy(b, off + done, one, inCluster, n);
                    if (inCluster + n == clusterSize || done + n == len) {
                        dev.write(clusterToSector(cluster), one, 0, clusterSize);
                    }
                    position += n;
                    done += n;
                }
            }
        };
    }

    public void delete(FsEntry dir, FsEntry entry) throws IOException {
        if (!writable()) {
            throw new IOException(writeRefusal());
        }
        if (entry.directory) {
            if (!list(entry).isEmpty()) {
                throw new IOException("the folder is not empty");
            }
        }
        long start = dir == null ? rootCluster : dir.id;
        byte[] data = readDirectory(start);
        for (int off = 0; off + 32 <= data.length; off += 32) {
            int type = data[off] & 0xFF;
            if (type == 0x00) {
                continue;
            }
            if (type != 0x85) {
                continue;
            }
            int secondary = data[off + 1] & 0xFF;
            StringBuilder name = new StringBuilder();
            long firstCluster = 0;
            long size = 0;
            for (int e = 1; e <= secondary; e++) {
                int at = off + e * 32;
                if (at + 32 > data.length) {
                    break;
                }
                int t = data[at] & 0xFF;
                if (t == 0xC0) {
                    firstCluster = Bytes.u32(data, at + 20);
                    size = Bytes.u64(data, at + 24);
                } else if (t == 0xC1) {
                    for (int i = 0; i < 15; i++) {
                        char ch = (char) Bytes.u16(data, at + 2 + i * 2);
                        if (ch != 0) {
                            name.append(ch);
                        }
                    }
                }
            }
            if (name.toString().equals(entry.name)) {
                for (int e = 0; e <= secondary; e++) {
                    int at = off + e * 32;
                    if (at + 32 <= data.length) {
                        data[at] = (byte) (data[at] & 0x7F);
                    }
                }
                java.util.List<Long> chain = chain(start);
                for (int i = 0; i < chain.size(); i++) {
                    dev.write(clusterToSector(chain.get(i)), data, i * clusterSize, clusterSize);
                }
                if (firstCluster >= 2) {
                    long clusters = entry.directory ? 1 : (size + clusterSize - 1) / clusterSize;
                    freeRun(firstCluster, clusters);
                }
                return;
            }
        }
        throw new IOException("could not find " + entry.name + " to delete it");
    }

    /** Streams an exFAT file, contiguous or FAT-chained. */
    static final class ExFatInputStream extends InputStream {
        private final ExFatFs fs;
        private final long size;
        private final boolean chained;
        private long position;
        private long nextCluster;
        private int clustersRead;
        private byte[] buffer;
        private int bufferPos;
        private int bufferLen;

        ExFatInputStream(ExFatFs fs, long startCluster, long size, boolean chained) {
            this.fs = fs;
            this.size = size;
            this.chained = chained;
            this.nextCluster = startCluster;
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
                if (!fill()) {
                    return -1;
                }
            }
            int n = Math.min(len, bufferLen - bufferPos);
            n = (int) Math.min(n, size - position);
            System.arraycopy(buffer, bufferPos, b, off, n);
            bufferPos += n;
            position += n;
            return n;
        }

        private boolean fill() throws IOException {
            long current = nextCluster;
            if (current < 2 || current >= fs.clusterCount + 2) {
                return false;
            }
            if (++clustersRead > fs.clusterCount + 2) {
                throw new IOException("exFAT cluster chain loops");
            }
            buffer = new byte[fs.clusterSize];
            fs.dev.read(fs.clusterToSector(current), buffer, 0, buffer.length);
            bufferPos = 0;
            bufferLen = buffer.length;
            nextCluster = chained ? fs.nextCluster(current) : current + 1;
            return true;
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
