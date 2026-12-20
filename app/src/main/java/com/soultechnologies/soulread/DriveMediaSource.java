package com.soultechnologies.soulread;

import android.media.MediaDataSource;

import com.soultechnologies.soulread.core.RandomAccess;

import java.io.IOException;

/**
 * Feeds MediaPlayer straight from the drive: the player asks for a position, the filesystem
 * reads those sectors. Nothing is copied and the whole file is never in memory.
 */
final class DriveMediaSource extends MediaDataSource {
    private final RandomAccess source;

    DriveMediaSource(RandomAccess source) {
        this.source = source;
    }

    @Override
    public int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
        return source.readAt(position, buffer, offset, size);
    }

    @Override
    public long getSize() {
        return source.size();
    }

    @Override
    public void close() throws IOException {
        source.close();
    }
}
