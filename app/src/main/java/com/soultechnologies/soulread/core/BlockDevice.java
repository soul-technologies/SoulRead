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

    @Override
    void close() throws IOException;
}
