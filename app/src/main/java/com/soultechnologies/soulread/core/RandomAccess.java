package com.soultechnologies.soulread.core;

import java.io.Closeable;
import java.io.IOException;

/**
 * Positional reads from one file. This is what media playback needs: the player asks for a
 * few kilobytes at a position and then jumps somewhere else, so the file is never copied and
 * never held in memory.
 */
public interface RandomAccess extends Closeable {
    /** Reads up to {@code length} bytes at {@code position}; returns -1 at the end of the file. */
    int readAt(long position, byte[] dst, int dstOffset, int length) throws IOException;

    long size();

    @Override
    void close() throws IOException;
}
