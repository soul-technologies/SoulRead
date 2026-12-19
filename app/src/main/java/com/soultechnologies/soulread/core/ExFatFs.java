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
public final class ExFatFs implements Fs {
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
                break;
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
            out.add(new FsEntry(entryName, isDir, size, exfatTime(modified), firstCluster, entryFlags));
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
    public InputStream open(FsEntry file) throws IOException {
        if (file.directory) {
            throw new IOException("cannot open a directory as a file: " + file.name);
        }
        return new ExFatInputStream(this, file.id, file.size, (file.flags & 2) == 0);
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
