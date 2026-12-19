package com.soultechnologies.soulread.core;

import java.io.IOException;

/** Byte-granular reads on top of a block device. */
public final class BlockReader {
    private final BlockDevice dev;

    public BlockReader(BlockDevice dev) {
        this.dev = dev;
    }

    public BlockDevice device() {
        return dev;
    }

    public void readBytes(long byteOffset, byte[] dst, int dstOffset, int length) throws IOException {
        int bs = dev.blockSize();
        long lba = byteOffset / bs;
        int inBlock = (int) (byteOffset % bs);
        int need = inBlock + length;
        int blocks = (need + bs - 1) / bs;
        byte[] bounce = new byte[blocks * bs];
        dev.read(lba, bounce, 0, bounce.length);
        System.arraycopy(bounce, inBlock, dst, dstOffset, length);
    }

    public byte[] readBytes(long byteOffset, int length) throws IOException {
        byte[] out = new byte[length];
        readBytes(byteOffset, out, 0, length);
        return out;
    }
}
