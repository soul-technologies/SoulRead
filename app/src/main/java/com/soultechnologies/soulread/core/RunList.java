package com.soultechnologies.soulread.core;

import java.io.IOException;
import java.util.Arrays;

/**
 * An NTFS data run list: a map from virtual cluster numbers to logical clusters.
 * A run whose logical cluster is -1 is sparse and reads back as zeros.
 */
public final class RunList {
    private long[] vcn = new long[8];
    private long[] lcn = new long[8];
    private long[] len = new long[8];
    private int count;
    private long totalClusters;

    public static RunList decode(byte[] b, int off, int end) {
        RunList rl = new RunList();
        long curVcn = 0;
        long curLcn = 0;
        int p = off;
        while (p < end) {
            int header = b[p++] & 0xFF;
            if (header == 0) {
                break;
            }
            int lenSize = header & 0x0F;
            int offSize = (header >> 4) & 0x0F;
            if (lenSize == 0 || lenSize > 8 || offSize > 8 || p + lenSize + offSize > end) {
                break;
            }
            long runLength = Bytes.leUnsigned(b, p, lenSize);
            p += lenSize;
            long runOffset = offSize == 0 ? 0 : Bytes.leSigned(b, p, offSize);
            p += offSize;
            if (runLength <= 0) {
                break;
            }
            if (offSize == 0) {
                rl.add(curVcn, -1, runLength);
            } else {
                curLcn += runOffset;
                rl.add(curVcn, curLcn, runLength);
            }
            curVcn += runLength;
        }
        rl.totalClusters = curVcn;
        return rl;
    }

    public static RunList concat(java.util.List<RunList> parts) {
        RunList out = new RunList();
        long vcnBase = 0;
        for (RunList p : parts) {
            for (int i = 0; i < p.count; i++) {
                out.add(vcnBase + p.vcn[i], p.lcn[i], p.len[i]);
            }
            vcnBase += p.totalClusters;
        }
        out.totalClusters = vcnBase;
        return out;
    }

    private void add(long startVcn, long startLcn, long clusters) {
        if (count == vcn.length) {
            int n = count * 2;
            vcn = Arrays.copyOf(vcn, n);
            lcn = Arrays.copyOf(lcn, n);
            len = Arrays.copyOf(len, n);
        }
        vcn[count] = startVcn;
        lcn[count] = startLcn;
        len[count] = clusters;
        count++;
    }

    public long clusters() {
        return totalClusters;
    }

    public int runCount() {
        return count;
    }

    private int findRun(long targetVcn) {
        for (int i = 0; i < count; i++) {
            if (targetVcn >= vcn[i] && targetVcn < vcn[i] + len[i]) {
                return i;
            }
        }
        return -1;
    }

    /** Reads {@code length} bytes starting at {@code byteOffset} inside the stream. */
    public void read(BlockDevice dev, int clusterSize, long byteOffset, byte[] dst, int dstOffset, int length)
            throws IOException {
        int done = 0;
        long pos = byteOffset;
        while (done < length) {
            long v = pos / clusterSize;
            int inCluster = (int) (pos % clusterSize);
            int run = findRun(v);
            if (run < 0) {
                throw new IOException("read past the end of the stream");
            }
            long runClustersLeft = len[run] - (v - vcn[run]);
            long runBytesLeft = runClustersLeft * clusterSize - inCluster;
            int n = (int) Math.min(length - done, runBytesLeft);
            long startLcn = lcn[run];
            if (startLcn < 0) {
                Arrays.fill(dst, dstOffset + done, dstOffset + done + n, (byte) 0);
            } else {
                long startByte = (startLcn + (v - vcn[run])) * (long) clusterSize + inCluster;
                readAligned(dev, startByte, dst, dstOffset + done, n);
            }
            done += n;
            pos += n;
        }
    }

    public static void readAligned(BlockDevice dev, long startByte, byte[] dst, int dstOffset, int length)
            throws IOException {
        int bs = dev.blockSize();
        if (startByte % bs == 0 && length % bs == 0) {
            dev.read(startByte / bs, dst, dstOffset, length);
            return;
        }
        long firstLba = startByte / bs;
        long endByte = startByte + length;
        long lastLba = (endByte + bs - 1) / bs;
        int blocks = (int) (lastLba - firstLba);
        if ((long) blocks * bs > 4L * 1024 * 1024) {
            // large unaligned read: do it block by block
            byte[] one = new byte[bs];
            int done = 0;
            long lba = firstLba;
            long skip = startByte - firstLba * bs;
            while (done < length) {
                dev.read(lba, one, 0, bs);
                int from = (int) skip;
                int n = Math.min(bs - from, length - done);
                System.arraycopy(one, from, dst, dstOffset + done, n);
                done += n;
                lba++;
                skip = 0;
            }
            return;
        }
        byte[] bounce = new byte[blocks * bs];
        dev.read(firstLba, bounce, 0, bounce.length);
        System.arraycopy(bounce, (int) (startByte - firstLba * bs), dst, dstOffset, length);
    }
}
