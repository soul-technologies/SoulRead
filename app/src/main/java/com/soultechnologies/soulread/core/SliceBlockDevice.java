package com.soultechnologies.soulread.core;

import java.io.IOException;

/** A window into another block device: one partition of a disk. */
public final class SliceBlockDevice implements BlockDevice {
    private final BlockDevice parent;
    private final long startLba;
    private final long blocks;

    public SliceBlockDevice(BlockDevice parent, long startLba, long blocks) {
        this.parent = parent;
        this.startLba = startLba;
        this.blocks = blocks;
    }

    @Override
    public int blockSize() {
        return parent.blockSize();
    }

    @Override
    public long blockCount() {
        return blocks;
    }

    @Override
    public void read(long lba, byte[] dst, int dstOffset, int length) throws IOException {
        if (lba < 0 || lba + (length / blockSize()) > blocks) {
            throw new IOException("read past the end of the partition at sector " + lba);
        }
        parent.read(startLba + lba, dst, dstOffset, length);
    }

    @Override
    public void write(long lba, byte[] src, int srcOffset, int length) throws IOException {
        if (lba < 0 || lba + (length / blockSize()) > blocks) {
            throw new IOException("write past the end of the partition at sector " + lba);
        }
        parent.write(startLba + lba, src, srcOffset, length);
    }

    @Override
    public boolean writable() {
        return parent.writable();
    }

    @Override
    public void flush() throws IOException {
        parent.flush();
    }

    @Override
    public void close() {
        // the parent owns the device
    }
}
