package com.soultechnologies.soulread.core;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** A block device backed by a disk image file. Used by the image tests. */
public final class ImageBlockDevice implements BlockDevice {
    private final RandomAccessFile file;
    private final int blockSize;
    private final long blocks;

    public ImageBlockDevice(File f) throws IOException {
        this(f, 512);
    }

    public ImageBlockDevice(File f, int blockSize) throws IOException {
        this.file = new RandomAccessFile(f, "r");
        this.blockSize = blockSize;
        this.blocks = file.length() / blockSize;
    }

    @Override
    public int blockSize() {
        return blockSize;
    }

    @Override
    public long blockCount() {
        return blocks;
    }

    @Override
    public void read(long lba, byte[] dst, int dstOffset, int length) throws IOException {
        if (length % blockSize != 0) {
            throw new IOException("unaligned read length " + length);
        }
        if (lba < 0 || lba + length / blockSize > blocks) {
            throw new IOException("read past the end of the image at sector " + lba);
        }
        file.seek(lba * blockSize);
        file.readFully(dst, dstOffset, length);
    }

    @Override
    public void close() throws IOException {
        file.close();
    }
}
