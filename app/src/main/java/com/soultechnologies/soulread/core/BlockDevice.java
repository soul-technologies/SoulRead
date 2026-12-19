package com.soultechnologies.soulread.core;

import java.io.Closeable;
import java.io.IOException;

/**
 * A random-access block device. Reads are always aligned to {@link #blockSize()} and
 * {@code length} must be a multiple of it. Implementations may split a large request
 * into smaller transfers, but never return fewer bytes than asked for.
 */
public interface BlockDevice extends Closeable {
    int blockSize();

    long blockCount();

    void read(long lba, byte[] dst, int dstOffset, int length) throws IOException;

    /**
     * Writes sectors. A device that cannot write leaves this alone, and the filesystem
     * layer then refuses to open it for writing.
     */
    default void write(long lba, byte[] src, int srcOffset, int length) throws IOException {
        throw new IOException("this device is read-only");
    }

    /** True when {@link #write} does something. */
    default boolean writable() {
        return false;
    }

    /** Asks the device to push anything it is caching onto the medium. */
    default void flush() throws IOException {
    }

    @Override
    void close() throws IOException;
}
