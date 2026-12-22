package com.soultechnologies.soulread.core;

import java.io.IOException;
import java.util.List;

/**
 * A bitmap that lives in an NTFS attribute: the volume's cluster bitmap
 * ($Bitmap), the MFT's record bitmap ($MFT:$BITMAP) or a directory's index
 * bitmap ($BITMAP named $I30).
 *
 * A resident bitmap is edited in place in memory. A non-resident one is read and
 * written through its runs in 64 KB windows, so a 2 TB drive's cluster bitmap
 * never has to fit in the phone's memory at once.
 */
final class NtfsBitmap {
    private static final int WINDOW = 64 * 1024;

    private final BlockDevice dev;
    private final int clusterSize;
    private final NtfsRecord.Attr attr;
    private final byte[] window = new byte[WINDOW];
    private long windowStart = -1;
    private int windowBytes;
    private boolean windowDirty;
    private long bits;

    NtfsBitmap(BlockDevice dev, int clusterSize, NtfsRecord.Attr attr) {
        this.dev = dev;
        this.clusterSize = clusterSize;
        this.attr = attr;
        long bytes = attr.nonResident ? attr.dataSize : attr.residentValue().length;
        this.bits = bytes * 8;
    }

    long bits() {
        return bits;
    }

    boolean isResident() {
        return !attr.nonResident;
    }

    boolean get(long bit) throws IOException {
        if (bit < 0 || bit >= bits) {
            return true;
        }
        if (!attr.nonResident) {
            byte[] v = attr.residentValue();
            int b = (int) (bit >> 3);
            return b < v.length && (v[b] & (1 << (bit & 7))) != 0;
        }
        int b = (int) (bit >> 3);
        loadWindow(b);
        int in = b - (int) (windowStart);
        return in >= 0 && in < windowBytes && (window[in] & (1 << (bit & 7))) != 0;
    }

    void set(long bit, boolean value) throws IOException {
        if (bit < 0) {
            return;
        }
        if (bit >= bits) {
            grow(bit + 1);
        }
        if (!attr.nonResident) {
            byte[] v = attr.residentValue();
            int b = (int) (bit >> 3);
            if (b >= v.length) {
                grow(bit + 1);
                v = attr.residentValue();
            }
            if (value) {
                v[b] |= (byte) (1 << (bit & 7));
            } else {
                v[b] &= (byte) ~(1 << (bit & 7));
            }
            attr.setResidentValue(v);
            return;
        }
        int b = (int) (bit >> 3);
        loadWindow(b);
        int in = b - (int) windowStart;
        if (in < 0 || in >= windowBytes) {
            throw new IOException("بت الخريطة " + bit + " بره الخريطة المحفوظة");
        }
        if (value) {
            window[in] |= (byte) (1 << (bit & 7));
        } else {
            window[in] &= (byte) ~(1 << (bit & 7));
        }
        windowDirty = true;
    }

    /** Grows the bitmap so it covers at least {@code needBits}, in 8-byte steps. */
    void grow(long needBits) throws IOException {
        if (needBits <= bits) {
            return;
        }
        long needBytes = ((needBits + 7) / 8 + 7) / 8 * 8;
        if (!attr.nonResident) {
            byte[] old = attr.residentValue();
            byte[] v = new byte[(int) needBytes];
            System.arraycopy(old, 0, v, 0, old.length);
            attr.setResidentValue(v);
            bits = v.length * 8L;
            return;
        }
        long oldBytes = attr.dataSize;
        if (needBytes <= oldBytes) {
            bits = oldBytes * 8;
            return;
        }
        throw new IOException("الخريطة دي مش بتكبر في الحالة دي");
    }

    /** Finds {@code count} free bits in a row at or after {@code fromBit}; -1 when none. */
    long findFreeRun(long count, long fromBit) throws IOException {
        if (count <= 0) {
            return -1;
        }
        long bit = Math.max(0, fromBit);
        long end = bits;
        while (bit + count <= end) {
            long free = firstFreeBit(bit);
            if (free < 0 || free + count > end) {
                return -1;
            }
            if (isRunFree(free, count)) {
                return free;
            }
            bit = free + 1;
        }
        return -1;
    }

    private long firstFreeBit(long from) throws IOException {
        long bit = Math.max(0, from);
        while (bit < bits) {
            int b = (int) (bit >> 3);
            int cur;
            if (!attr.nonResident) {
                byte[] v = attr.residentValue();
                if (b >= v.length) {
                    return -1;
                }
                cur = v[b] & 0xFF;
            } else {
                loadWindow(b);
                int in = b - (int) windowStart;
                if (in < 0 || in >= windowBytes) {
                    return -1;
                }
                cur = window[in] & 0xFF;
            }
            for (int i = (int) (bit & 7); i < 8; i++) {
                if ((cur & (1 << i)) == 0) {
                    long cand = (long) b * 8 + i;
                    return cand < bits ? cand : -1;
                }
            }
            bit = ((long) b + 1) * 8;
        }
        return -1;
    }

    private boolean isRunFree(long start, long count) throws IOException {
        for (long i = 0; i < count; i++) {
            if (get(start + i)) {
                return false;
            }
        }
        return true;
    }

    void setRun(long start, long count, boolean value) throws IOException {
        for (long i = 0; i < count; i++) {
            set(start + i, value);
        }
    }

    long countFree() throws IOException {
        long free = 0;
        for (long bit = 0; bit < bits; bit += 8) {
            int b = (int) (bit >> 3);
            int cur;
            if (!attr.nonResident) {
                byte[] v = attr.residentValue();
                if (b >= v.length) {
                    break;
                }
                cur = v[b] & 0xFF;
            } else {
                loadWindow(b);
                int in = b - (int) windowStart;
                if (in < 0 || in >= windowBytes) {
                    break;
                }
                cur = window[in] & 0xFF;
            }
            for (int i = 0; i < 8; i++) {
                long cand = bit + i;
                if (cand >= bits) {
                    break;
                }
                if ((cur & (1 << i)) == 0) {
                    free++;
                }
            }
        }
        return free;
    }

    private void loadWindow(int byteOffset) throws IOException {
        long start = byteOffset - (byteOffset % WINDOW);
        if (start == windowStart) {
            return;
        }
        flushWindow();
        long size = Math.min(WINDOW, attr.dataSize - start);
        if (size <= 0) {
            windowStart = -1;
            return;
        }
        java.util.Arrays.fill(window, (byte) 0);
        readBytes(start, window, (int) size);
        windowStart = start;
        windowBytes = (int) size;
    }

    private void readBytes(long offset, byte[] dst, int length) throws IOException {
        List<long[]> runs = attr.runs;
        int done = 0;
        long pos = offset;
        while (done < length) {
            long vcn = pos / clusterSize;
            int inCluster = (int) (pos % clusterSize);
            long[] run = runFor(runs, vcn);
            if (run == null) {
                break;
            }
            long runClustersLeft = run[2] - (vcn - run[0]);
            long runBytesLeft = runClustersLeft * clusterSize - inCluster;
            int n = (int) Math.min(length - done, runBytesLeft);
            if (run[1] < 0) {
                java.util.Arrays.fill(dst, done, done + n, (byte) 0);
            } else {
                long startByte = (run[1] + (vcn - run[0])) * (long) clusterSize + inCluster;
                RunList.readAligned(dev, startByte, dst, done, n);
            }
            done += n;
            pos += n;
        }
    }

    void writeBytes(long offset, byte[] src, int length) throws IOException {
        List<long[]> runs = attr.runs;
        int done = 0;
        long pos = offset;
        while (done < length) {
            long vcn = pos / clusterSize;
            int inCluster = (int) (pos % clusterSize);
            long[] run = runFor(runs, vcn);
            if (run == null) {
                throw new IOException("محاولة كتابة بعد آخر خريطة العناقيد");
            }
            long runClustersLeft = run[2] - (vcn - run[0]);
            long runBytesLeft = runClustersLeft * clusterSize - inCluster;
            int n = (int) Math.min(length - done, runBytesLeft);
            if (run[1] < 0) {
                throw new IOException("مش ممكن أكتب في خريطة متباعدة (sparse)");
            }
            long startByte = (run[1] + (vcn - run[0])) * (long) clusterSize + inCluster;
            writeAligned(startByte, src, done, n);
            done += n;
            pos += n;
        }
    }

    private void writeAligned(long startByte, byte[] src, int srcOffset, int length) throws IOException {
        int bs = dev.blockSize();
        if (startByte % bs == 0 && length % bs == 0) {
            dev.write(startByte / bs, src, srcOffset, length);
            return;
        }
        long firstLba = startByte / bs;
        long endByte = startByte + length;
        long lastLba = (endByte + bs - 1) / bs;
        int blocks = (int) (lastLba - firstLba);
        byte[] bounce = new byte[blocks * bs];
        dev.read(firstLba, bounce, 0, bounce.length);
        System.arraycopy(src, srcOffset, bounce, (int) (startByte - firstLba * bs), length);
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

    private void flushWindow() throws IOException {
        if (windowDirty && windowStart >= 0) {
            writeBytes(windowStart, window, windowBytes);
            windowDirty = false;
        }
    }

    void flush() throws IOException {
        flushWindow();
    }
}
