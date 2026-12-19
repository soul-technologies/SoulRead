package com.soultechnologies.soulread;

import com.soultechnologies.soulread.core.BlockDevice;

import java.io.IOException;

/** Adapts the USB mass storage session to the block device the filesystem readers use. */
public final class UsbBlockDevice implements BlockDevice {
    private final UsbMassStorage storage;

    public UsbBlockDevice(UsbMassStorage storage) {
        this.storage = storage;
    }

    @Override
    public int blockSize() {
        return storage.blockSize();
    }

    @Override
    public long blockCount() {
        return storage.blockCount();
    }

    @Override
    public void read(long lba, byte[] dst, int dstOffset, int length) throws IOException {
        storage.read(lba, dst, dstOffset, length);
    }

    @Override
    public void write(long lba, byte[] src, int srcOffset, int length) throws IOException {
        storage.write(lba, src, srcOffset, length);
    }

    @Override
    public boolean writable() {
        return storage.canWrite();
    }

    @Override
    public void flush() throws IOException {
        storage.flush();
    }

    @Override
    public void close() {
        storage.close();
    }
}
