package com.soultechnologies.soulread.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * One MFT record, as a model that can be changed and written back.
 *
 * A record is parsed into its header and its attributes. An attribute that is
 * not touched is kept as its original bytes and written back byte for byte, so
 * anything this writer does not understand survives a rewrite unchanged. Only
 * the attributes a write path actually changes are rebuilt, and rebuilding is
 * what lets a resident value grow or shrink inside the record.
 */
final class NtfsRecord {
    static final int ATTR_STANDARD_INFORMATION = 0x10;
    static final int ATTR_ATTRIBUTE_LIST = 0x20;
    static final int ATTR_FILE_NAME = 0x30;
    static final int ATTR_SECURITY_DESCRIPTOR = 0x50;
    static final int ATTR_VOLUME_NAME = 0x60;
    static final int ATTR_VOLUME_INFORMATION = 0x70;
    static final int ATTR_DATA = 0x80;
    static final int ATTR_INDEX_ROOT = 0x90;
    static final int ATTR_INDEX_ALLOCATION = 0xA0;
    static final int ATTR_BITMAP = 0xB0;

    static final int FLAG_IN_USE = 0x0001;
    static final int FLAG_DIRECTORY = 0x0002;

    static final int NS_POSIX = 0;
    static final int NS_WIN32 = 1;
    static final int NS_DOS = 2;
    static final int NS_WIN32_AND_DOS = 3;

    long number;
    int sequence = 1;
    int linkCount = 1;
    int flags;
    long baseRef;
    int nextAttrInstance;
    final List<Attr> attrs = new ArrayList<Attr>();
    final int recordSize;
    final int bytesPerSector;
    /** The update sequence number this record was last written with. */
    int usn;

    private NtfsRecord(long number, int recordSize, int bytesPerSector) {
        this.number = number;
        this.recordSize = recordSize;
        this.bytesPerSector = bytesPerSector;
    }

    static NtfsRecord blank(long number, int recordSize, int bytesPerSector, int flags) {
        NtfsRecord r = new NtfsRecord(number, recordSize, bytesPerSector);
        r.flags = flags | FLAG_IN_USE;
        r.nextAttrInstance = 0;
        return r;
    }

    /** Parses a record, or returns null when the bytes are not a live record. */
    static NtfsRecord parse(byte[] raw, long number, int recordSize, int bytesPerSector) {
        if (raw.length < recordSize || !Bytes.matches(raw, 0, "FILE")) {
            return null;
        }
        int usaOffset = Bytes.u16(raw, 4);
        int usaCount = Bytes.u16(raw, 6);
        if (!NtfsFs.applyFixup(raw, bytesPerSector, usaOffset, usaCount)) {
            return null;
        }
        NtfsRecord r = new NtfsRecord(number, recordSize, bytesPerSector);
        r.usn = Bytes.u16(raw, usaOffset);
        r.sequence = Bytes.u16(raw, 16);
        r.linkCount = Bytes.u16(raw, 18);
        r.flags = Bytes.u16(raw, 22);
        r.baseRef = Bytes.u64(raw, 32);
        r.nextAttrInstance = Bytes.u16(raw, 40);
        int off = Bytes.u16(raw, 20);
        while (off + 4 <= raw.length) {
            int type = (int) Bytes.u32(raw, off);
            if (type == -1 || type == 0) {
                break;
            }
            if (off + 16 > raw.length) {
                break;
            }
            int len = (int) Bytes.u32(raw, off + 4);
            if (len < 16 || off + len > raw.length) {
                break;
            }
            r.attrs.add(Attr.parse(raw, off, len, off + len));
            off += len;
        }
        return r;
    }

    Attr attr(int type, String name) {
        for (Attr a : attrs) {
            if (a.type == type && a.name.equals(name)) {
                return a;
            }
        }
        return null;
    }

    Attr attr(int type) {
        return attr(type, "");
    }

    List<Attr> attrsOfType(int type) {
        List<Attr> out = new ArrayList<Attr>();
        for (Attr a : attrs) {
            if (a.type == type) {
                out.add(a);
            }
        }
        return out;
    }

    Attr add(Attr a) {
        a.id = nextAttrInstance & 0xFFFF;
        nextAttrInstance = (nextAttrInstance + 1) & 0xFFFF;
        attrs.add(a);
        return a;
    }

    boolean remove(Attr a) {
        return attrs.remove(a);
    }

    boolean isDirectory() {
        return (flags & FLAG_DIRECTORY) != 0;
    }

    /** Bytes this record needs once written: header, attributes and the end marker. */
    int usedBytes() {
        int p = align8(48 + (recordSize / bytesPerSector + 1) * 2);
        for (Attr a : orderedAttrs()) {
            p = align8(p);
            p += a.encodedLength();
        }
        return align8(p + 4);
    }

    /** Attributes in ascending type order, which ntfs-3g and chkdsk both require. */
    private List<Attr> orderedAttrs() {
        List<Attr> ordered = new ArrayList<Attr>(attrs);
        java.util.Collections.sort(ordered, new java.util.Comparator<Attr>() {
            @Override
            public int compare(Attr x, Attr y) {
                return Integer.compare(x.type, y.type);
            }
        });
        return ordered;
    }

    /** Free bytes left in the record for another attribute or a bigger resident value. */
    int freeBytes() {
        return recordSize - usedBytes();
    }

    byte[] serialize() {
        byte[] out = new byte[recordSize];
        put32(out, 0, 0x454C4946); // "FILE"
        int usaOffset = 48;
        int usaCount = recordSize / bytesPerSector + 1;
        put16(out, 4, usaOffset);
        put16(out, 6, usaCount);
        put64(out, 8, 0); // log file sequence number: no journal, so zero
        put16(out, 16, sequence);
        put16(out, 18, linkCount);
        int attrOffset = align8(usaOffset + usaCount * 2);
        put16(out, 20, attrOffset);
        put16(out, 22, flags);
        put64(out, 32, baseRef);
        put16(out, 40, nextAttrInstance);
        put16(out, 42, 0);
        put32(out, 44, number);
        int p = attrOffset;
        List<Attr> ordered = orderedAttrs();
        for (Attr a : ordered) {
            // every attribute starts on an eight byte boundary, as chkdsk expects
            p = align8(p);
            byte[] b = a.encode();
            // the four bytes of the end marker have to fit after the last attribute
            if (p + b.length + 4 > recordSize) {
                StringBuilder sb = new StringBuilder();
                for (Attr x : ordered) {
                    sb.append(' ').append(Integer.toHexString(x.type)).append(':').append(x.encode().length);
                    if (x.nonResident) {
                        long cl = 0;
                        for (long[] run : x.runs) {
                            cl += run[2];
                        }
                        sb.append("(runs=").append(x.runs.size()).append(",clusters=").append(cl).append(')');
                    }
                }
                throw new IllegalStateException("record " + number + " is full: " + p
                        + " bytes used of " + recordSize + ", attributes" + sb);
            }
            System.arraycopy(b, 0, out, p, b.length);
            p += b.length;
        }
        put32(out, p, 0xFFFFFFFFL);
        p += 4;
        put32(out, 24, align8(p));
        put32(out, 28, recordSize);
        // multi sector transfer protection
        int nextUsn = (usn + 1) & 0xFFFF;
        if (nextUsn == 0 || nextUsn == 0xFFFF) {
            nextUsn = 1;
        }
        put16(out, usaOffset, nextUsn);
        for (int i = 1; i < usaCount; i++) {
            int pos = i * bytesPerSector - 2;
            put16(out, usaOffset + i * 2, Bytes.u16(out, pos));
            put16(out, pos, nextUsn);
        }
        usn = nextUsn;
        return out;
    }

    static int align8(int v) {
        return (v + 7) & ~7;
    }

    static void put16(byte[] b, int o, int v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >> 8);
    }

    static void put32(byte[] b, int o, long v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >> 8);
        b[o + 2] = (byte) (v >> 16);
        b[o + 3] = (byte) (v >> 24);
    }

    static void put64(byte[] b, int o, long v) {
        put32(b, o, v & 0xFFFFFFFFL);
        put32(b, o + 4, (v >>> 32) & 0xFFFFFFFFL);
    }

    static void put(byte[] b, int o, byte[] src) {
        System.arraycopy(src, 0, b, o, src.length);
    }

    /** One attribute of a record, resident or not. */
    static final class Attr {
        int type;
        String name = "";
        int flags;
        int id;
        boolean nonResident;
        /** Resident value, or null when non-resident. */
        byte[] value;
        /** Runs as {vcn, lcn, clusters}; lcn -1 means sparse. Non-resident only. */
        final List<long[]> runs = new ArrayList<long[]>();
        long allocSize;
        long dataSize;
        long initSize;
        long validSize;
        long compressedSize;
        boolean hasCompressedField;
        /** Original bytes, kept when this attribute is not rebuilt. */
        private byte[] raw;
        private boolean dirty;

        static Attr parse(byte[] raw, int off, int len, int end) {
            Attr a = new Attr();
            a.raw = new byte[len];
            System.arraycopy(raw, off, a.raw, 0, len);
            a.type = (int) Bytes.u32(raw, off);
            a.nonResident = (raw[off + 8] & 0xFF) != 0;
            int nameLen = raw[off + 9] & 0xFF;
            int nameOff = Bytes.u16(raw, off + 10);
            a.flags = Bytes.u16(raw, off + 12);
            a.id = Bytes.u16(raw, off + 14);
            if (nameLen > 0 && off + nameOff + nameLen * 2 <= end) {
                a.name = Bytes.utf16le(raw, off + nameOff, nameLen);
            }
            if (!a.nonResident) {
                int valueLen = (int) Bytes.u32(raw, off + 16);
                int valueOff = Bytes.u16(raw, off + 20);
                if (valueLen >= 0 && valueOff >= 0 && off + valueOff + valueLen <= end) {
                    a.value = new byte[valueLen];
                    System.arraycopy(raw, off + valueOff, a.value, 0, valueLen);
                } else {
                    a.value = new byte[0];
                }
                a.dataSize = a.value.length;
                a.initSize = a.value.length;
                a.allocSize = a.value.length;
                a.validSize = a.value.length;
            } else if (off + 64 <= end) {
                a.dataSize = Bytes.u64(raw, off + 48);
                a.allocSize = Bytes.u64(raw, off + 40);
                a.initSize = Bytes.u64(raw, off + 56);
                a.validSize = a.initSize;
                if ((a.flags & 0x8001) != 0 && off + 72 <= end) {
                    a.hasCompressedField = true;
                    a.compressedSize = Bytes.u64(raw, off + 64);
                }
                int runOff = Bytes.u16(raw, off + 32);
                if (runOff > 0 && off + runOff <= end) {
                    int p = off + runOff;
                    long vcn = 0;
                    long lcn = 0;
                    while (p < end) {
                        int header = raw[p++] & 0xFF;
                        if (header == 0) {
                            break;
                        }
                        int lenSize = header & 0x0F;
                        int offSize = (header >> 4) & 0x0F;
                        if (lenSize == 0 || lenSize > 8 || offSize > 8 || p + lenSize + offSize > end) {
                            break;
                        }
                        long runLength = Bytes.leSigned(raw, p, lenSize);
                        p += lenSize;
                        long runOffset = offSize == 0 ? 0 : Bytes.leSigned(raw, p, offSize);
                        p += offSize;
                        if (runLength <= 0) {
                            break;
                        }
                        if (offSize == 0) {
                            a.runs.add(new long[]{vcn, -1, runLength});
                        } else {
                            lcn += runOffset;
                            a.runs.add(new long[]{vcn, lcn, runLength});
                        }
                        vcn += runLength;
                    }
                }
            } else {
                a.value = new byte[0];
            }
            return a;
        }

        static Attr resident(int type, String name, byte[] value) {
            Attr a = new Attr();
            a.type = type;
            a.name = name == null ? "" : name;
            a.value = value;
            a.dataSize = value.length;
            a.initSize = value.length;
            a.allocSize = value.length;
            a.validSize = value.length;
            a.dirty = true;
            return a;
        }

        static Attr nonResident(int type, String name) {
            Attr a = new Attr();
            a.type = type;
            a.name = name == null ? "" : name;
            a.nonResident = true;
            a.dirty = true;
            return a;
        }

        void markDirty() {
            dirty = true;
        }

        boolean isDirty() {
            return dirty;
        }

        byte[] residentValue() {
            return value == null ? new byte[0] : value;
        }

        void setResidentValue(byte[] v) {
            value = v;
            nonResident = false;
            dataSize = v.length;
            initSize = v.length;
            allocSize = v.length;
            validSize = v.length;
            dirty = true;
        }

        long clusters() {
            long total = 0;
            for (long[] r : runs) {
                total += r[2];
            }
            return total;
        }

        /** Recomputes the run list bookkeeping after runs changed. */
        void syncSizes(long clusterSize) {
            long vcn = 0;
            for (int i = 0; i < runs.size(); i++) {
                long[] r = runs.get(i);
                r[0] = vcn;
                vcn += r[2];
            }
            allocSize = vcn * clusterSize;
            if (dataSize > allocSize) {
                dataSize = allocSize;
            }
            if (initSize > dataSize) {
                initSize = dataSize;
            }
            validSize = initSize;
            dirty = true;
        }

        int encodedLength() {
            if (!dirty && raw != null) {
                return raw.length;
            }
            int nameBytes = name.length() * 2;
            if (nonResident) {
                return align8(64 + nameBytes + mappingPairs().length);
            }
            return align8(24 + nameBytes + residentValue().length);
        }

        byte[] encode() {
            if (!dirty && raw != null) {
                return raw;
            }
            int nameBytes = name.length() * 2;
            byte[] mp = nonResident ? mappingPairs() : null;
            int len = encodedLength();
            byte[] out = new byte[len];
            put32(out, 0, type);
            put32(out, 4, len);
            out[8] = (byte) (nonResident ? 1 : 0);
            out[9] = (byte) name.length();
            int nameOff = nonResident ? 64 : 24;
            put16(out, 10, name.length() > 0 ? nameOff : 0);
            put16(out, 12, flags);
            put16(out, 14, id);
            if (name.length() > 0) {
                for (int i = 0; i < name.length(); i++) {
                    put16(out, nameOff + i * 2, name.charAt(i));
                }
            }
            if (!nonResident) {
                byte[] v = residentValue();
                put32(out, 16, v.length);
                put16(out, 20, nameOff + nameBytes);
                out[22] = (byte) (type == ATTR_FILE_NAME ? 1 : 0);
                out[23] = 0;
                put(out, nameOff + nameBytes, v);
            } else {
                put64(out, 16, 0); // lowest vcn
                long vcn = 0;
                for (long[] r : runs) {
                    vcn += r[2];
                }
                put64(out, 24, vcn == 0 ? 0 : vcn - 1);
                int runOff = nameOff + nameBytes;
                put16(out, 32, runOff);
                put16(out, 34, 0);
                put64(out, 40, allocSize);
                put64(out, 48, dataSize);
                put64(out, 56, initSize);
                int p = runOff;
                if (hasCompressedField) {
                    put64(out, 64, compressedSize);
                    p = 72;
                }
                put(out, p, mp);
            }
            return out;
        }

        byte[] mappingPairs() {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            long prevLcn = 0;
            for (long[] r : runs) {
                long length = r[2];
                long lcn = r[1];
                // NTFS reads run lengths as signed, so 128..255 needs a leading zero byte
                byte[] lenBytes = minimal(length, true);
                if (lcn < 0) {
                    out.write(lenBytes.length);
                    out.write(lenBytes, 0, lenBytes.length);
                    continue;
                }
                byte[] offBytes = minimal(lcn - prevLcn, true);
                out.write((offBytes.length << 4) | lenBytes.length);
                out.write(lenBytes, 0, lenBytes.length);
                out.write(offBytes, 0, offBytes.length);
                prevLcn = lcn;
            }
            out.write(0);
            return out.toByteArray();
        }

        private static byte[] minimal(long v, boolean signed) {
            int bytes = 1;
            if (signed) {
                while (bytes < 8) {
                    long shifted = v >> (bytes * 8);
                    long sign = v < 0 ? -1 : 0;
                    if (shifted == sign && ((v >> (bytes * 8 - 1)) & 1) == (v < 0 ? 1 : 0)) {
                        break;
                    }
                    bytes++;
                }
            } else {
                while (bytes < 8 && (v >>> (bytes * 8)) != 0) {
                    bytes++;
                }
            }
            byte[] out = new byte[bytes];
            for (int i = 0; i < bytes; i++) {
                out[i] = (byte) (v >> (i * 8));
            }
            return out;
        }
    }
}
