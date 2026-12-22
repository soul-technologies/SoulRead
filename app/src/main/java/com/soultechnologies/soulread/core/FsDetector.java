package com.soultechnologies.soulread.core;

import java.io.IOException;

/** Recognises the filesystem at the start of a volume. */
public final class FsDetector {
    private FsDetector() {
    }

    public static FsType detect(BlockDevice dev) throws IOException {
        byte[] b = new byte[dev.blockSize()];
        dev.read(0, b, 0, b.length);
        return detect(b);
    }

    public static FsType detect(byte[] b) {
        if (b.length < 512) {
            return FsType.UNKNOWN;
        }
        if (Bytes.matches(b, 3, "NTFS    ")) {
            return FsType.NTFS;
        }
        if (Bytes.matches(b, 3, "EXFAT   ")) {
            return FsType.EXFAT;
        }
        if (looksLikeFat(b)) {
            return fatType(b);
        }
        boolean empty = true;
        for (int i = 0; i < 64 && i < b.length; i++) {
            if (b[i] != 0) {
                empty = false;
                break;
            }
        }
        return empty ? FsType.EMPTY : FsType.UNKNOWN;
    }

    static boolean looksLikeFat(byte[] b) {
        int jump = b[0] & 0xFF;
        if (jump != 0xEB && jump != 0xE9) {
            return false;
        }
        if (!Bytes.matches(b, 54, "FAT") && !Bytes.matches(b, 82, "FAT32")) {
            return false;
        }
        int bytesPerSector = Bytes.u16(b, 11);
        int sectorsPerCluster = Bytes.u8(b, 13);
        return bytesPerSector >= 512 && bytesPerSector <= 4096
                && Integer.bitCount(bytesPerSector) == 1
                && sectorsPerCluster > 0 && Integer.bitCount(sectorsPerCluster) == 1;
    }

    static FsType fatType(byte[] b) {
        int fatSize16 = Bytes.u16(b, 22);
        int rootEntries = Bytes.u16(b, 17);
        if (fatSize16 == 0 && rootEntries == 0) {
            return FsType.FAT32;
        }
        long totalSectors = Bytes.u16(b, 19);
        if (totalSectors == 0) {
            totalSectors = Bytes.u32(b, 32);
        }
        int fatSize = fatSize16;
        if (fatSize == 0) {
            fatSize = (int) Bytes.u32(b, 36);
        }
        int reserved = Bytes.u16(b, 14);
        int fats = Bytes.u8(b, 16);
        int sectorsPerCluster = Bytes.u8(b, 13);
        int bytesPerSector = Bytes.u16(b, 11);
        long rootDirSectors = ((long) rootEntries * 32 + (bytesPerSector - 1)) / bytesPerSector;
        long dataSectors = totalSectors - (reserved + (long) fats * fatSize + rootDirSectors);
        long clusters = sectorsPerCluster == 0 ? 0 : dataSectors / sectorsPerCluster;
        if (clusters < 4085) {
            return FsType.FAT12;
        }
        if (clusters < 65525) {
            return FsType.FAT16;
        }
        return FsType.FAT32;
    }

    /** Opens a filesystem for a volume, or throws with a message naming what it found. */
    public static Fs open(BlockDevice dev) throws IOException {
        return open(dev, null);
    }

    /**
     * @param journalDir where an NTFS writer keeps the undo record for each operation, on
     *                   the phone. Without it, NTFS is readable but not writable.
     */
    public static Fs open(BlockDevice dev, java.io.File journalDir) throws IOException {
        FsType type = detect(dev);
        switch (type) {
            case NTFS:
                if (dev.writable()) {
                    try {
                        return new NtfsWriter(dev, journalDir);
                    } catch (IOException e) {
                        // a volume this writer cannot handle is still readable
                        return new NtfsFs(dev);
                    }
                }
                return new NtfsFs(dev);
            case EXFAT:
                return new ExFatFs(dev);
            case FAT32:
            case FAT16:
            case FAT12:
                return new FatFs(dev);
            case EMPTY:
                throw new IOException("volume is empty or not formatted");
            default:
                throw new IOException("unknown filesystem");
        }
    }

    public static String name(FsType type) {
        switch (type) {
            case NTFS:
                return "NTFS";
            case EXFAT:
                return "exFAT";
            case FAT32:
                return "FAT32";
            case FAT16:
                return "FAT16";
            case FAT12:
                return "FAT12";
            case EMPTY:
                return "empty";
            default:
                return "unknown";
        }
    }
}
