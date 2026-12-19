package com.soultechnologies.soulread.core;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Read-only FAT12, FAT16 and FAT32. */
public final class FatFs implements Fs {
    private static final int FAT12 = 12;
    private static final int FAT16 = 16;
    private static final int FAT32 = 32;
    private static final int MAX_DIRECTORY_BYTES = 32 * 1024 * 1024;

    private final BlockDevice dev;
    private final BlockReader reader;
    private final int bytesPerSector;
    private final int sectorsPerCluster;
    private final int clusterSize;
    private final int fatType;
    private final long reservedSectors;
    private final long numFats;
    private final long fatSizeSectors;
    private final long rootEntryCount;
    private final long rootDirSectors;
    private final long fatStartSector;
    private final long rootDirStartSector;
    private final long firstDataSector;
    private final long clusterCount;
    private final long rootCluster;
    private final long fsInfoSector;
    private final String label;
    private final Map<Long, byte[]> fatCache = new LinkedHashMap<Long, byte[]>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, byte[]> eldest) {
            return size() > 32;
        }
    };

    public FatFs(BlockDevice dev) throws IOException {
        this.dev = dev;
        this.reader = new BlockReader(dev);
        byte[] b = new byte[512];
        reader.readBytes(0, b, 0, 512);

        bytesPerSector = Bytes.u16(b, 11);
        sectorsPerCluster = Bytes.u8(b, 13);
        reservedSectors = Bytes.u16(b, 14);
        numFats = Bytes.u8(b, 16);
        rootEntryCount = Bytes.u16(b, 17);
        long totalSectors = Bytes.u16(b, 19);
        long fatSize = Bytes.u16(b, 22);
        if (totalSectors == 0) {
            totalSectors = Bytes.u32(b, 32);
        }
        if (fatSize == 0) {
            fatSize = Bytes.u32(b, 36);
        }
        if (bytesPerSector < 512 || bytesPerSector > 4096 || Integer.bitCount(bytesPerSector) != 1) {
            throw new IOException("bad FAT sector size " + bytesPerSector);
        }
        if (sectorsPerCluster == 0 || Integer.bitCount(sectorsPerCluster) != 1) {
            throw new IOException("bad FAT cluster size");
        }
        clusterSize = bytesPerSector * sectorsPerCluster;
        fatSizeSectors = fatSize;
        rootDirSectors = (rootEntryCount * 32 + bytesPerSector - 1) / bytesPerSector;
        fatStartSector = reservedSectors;
        rootDirStartSector = reservedSectors + numFats * fatSizeSectors;
        firstDataSector = rootDirStartSector + rootDirSectors;
        clusterCount = sectorsPerCluster == 0 ? 0 : (totalSectors - firstDataSector) / sectorsPerCluster;
        if (fatSize == 0 || rootEntryCount == 0) {
            // the FAT32 signature: no 16-bit FAT size and no fixed root directory
            fatType = FAT32;
        } else if (clusterCount < 4085) {
            fatType = FAT12;
        } else {
            fatType = FAT16;
        }
        rootCluster = fatType == FAT32 ? (Bytes.u32(b, 44) & 0x0FFFFFFFL) : 0;
        fsInfoSector = fatType == FAT32 ? Bytes.u16(b, 48) : 0;
        String l = fatType == FAT32 ? Bytes.ascii(b, 71, 11) : Bytes.ascii(b, 43, 11);
        label = cleanLabel(l);
        if (clusterCount <= 0) {
            throw new IOException("FAT volume has no data clusters");
        }
    }

    private static String cleanLabel(String raw) {
        String s = raw.replace('\u0000', ' ').trim();
        if (s.equals("NO NAME") || s.equals("NO NAME    ")) {
            return "";
        }
        return s;
    }

    @Override
    public String typeName() {
        return fatType == FAT12 ? "FAT12" : fatType == FAT16 ? "FAT16" : "FAT32";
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
        if (fatType != FAT32) {
            return -1;
        }
        try {
            byte[] s = new byte[bytesPerSector];
            reader.readBytes(fsInfoSector * bytesPerSector, s, 0, bytesPerSector);
            if (Bytes.u32(s, 0) != 0x41615252L) {
                return -1;
            }
            long free = Bytes.u32(s, 488);
            if (free == 0xFFFFFFFFL) {
                return -1;
            }
            return free * clusterSize;
        } catch (IOException e) {
            return -1;
        }
    }

    @Override
    public List<FsEntry> list(FsEntry dir) throws IOException {
        byte[] data;
        if (dir == null) {
            if (fatType == FAT32) {
                data = readChain(rootCluster, -1);
            } else {
                data = reader.readBytes(rootDirStartSector * bytesPerSector, (int) (rootDirSectors * bytesPerSector));
            }
        } else {
            if (!dir.directory) {
                throw new IOException("not a directory: " + dir.name);
            }
            if (dir.id == 0) {
                return new ArrayList<>();
            }
            data = readChain(dir.id, -1);
        }
        return parseDirectory(data);
    }

    private List<FsEntry> parseDirectory(byte[] data) {
        List<FsEntry> out = new ArrayList<>();
        StringBuilder lfn = null;
        int lfnChecksum = -1;
        for (int off = 0; off + 32 <= data.length; off += 32) {
            int first = data[off] & 0xFF;
            if (first == 0x00) {
                break;
            }
            if (first == 0xE5) {
                lfn = null;
                continue;
            }
            int attr = data[off + 11] & 0xFF;
            if ((attr & 0x3F) == 0x0F) {
                int seq = first & 0x1F;
                if ((first & 0x40) != 0) {
                    lfn = new StringBuilder();
                    lfnChecksum = data[off + 13] & 0xFF;
                }
                if (lfn == null || seq == 0) {
                    continue;
                }
                StringBuilder part = new StringBuilder(13);
                for (int i = 0; i < 5; i++) {
                    part.append((char) Bytes.u16(data, off + 1 + i * 2));
                }
                for (int i = 0; i < 6; i++) {
                    part.append((char) Bytes.u16(data, off + 14 + i * 2));
                }
                for (int i = 0; i < 2; i++) {
                    part.append((char) Bytes.u16(data, off + 28 + i * 2));
                }
                lfn.insert(0, part);
                continue;
            }
            if ((attr & 0x08) != 0 && (attr & 0x10) == 0) {
                // volume label entry
                lfn = null;
                continue;
            }
            String shortName = shortName(data, off);
            String name;
            if (lfn != null) {
                // The long name is what the file is called; the 8.3 alias is a fallback
                // for entries whose long-name set is damaged. Some tools write short
                // names as raw UTF-8, so a checksum mismatch is not enough to drop it.
                String longName = trimLfn(lfn.toString());
                name = longName.isEmpty() ? shortName : longName;
            } else {
                name = shortName;
            }
            lfn = null;
            if (name.equals(".") || name.equals("..") || name.isEmpty()) {
                continue;
            }
            long cluster = Bytes.u16(data, off + 26);
            if (fatType == FAT32) {
                cluster |= (Bytes.u16(data, off + 20) << 16) & 0x0FFFFFF0L;
            }
            boolean isDir = (attr & 0x10) != 0;
            long size = Bytes.u32(data, off + 28);
            out.add(new FsEntry(name, isDir, size, modified(data, off), cluster));
        }
        return out;
    }

    private static String trimLfn(String raw) {
        int end = raw.length();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\u0000' || c == '\uffff') {
                end = i;
                break;
            }
        }
        return raw.substring(0, end);
    }

    private static int shortNameChecksum(byte[] data, int off) {
        int sum = 0;
        for (int i = 0; i < 11; i++) {
            sum = (((sum & 1) << 7) + (sum >> 1) + (data[off + i] & 0xFF)) & 0xFF;
        }
        return sum;
    }

    private static String shortName(byte[] data, int off) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            char c = (char) (data[off + i] & 0xFF);
            if (c == ' ') {
                break;
            }
            sb.append(c);
        }
        StringBuilder ext = new StringBuilder();
        for (int i = 8; i < 11; i++) {
            char c = (char) (data[off + i] & 0xFF);
            if (c == ' ') {
                break;
            }
            ext.append(c);
        }
        if (ext.length() > 0) {
            sb.append('.').append(ext);
        }
        int nt = data[off + 12] & 0xFF;
        if ((nt & 0x08) != 0) {
            for (int i = 0; i < sb.length(); i++) {
                char c = sb.charAt(i);
                if (c >= 'a' && c <= 'z') {
                    sb.setCharAt(i, Character.toUpperCase(c));
                }
            }
        } else if ((nt & 0x10) != 0) {
            for (int i = 0; i < sb.length(); i++) {
                char c = sb.charAt(i);
                if (c >= 'A' && c <= 'Z') {
                    sb.setCharAt(i, Character.toLowerCase(c));
                }
            }
        }
        return sb.toString();
    }

    private static long modified(byte[] data, int off) {
        int time = Bytes.u16(data, off + 22);
        int date = Bytes.u16(data, off + 24);
        if (date == 0) {
            return 0L;
        }
        int year = 1980 + ((date >> 9) & 0x7F);
        int month = (date >> 5) & 0x0F;
        int day = date & 0x1F;
        int hour = (time >> 11) & 0x1F;
        int minute = (time >> 5) & 0x3F;
        int second = (time & 0x1F) * 2;
        if (month < 1 || month > 12 || day < 1 || day > 31) {
            return 0L;
        }
        Calendar c = Calendar.getInstance();
        c.clear();
        c.set(year, month - 1, day, hour, minute, second);
        return c.getTimeInMillis();
    }

    @Override
    public InputStream open(FsEntry file) throws IOException {
        if (file.directory) {
            throw new IOException("cannot open a directory as a file: " + file.name);
        }
        return new ChainInputStream(this, file.id, file.size);
    }

    /** Reads a whole cluster chain, or up to {@code limit} bytes when positive. */
    byte[] readChain(long startCluster, long limit) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        long cluster = startCluster;
        int guard = 0;
        long maxClusters = clusterCount + 2;
        while (cluster >= 2 && cluster < maxClusters) {
            if (limit > 0 && out.size() >= limit) {
                break;
            }
            byte[] buf = new byte[clusterSize];
            dev.read(clusterToSector(cluster), buf, 0, clusterSize);
            int write = buf.length;
            if (limit > 0 && out.size() + write > limit) {
                write = (int) (limit - out.size());
            }
            out.write(buf, 0, write);
            if (out.size() > MAX_DIRECTORY_BYTES && limit < 0) {
                throw new IOException("directory is too large to list");
            }
            if (++guard > maxClusters) {
                throw new IOException("FAT cluster chain loops");
            }
            cluster = nextCluster(cluster);
        }
        return out.toByteArray();
    }

    long clusterToSector(long cluster) {
        return firstDataSector + (cluster - 2) * sectorsPerCluster;
    }

    long nextCluster(long cluster) throws IOException {
        int entryBytes = fatType == FAT12 ? 2 : fatType == FAT16 ? 2 : 4;
        long offset = fatType == FAT12 ? cluster + (cluster / 2) : cluster * entryBytes;
        byte[] chunk = fatChunk(offset);
        int inChunk = (int) (offset % FAT_CHUNK);
        long raw;
        if (fatType == FAT12) {
            int v = (chunk[inChunk] & 0xFF) | ((chunk[inChunk + 1] & 0xFF) << 8);
            raw = (cluster & 1) == 0 ? (v & 0x0FFF) : (v >> 4);
        } else if (fatType == FAT16) {
            raw = Bytes.u16(chunk, inChunk);
        } else {
            raw = Bytes.u32(chunk, inChunk) & 0x0FFFFFFFL;
        }
        if (fatType == FAT32 && raw >= 0x0FFFFFF8L) {
            return -1;
        }
        if (fatType == FAT16 && raw >= 0xFFF8L) {
            return -1;
        }
        if (fatType == FAT12 && raw >= 0x0FF8L) {
            return -1;
        }
        return raw;
    }

    private static final int FAT_CHUNK = 4096;

    private byte[] fatChunk(long offset) throws IOException {
        long index = offset / FAT_CHUNK;
        byte[] cached = fatCache.get(index);
        if (cached != null) {
            return cached;
        }
        long byteOffset = fatStartSector * bytesPerSector + index * FAT_CHUNK;
        byte[] buf = new byte[FAT_CHUNK + 4];
        try {
            reader.readBytes(byteOffset, buf, 0, buf.length);
        } catch (IOException e) {
            // the last chunk can run past the end of the FAT
            byte[] shortBuf = new byte[FAT_CHUNK];
            reader.readBytes(byteOffset, shortBuf, 0, FAT_CHUNK);
            fatCache.put(index, shortBuf);
            return shortBuf;
        }
        fatCache.put(index, buf);
        return buf;
    }

    /** Streams a FAT chain. */
    static final class ChainInputStream extends InputStream {
        private final FatFs fs;
        private final long size;
        private long position;
        private long cluster;
        private byte[] buffer;
        private int bufferPos;
        private int bufferLen;
        private int clustersRead;
        private final long maxClusters;

        ChainInputStream(FatFs fs, long startCluster, long size) {
            this.fs = fs;
            this.cluster = startCluster;
            this.size = size;
            this.maxClusters = fs.clusterCount + 2;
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
            if (cluster < 2 || cluster >= fs.clusterCount + 2) {
                return false;
            }
            if (++clustersRead > maxClusters) {
                throw new IOException("FAT cluster chain loops");
            }
            buffer = new byte[fs.clusterSize];
            fs.dev.read(fs.clusterToSector(cluster), buffer, 0, buffer.length);
            bufferPos = 0;
            bufferLen = buffer.length;
            cluster = fs.nextCluster(cluster);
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
