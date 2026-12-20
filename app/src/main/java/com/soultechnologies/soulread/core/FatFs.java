package com.soultechnologies.soulread.core;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Read-only FAT12, FAT16 and FAT32. */
public final class FatFs implements WritableFs {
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
    private final int backupBootSector;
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
        int fatSize16 = Bytes.u16(b, 22);
        long fatSize = fatSize16;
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
        if (fatSize16 == 0 && rootEntryCount == 0) {
            // the FAT32 signature: no 16-bit FAT size and no fixed root directory
            fatType = FAT32;
        } else if (clusterCount < 4085) {
            fatType = FAT12;
        } else {
            fatType = FAT16;
        }
        rootCluster = fatType == FAT32 ? (Bytes.u32(b, 44) & 0x0FFFFFFFL) : 0;
        fsInfoSector = fatType == FAT32 ? Bytes.u16(b, 48) : 0;
        backupBootSector = fatType == FAT32 ? Bytes.u16(b, 50) : 0;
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
    public int sectorSize() {
        return bytesPerSector;
    }

    @Override
    public int clusterSize() {
        return clusterSize;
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
        return parseDirectory(data, dir);
    }

    private List<FsEntry> parseDirectory(byte[] data, FsEntry parentDir) {
        List<FsEntry> out = new ArrayList<>();
        StringBuilder lfn = null;
        int lfnChecksum = -1;
        for (int off = 0; off + 32 <= data.length; off += 32) {
            int first = data[off] & 0xFF;
            if (first == 0x00) {
                // a free slot, not the end: a folder that grew has zeros before later entries
                lfn = null;
                continue;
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
                lfn.insert(0, lfnChunk(data, off));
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
                cluster |= ((long) Bytes.u16(data, off + 20) << 16) & 0x0FFF0000L;
            }
            boolean isDir = (attr & 0x10) != 0;
            long size = Bytes.u32(data, off + 28);
            FsEntry listed = new FsEntry(name, isDir, size, modified(data, off), cluster);
            listed.parent = parentDir;
            out.add(listed);
        }
        return out;
    }

    private static String lfnChunk(byte[] data, int off) {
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
        return part.toString();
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
    public RandomAccess randomAccess(FsEntry file) throws IOException {
        final java.util.List<Long> chain = chainOf(file.id);
        final long size = file.size;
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
                    if (index >= chain.size()) {
                        break;
                    }
                    int n = Math.min(left - done, clusterSize - within);
                    long byteOffset = clusterToSector(chain.get((int) index)) * (long) dev.blockSize() + within;
                    reader.readBytes(byteOffset, dst, dstOffset + done, n);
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
        long totalBytes = dev.blockCount() * (long) dev.blockSize();
        long available = totalBytes - byteOffset;
        int want = (int) Math.min(FAT_CHUNK + 4, Math.max(0, available));
        if (want < 4) {
            throw new IOException("FAT offset past end of volume");
        }
        byte[] buf = new byte[FAT_CHUNK + 4];
        reader.readBytes(byteOffset, buf, 0, want);
        fatCache.put(index, buf);
        return buf;
    }


    // ---------------------------------------------------------------- writing

    /** True when the volume can be written to. */
    public boolean writable() {
        return dev.writable() && fatType != FAT12 && bytesPerSector % dev.blockSize() == 0;
    }

    /** The reason writing is refused, or null when it is allowed. */
    public String writeRefusal() {
        if (!dev.writable()) {
            return "the drive is open read-only";
        }
        if (fatType == FAT12) {
            return "FAT12 volumes are read-only in this version";
        }
        if (bytesPerSector % dev.blockSize() != 0) {
            return "unsupported sector size for writing on this device";
        }
        return null;
    }

    private void setFat(long cluster, long value) throws IOException {
        int entryBytes = fatType == FAT32 ? 4 : 2;
        long offset = cluster * entryBytes;
        long sectorInFat = offset / bytesPerSector;
        int inSector = (int) (offset % bytesPerSector);
        if (inSector + entryBytes > bytesPerSector) {
            throw new IOException("FAT entry spans a sector");
        }
        byte[] buf = new byte[bytesPerSector];
        for (int copy = 0; copy < numFats; copy++) {
            long sector = fatStartSector + copy * fatSizeSectors + sectorInFat;
            dev.read(sector, buf, 0, bytesPerSector);
            if (fatType == FAT16) {
                buf[inSector] = (byte) (value & 0xFF);
                buf[inSector + 1] = (byte) ((value >> 8) & 0xFF);
            } else {
                long masked = value & 0x0FFFFFFFL;
                buf[inSector] = (byte) (masked & 0xFF);
                buf[inSector + 1] = (byte) ((masked >> 8) & 0xFF);
                buf[inSector + 2] = (byte) ((masked >> 16) & 0xFF);
                buf[inSector + 3] = (byte) ((masked >> 24) & 0xFF);
            }
            dev.write(sector, buf, 0, bytesPerSector);
        }
        fatCache.clear();
    }

    private void zeroCluster(long cluster) throws IOException {
        byte[] zeros = new byte[clusterSize];
        dev.write(clusterToSector(cluster), zeros, 0, clusterSize);
    }

    private long nextFreeHint = -1;

    private long allocCluster() throws IOException {
        if (nextFreeHint < 2) {
            nextFreeHint = 2;
        }
        long total = clusterCount + 2;
        for (int pass = 0; pass < 2; pass++) {
            long from = pass == 0 ? nextFreeHint : 2;
            long to = pass == 0 ? total : nextFreeHint;
            for (long c = from; c < to; c++) {
                if (nextCluster(c) == 0) {
                    setFat(c, 0x0FFFFFFFL);
                    zeroCluster(c);
                    nextFreeHint = c + 1;
                    adjustFreeSpace(-1, nextFreeHint);
                    return c;
                }
            }
        }
        throw new IOException("the drive is full");
    }

    private void freeChain(long startCluster) throws IOException {
        long c = startCluster;
        int guard = 0;
        while (c >= 2 && c < clusterCount + 2) {
            long next = nextCluster(c);
            setFat(c, 0);
            adjustFreeSpace(1, c);
            if (++guard > clusterCount + 2) {
                break;
            }
            c = next;
        }
    }

    /** Keeps the FAT32 FSInfo sector honest; without this fsck reports a wrong free count. */
    private void adjustFreeSpace(int deltaClusters, long nextFree) {
        if (fatType != FAT32 || fsInfoSector <= 0) {
            return;
        }
        try {
            byte[] s = new byte[bytesPerSector];
            dev.read(fsInfoSector, s, 0, bytesPerSector);
            if (Bytes.u32(s, 0) != 0x41615252L) {
                return;
            }
            long free = Bytes.u32(s, 488);
            if (free != 0xFFFFFFFFL) {
                free = Math.max(0, free + deltaClusters);
                put32(s, 488, free);
            }
            put32(s, 492, nextFree);
            dev.write(fsInfoSector, s, 0, bytesPerSector);
            if (backupBootSector > 0 && fsInfoSector + backupBootSector < reservedSectors && blockCountForBackup()) {
                dev.write(fsInfoSector + backupBootSector, s, 0, bytesPerSector);
            }
        } catch (IOException e) {
            // free space is cosmetic; a failure here must not lose the file
        }
    }

    private boolean blockCountForBackup() {
        return fatType == FAT32;
    }

    private static void put32(byte[] b, int o, long v) {
        b[o] = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >> 8) & 0xFF);
        b[o + 2] = (byte) ((v >> 16) & 0xFF);
        b[o + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private List<Long> chainOf(long startCluster) throws IOException {
        List<Long> out = new ArrayList<>();
        long c = startCluster;
        int guard = 0;
        while (c >= 2 && c < clusterCount + 2) {
            out.add(c);
            if (++guard > clusterCount + 2) {
                throw new IOException("FAT cluster chain loops");
            }
            c = nextCluster(c);
        }
        return out;
    }

    private byte[] dirBytes(FsEntry dir) throws IOException {
        if (dir == null) {
            if (fatType == FAT32) {
                return readChain(rootCluster, -1);
            }
            return reader.readBytes(rootDirStartSector * bytesPerSector, (int) (rootDirSectors * bytesPerSector));
        }
        if (dir.id == 0) {
            return new byte[0];
        }
        return readChain(dir.id, -1);
    }

    private void writeDirBytes(FsEntry dir, byte[] data) throws IOException {
        if (dir == null && fatType != FAT32) {
            dev.write(rootDirStartSector, data, 0, data.length);
            return;
        }
        List<Long> chain = chainOf(dir == null ? rootCluster : dir.id);
        int per = clusterSize;
        for (int i = 0; i < chain.size(); i++) {
            dev.write(clusterToSector(chain.get(i)), data, i * per, per);
        }
    }

    private int findFreeSlots(byte[] data, int slots) {
        int run = 0;
        int start = -1;
        for (int off = 0; off + 32 <= data.length; off += 32) {
            int first = data[off] & 0xFF;
            if (first == 0x00 || first == 0xE5) {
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

    private void addEntry(FsEntry dir, byte[] entries) throws IOException {
        byte[] data = dirBytes(dir);
        int at = findFreeSlots(data, entries.length / 32);
        if (at < 0) {
            if (dir == null && fatType != FAT32) {
                throw new IOException("the root folder is full");
            }
            long last = dir == null ? rootCluster : dir.id;
            List<Long> chain = chainOf(last);
            if (chain.isEmpty()) {
                throw new IOException("that folder has no clusters");
            }
            long extra = allocCluster();
            setFat(chain.get(chain.size() - 1), extra);
            setFat(extra, 0x0FFFFFFFL);
            byte[] grown = new byte[data.length + clusterSize];
            System.arraycopy(data, 0, grown, 0, data.length);
            data = grown;
            at = data.length - clusterSize;
        }
        System.arraycopy(entries, 0, data, at, entries.length);
        writeDirBytes(dir, data);
    }

    private static int checksum(byte[] shortName) {
        int sum = 0;
        for (int i = 0; i < 11; i++) {
            sum = (((sum & 1) << 7) + (sum >> 1) + (shortName[i] & 0xFF)) & 0xFF;
        }
        return sum;
    }

    private static final char[] INVALID = "\\/:*?\"<>|+,;=[].".toCharArray();

    private byte[] shortNameFor(String name, byte[] dirData) throws IOException {
        String upper = name.toUpperCase(java.util.Locale.US);
        int dot = upper.lastIndexOf('.');
        String base = dot > 0 ? upper.substring(0, dot) : upper;
        String ext = dot > 0 ? upper.substring(dot + 1) : "";
        StringBuilder cleanBase = new StringBuilder();
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            boolean bad = c < 32 || c > 126;
            for (char inv : INVALID) {
                if (c == inv) {
                    bad = true;
                }
            }
            cleanBase.append(bad ? '_' : c);
        }
        StringBuilder cleanExt = new StringBuilder();
        for (int i = 0; i < ext.length(); i++) {
            char c = ext.charAt(i);
            boolean bad = c < 32 || c > 126;
            for (char inv : INVALID) {
                if (c == inv) {
                    bad = true;
                }
            }
            cleanExt.append(bad ? '_' : c);
        }
        String b = cleanBase.toString();
        String e = cleanExt.toString();
        if (b.isEmpty()) {
            b = "FILE";
        }
        if (b.length() > 8 || e.length() > 3) {
            b = b.substring(0, Math.min(6, b.length()));
            e = e.substring(0, Math.min(3, e.length()));
            for (int n = 1; n < 1000; n++) {
                String tail = "~" + n;
                String candidate = b.substring(0, Math.min(8 - tail.length(), b.length())) + tail;
                byte[] raw = pad(candidate, e);
                if (!nameTaken(raw, dirData)) {
                    return raw;
                }
            }
            throw new IOException("could not make a short name for " + name);
        }
        byte[] raw = pad(b, e);
        if (nameTaken(raw, dirData)) {
            for (int n = 1; n < 1000; n++) {
                String tail = "~" + n;
                String candidate = b.substring(0, Math.min(8 - tail.length(), b.length())) + tail;
                byte[] next = pad(candidate, e);
                if (!nameTaken(next, dirData)) {
                    return next;
                }
            }
            throw new IOException("could not make a short name for " + name);
        }
        return raw;
    }

    private static byte[] pad(String base, String ext) {
        byte[] out = new byte[11];
        java.util.Arrays.fill(out, (byte) ' ');
        for (int i = 0; i < Math.min(8, base.length()); i++) {
            out[i] = (byte) base.charAt(i);
        }
        for (int i = 0; i < Math.min(3, ext.length()); i++) {
            out[8 + i] = (byte) ext.charAt(i);
        }
        return out;
    }

    private static boolean nameTaken(byte[] shortName, byte[] dirData) {
        for (int off = 0; off + 32 <= dirData.length; off += 32) {
            int first = dirData[off] & 0xFF;
            if (first == 0x00) {
                continue;
            }
            if (first == 0xE5 || (dirData[off + 11] & 0xFF) == 0x0F) {
                continue;
            }
            boolean same = true;
            for (int i = 0; i < 11; i++) {
                if (dirData[off + i] != shortName[i]) {
                    same = false;
                    break;
                }
            }
            if (same) {
                return true;
            }
        }
        return false;
    }

    private static List<byte[]> lfnEntries(String name, int checksum) {
        List<byte[]> out = new ArrayList<>();
        char[] chars = name.toCharArray();
        int parts = (chars.length + 12) / 13;
        if (parts == 0) {
            parts = 1;
        }
        for (int part = parts; part >= 1; part--) {
            byte[] e = new byte[32];
            int seq = part;
            if (part == parts) {
                seq |= 0x40;
            }
            e[0] = (byte) seq;
            e[11] = 0x0F;
            e[13] = (byte) checksum;
            int base = (part - 1) * 13;
            for (int i = 0; i < 13; i++) {
                int idx = base + i;
                char c = idx < chars.length ? chars[idx] : (idx == chars.length ? '\u0000' : '\uFFFF');
                int at;
                if (i < 5) {
                    at = 1 + i * 2;
                } else if (i < 11) {
                    at = 14 + (i - 5) * 2;
                } else {
                    at = 28 + (i - 11) * 2;
                }
                e[at] = (byte) (c & 0xFF);
                e[at + 1] = (byte) ((c >> 8) & 0xFF);
            }
            out.add(e);
        }
        return out;
    }

    private byte[] buildEntry(String name, int attr, long firstCluster, long size, byte[] dirData)
            throws IOException {
        byte[] shortName = shortNameFor(name, dirData);
        int sum = checksum(shortName);
        List<byte[]> lfn = lfnEntries(name, sum);
        byte[] out = new byte[(lfn.size() + 1) * 32];
        int p = 0;
        for (byte[] e : lfn) {
            System.arraycopy(e, 0, out, p, 32);
            p += 32;
        }
        System.arraycopy(shortName, 0, out, p, 11);
        out[p + 11] = (byte) attr;
        java.util.Calendar c = java.util.Calendar.getInstance();
        int time = (c.get(java.util.Calendar.HOUR_OF_DAY) << 11)
                | (c.get(java.util.Calendar.MINUTE) << 5)
                | (c.get(java.util.Calendar.SECOND) / 2);
        int date = ((c.get(java.util.Calendar.YEAR) - 1980) << 9)
                | ((c.get(java.util.Calendar.MONTH) + 1) << 5)
                | c.get(java.util.Calendar.DAY_OF_MONTH);
        out[p + 14] = (byte) (time & 0xFF);
        out[p + 15] = (byte) ((time >> 8) & 0xFF);
        out[p + 16] = (byte) (date & 0xFF);
        out[p + 17] = (byte) ((date >> 8) & 0xFF);
        out[p + 18] = (byte) (date & 0xFF);
        out[p + 19] = (byte) ((date >> 8) & 0xFF);
        out[p + 20] = (byte) ((firstCluster >> 16) & 0xFF);
        out[p + 21] = (byte) ((firstCluster >> 24) & 0xFF);
        out[p + 22] = (byte) (time & 0xFF);
        out[p + 23] = (byte) ((time >> 8) & 0xFF);
        out[p + 24] = (byte) (date & 0xFF);
        out[p + 25] = (byte) ((date >> 8) & 0xFF);
        out[p + 26] = (byte) (firstCluster & 0xFF);
        out[p + 27] = (byte) ((firstCluster >> 8) & 0xFF);
        out[p + 28] = (byte) (size & 0xFF);
        out[p + 29] = (byte) ((size >> 8) & 0xFF);
        out[p + 30] = (byte) ((size >> 16) & 0xFF);
        out[p + 31] = (byte) ((size >> 24) & 0xFF);
        return out;
    }

    private void putClusterAndDate(byte[] entry, long cluster) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        int time = (c.get(java.util.Calendar.HOUR_OF_DAY) << 11)
                | (c.get(java.util.Calendar.MINUTE) << 5)
                | (c.get(java.util.Calendar.SECOND) / 2);
        int date = ((c.get(java.util.Calendar.YEAR) - 1980) << 9)
                | ((c.get(java.util.Calendar.MONTH) + 1) << 5)
                | c.get(java.util.Calendar.DAY_OF_MONTH);
        entry[14] = (byte) (time & 0xFF);
        entry[15] = (byte) ((time >> 8) & 0xFF);
        entry[16] = (byte) (date & 0xFF);
        entry[17] = (byte) ((date >> 8) & 0xFF);
        entry[18] = (byte) (date & 0xFF);
        entry[19] = (byte) ((date >> 8) & 0xFF);
        entry[20] = (byte) ((cluster >> 16) & 0xFF);
        entry[21] = (byte) ((cluster >> 24) & 0xFF);
        entry[22] = (byte) (time & 0xFF);
        entry[23] = (byte) ((time >> 8) & 0xFF);
        entry[24] = (byte) (date & 0xFF);
        entry[25] = (byte) ((date >> 8) & 0xFF);
        entry[26] = (byte) (cluster & 0xFF);
        entry[27] = (byte) ((cluster >> 8) & 0xFF);
    }

    /** Creates a file of a known size and returns it; then stream the bytes in. */
    public FsEntry createFile(FsEntry dir, String name, long size) throws IOException {
        if (!writable()) {
            throw new IOException(writeRefusal());
        }
        long clusters = size == 0 ? 0 : (size + clusterSize - 1) / clusterSize;
        long first = 0;
        long previous = 0;
        for (long i = 0; i < clusters; i++) {
            long c = allocCluster();
            if (first == 0) {
                first = c;
            } else {
                setFat(previous, c);
            }
            setFat(c, 0x0FFFFFFFL);
            previous = c;
        }
        byte[] dirData = dirBytes(dir);
        byte[] entries = buildEntry(name, 0x20, first, size, dirData);
        addEntry(dir, entries);
        return new FsEntry(name, false, size, System.currentTimeMillis(), first);
    }

    public FsEntry createDirectory(FsEntry dir, String name) throws IOException {
        if (!writable()) {
            throw new IOException(writeRefusal());
        }
        long cluster = allocCluster();
        // the root directory is written as cluster 0 in a child's ".." entry
        long parentCluster = dir == null ? 0 : dir.id;
        byte[] block = new byte[clusterSize];
        // "." and ".." are plain short entries: no long name is ever attached to them
        byte[] dot = new byte[32];
        java.util.Arrays.fill(dot, 0, 11, (byte) ' ');
        dot[0] = (byte) '.';
        dot[11] = 0x10;
        byte[] dotdot = new byte[32];
        java.util.Arrays.fill(dotdot, 0, 11, (byte) ' ');
        dotdot[0] = (byte) '.';
        dotdot[1] = (byte) '.';
        dotdot[11] = 0x10;
        putClusterAndDate(dot, cluster);
        putClusterAndDate(dotdot, parentCluster);
        System.arraycopy(dot, 0, block, 0, 32);
        System.arraycopy(dotdot, 0, block, 32, 32);
        dev.write(clusterToSector(cluster), block, 0, clusterSize);
        byte[] dirData = dirBytes(dir);
        byte[] entries = buildEntry(name, 0x10, cluster, 0, dirData);
        addEntry(dir, entries);
        return new FsEntry(name, true, 0, System.currentTimeMillis(), cluster);
    }

    /** Streams bytes into a file created by {@link #createFile}. */
    public java.io.OutputStream openWrite(FsEntry file) throws IOException {
        if (!writable()) {
            throw new IOException(writeRefusal());
        }
        final List<Long> chain = chainOf(file.id);
        return new java.io.OutputStream() {
            private long position;
            private int clusterIndex;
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
                    if (inCluster == 0) {
                        if (clusterIndex >= chain.size()) {
                            throw new IOException("the file has no more clusters");
                        }
                        java.util.Arrays.fill(one, (byte) 0);
                    }
                    int n = Math.min(len - done, clusterSize - inCluster);
                    System.arraycopy(b, off + done, one, inCluster, n);
                    if (inCluster + n == clusterSize || done + n == len) {
                        dev.write(clusterToSector(chain.get(clusterIndex)), one, 0, clusterSize);
                    }
                    position += n;
                    done += n;
                    if (position % clusterSize == 0) {
                        clusterIndex++;
                    }
                }
            }
        };
    }

    public void delete(FsEntry dir, FsEntry entry) throws IOException {
        if (!writable()) {
            throw new IOException(writeRefusal());
        }
        if (entry.directory) {
            List<FsEntry> children = list(entry);
            if (!children.isEmpty()) {
                throw new IOException("the folder is not empty");
            }
        }
        byte[] data = dirBytes(dir);
        StringBuilder lfn = null;
        int lfnStart = -1;
        for (int off = 0; off + 32 <= data.length; off += 32) {
            int first = data[off] & 0xFF;
            if (first == 0x00) {
                lfn = null;
                lfnStart = -1;
                continue;
            }
            if (first == 0xE5) {
                lfn = null;
                continue;
            }
            int attr = data[off + 11] & 0xFF;
            if ((attr & 0x3F) == 0x0F) {
                if ((first & 0x40) != 0) {
                    lfn = new StringBuilder();
                    lfnStart = off;
                }
                if (lfn != null) {
                    lfn.insert(0, lfnChunk(data, off));
                }
                continue;
            }
            if ((attr & 0x08) != 0 && (attr & 0x10) == 0) {
                lfn = null;
                continue;
            }
            String shortName = shortName(data, off);
            String name;
            if (lfn != null) {
                String longName = trimLfn(lfn.toString());
                name = longName.isEmpty() ? shortName : longName;
            } else {
                name = shortName;
            }
            if (name.equals(entry.name)) {
                // Mark the entry removed and persist the directory BEFORE freeing clusters
                // so a failed lookup or directory write can never corrupt another file.
                for (int mark = off; mark >= 0; mark -= 32) {
                    data[mark] = (byte) 0xE5;
                    if (mark == lfnStart || lfnStart < 0) {
                        break;
                    }
                }
                writeDirBytes(dir, data);
                freeChain(entry.id);
                return;
            }
            lfn = null;
            lfnStart = -1;
        }
        throw new IOException("could not find " + entry.name + " to delete it");
    }

    @Override
    public FsEntry rename(FsEntry dir, FsEntry entry, String newName) throws IOException {
        if (!writable()) {
            throw new IOException(writeRefusal());
        }
        String trimmed = newName == null ? "" : newName.trim();
        if (trimmed.isEmpty() || trimmed.equals(".") || trimmed.equals("..")) {
            throw new IOException("invalid name");
        }
        if (trimmed.equals(entry.name)) {
            return entry;
        }
        boolean caseOnly = trimmed.equalsIgnoreCase(entry.name);
        if (!caseOnly) {
            for (FsEntry e : list(dir)) {
                if (e.name.equalsIgnoreCase(trimmed)) {
                    throw new IOException("يوجد ملف أو فولدر بنفس الاسم بالفعل");
                }
            }
        }
        byte[] data = dirBytes(dir);
        int[] span = findEntrySpan(data, entry.name);
        if (span == null) {
            throw new IOException("could not find " + entry.name);
        }
        int entryOff = span[0];
        int lfnStart = span[1];
        int attr = data[entryOff + 11] & 0xFF;
        long size = Bytes.u32(data, entryOff + 28);
        long firstCluster = Bytes.u16(data, entryOff + 26);
        if (fatType == FAT32) {
            firstCluster |= ((long) Bytes.u16(data, entryOff + 20) << 16) & 0x0FFF0000L;
        }
        // Save timestamps
        byte[] rawMeta = new byte[12];
        System.arraycopy(data, entryOff + 14, rawMeta, 0, 12);

        // Clear old slots in memory first so short-name uniqueness ignores the old entry
        for (int mark = entryOff; mark >= 0; mark -= 32) {
            data[mark] = (byte) 0xE5;
            if (mark == lfnStart || lfnStart < 0) {
                break;
            }
        }
        byte[] replacement = buildEntry(trimmed, attr, firstCluster, size, data);
        int repOff = replacement.length - 32;
        // Preserve original creation/access/modified timestamps
        System.arraycopy(rawMeta, 0, replacement, repOff + 14, 6);
        System.arraycopy(rawMeta, 8, replacement, repOff + 22, 4);

        int at = findFreeSlots(data, replacement.length / 32);
        if (at >= 0) {
            System.arraycopy(replacement, 0, data, at, replacement.length);
            writeDirBytes(dir, data);
        } else {
            // Persist deletion of old slots first, then grow directory via addEntry
            writeDirBytes(dir, data);
            addEntry(dir, replacement);
        }
        FsEntry out = new FsEntry(trimmed, entry.directory, size, entry.modifiedMillis, firstCluster, entry.flags);
        out.parent = dir;
        return out;
    }

    @Override
    public FsEntry move(FsEntry fromDir, FsEntry entry, FsEntry toDir) throws IOException {
        if (!writable()) {
            throw new IOException(writeRefusal());
        }
        long fromId = fromDir == null ? 0 : fromDir.id;
        long toId = toDir == null ? 0 : toDir.id;
        if (fromId == toId) {
            return entry;
        }
        if (entry.directory) {
            if (entry.id == toId) {
                throw new IOException("لا يمكن نقل الفولدر داخل نفسه");
            }
            FsEntry walk = toDir;
            int guard = 0;
            while (walk != null && guard++ < 64) {
                if (walk.id == entry.id) {
                    throw new IOException("لا يمكن نقل الفولدر داخل أحد فروعه");
                }
                walk = walk.parent;
            }
        }
        for (FsEntry e : list(toDir)) {
            if (e.name.equalsIgnoreCase(entry.name)) {
                throw new IOException("يوجد عنصر بنفس الاسم في المجلد الهدف");
            }
        }
        byte[] fromData = dirBytes(fromDir);
        int[] span = findEntrySpan(fromData, entry.name);
        if (span == null) {
            throw new IOException("could not find " + entry.name);
        }
        int entryOff = span[0];
        int lfnStart = span[1];
        int attr = fromData[entryOff + 11] & 0xFF;
        long size = Bytes.u32(fromData, entryOff + 28);
        long firstCluster = Bytes.u16(fromData, entryOff + 26);
        if (fatType == FAT32) {
            firstCluster |= ((long) Bytes.u16(fromData, entryOff + 20) << 16) & 0x0FFF0000L;
        }
        byte[] rawMeta = new byte[12];
        System.arraycopy(fromData, entryOff + 14, rawMeta, 0, 12);

        byte[] toData = dirBytes(toDir);
        byte[] newEntry = buildEntry(entry.name, attr, firstCluster, size, toData);
        int repOff = newEntry.length - 32;
        System.arraycopy(rawMeta, 0, newEntry, repOff + 14, 6);
        System.arraycopy(rawMeta, 8, newEntry, repOff + 22, 4);

        // Add to destination FIRST so a full destination never loses the source entry
        addEntry(toDir, newEntry);

        // Remove from source directory (without freeing clusters)
        for (int mark = entryOff; mark >= 0; mark -= 32) {
            fromData[mark] = (byte) 0xE5;
            if (mark == lfnStart || lfnStart < 0) {
                break;
            }
        }
        writeDirBytes(fromDir, fromData);

        // Update ".." pointer when moving a subdirectory
        if (entry.directory && firstCluster >= 2) {
            byte[] childData = readChain(firstCluster, clusterSize);
            if (childData.length >= 64 && childData[32] == '.' && childData[33] == '.') {
                long newParent = toDir == null ? 0 : toDir.id;
                childData[32 + 20] = (byte) ((newParent >> 16) & 0xFF);
                childData[32 + 21] = (byte) ((newParent >> 24) & 0xFF);
                childData[32 + 26] = (byte) (newParent & 0xFF);
                childData[32 + 27] = (byte) ((newParent >> 8) & 0xFF);
                dev.write(clusterToSector(firstCluster), childData, 0, clusterSize);
            }
        }
        FsEntry out = new FsEntry(entry.name, entry.directory, size, entry.modifiedMillis, firstCluster, entry.flags);
        out.parent = toDir;
        return out;
    }

    private int[] findEntrySpan(byte[] data, String targetName) {
        StringBuilder lfn = null;
        int lfnStart = -1;
        for (int off = 0; off + 32 <= data.length; off += 32) {
            int first = data[off] & 0xFF;
            if (first == 0x00) {
                lfn = null;
                lfnStart = -1;
                continue;
            }
            if (first == 0xE5) {
                lfn = null;
                lfnStart = -1;
                continue;
            }
            int attr = data[off + 11] & 0xFF;
            if ((attr & 0x3F) == 0x0F) {
                if ((first & 0x40) != 0) {
                    lfn = new StringBuilder();
                    lfnStart = off;
                }
                if (lfn != null) {
                    lfn.insert(0, lfnChunk(data, off));
                }
                continue;
            }
            if ((attr & 0x08) != 0 && (attr & 0x10) == 0) {
                lfn = null;
                lfnStart = -1;
                continue;
            }
            String shortName = shortName(data, off);
            String name;
            if (lfn != null) {
                String longName = trimLfn(lfn.toString());
                name = longName.isEmpty() ? shortName : longName;
            } else {
                name = shortName;
            }
            if (name.equals(targetName)) {
                return new int[]{off, lfnStart};
            }
            lfn = null;
            lfnStart = -1;
        }
        return null;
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
