package com.soultechnologies.soulread.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * MBR and GPT probing. Falls back to treating the whole device as one volume
 * ("superfloppy"), which is how most single-partition sticks and card readers
 * present a card.
 */
public final class PartitionTable {
    private static final int GPT_PROTECTIVE = 0xEE;

    private PartitionTable() {
    }

    public static List<Volume> parse(BlockDevice dev) throws IOException {
        int bs = dev.blockSize();
        byte[] s0 = new byte[bs];
        dev.read(0, s0, 0, bs);

        List<Volume> out = new ArrayList<>();
        if (!hasMbrSignature(s0)) {
            out.add(new Volume("whole disk", 0, 0, dev.blockCount(), "no partition table", ""));
            return out;
        }

        boolean gpt = false;
        for (int i = 0; i < 4; i++) {
            if (Bytes.u8(s0, 446 + i * 16 + 4) == GPT_PROTECTIVE) {
                gpt = true;
                break;
            }
        }
        if (gpt) {
            List<Volume> g = parseGpt(dev);
            if (!g.isEmpty()) {
                return g;
            }
        }

        for (int i = 0; i < 4; i++) {
            int off = 446 + i * 16;
            int type = Bytes.u8(s0, off + 4);
            long start = Bytes.u32(s0, off + 8);
            long count = Bytes.u32(s0, off + 12);
            if (type == 0 || count == 0) {
                continue;
            }
            if (type == 0x05 || type == 0x0F || type == 0x85) {
                // extended partition: its logical drives live in an EBR chain this app does
                // not walk. Windows does not format an external disk that way.
                continue;
            }
            if (start == 0 || start >= dev.blockCount() || count > dev.blockCount() - start) {
                continue;
            }
            out.add(new Volume("MBR", i + 1, start, count, mbrTypeName(type), ""));
        }
        if (out.isEmpty()) {
            out.add(new Volume("whole disk", 0, 0, dev.blockCount(), "no partition table", ""));
        }
        return out;
    }

    public static boolean hasMbrSignature(byte[] sector) {
        return sector.length >= 512 && (sector[510] & 0xFF) == 0x55 && (sector[511] & 0xFF) == 0xAA;
    }

    private static List<Volume> parseGpt(BlockDevice dev) throws IOException {
        List<Volume> out = new ArrayList<>();
        int bs = dev.blockSize();
        if (dev.blockCount() < 3) {
            return out;
        }
        byte[] hdr = new byte[bs];
        dev.read(1, hdr, 0, bs);
        if (!Bytes.matches(hdr, 0, "EFI PART")) {
            return out;
        }
        long entryLba = Bytes.u64(hdr, 72);
        long entryCount = Bytes.u32(hdr, 80);
        long entrySize = Bytes.u32(hdr, 84);
        if (entrySize < 128 || entrySize > 4096 || entryCount <= 0 || entryCount > 1024) {
            return out;
        }
        long bytes = entryCount * entrySize;
        int blocks = (int) ((bytes + bs - 1) / bs);
        if (entryLba < 0 || entryLba >= dev.blockCount() || blocks > dev.blockCount() - entryLba) {
            return out;
        }
        byte[] table = new byte[blocks * bs];
        dev.read(entryLba, table, 0, table.length);
        for (int i = 0; i < entryCount; i++) {
            int off = (int) (i * entrySize);
            boolean used = false;
            for (int k = 0; k < 16; k++) {
                if (table[off + k] != 0) {
                    used = true;
                    break;
                }
            }
            if (!used) {
                continue;
            }
            long first = Bytes.u64(table, off + 32);
            long last = Bytes.u64(table, off + 40);
            if (first <= 0 || last < first || last >= dev.blockCount()) {
                continue;
            }
            String name = Bytes.utf16le(table, off + 56, 36);
            int end = name.indexOf('\u0000');
            if (end >= 0) {
                name = name.substring(0, end);
            }
            out.add(new Volume("GPT", i + 1, first, last - first + 1, "GPT partition", name));
        }
        return out;
    }

    public static String mbrTypeName(int type) {
        switch (type) {
            case 0x07:
                return "NTFS/exFAT";
            case 0x0B:
            case 0x0C:
                return "FAT32";
            case 0x04:
            case 0x06:
            case 0x0E:
                return "FAT16";
            case 0x01:
                return "FAT12";
            case 0x83:
                return "Linux";
            case 0x82:
                return "Linux swap";
            case 0xAF:
                return "HFS+";
            default:
                return "type 0x" + Integer.toHexString(type);
        }
    }
}
