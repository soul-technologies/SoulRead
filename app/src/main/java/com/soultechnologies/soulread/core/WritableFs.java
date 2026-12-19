package com.soultechnologies.soulread.core;

import java.io.IOException;
import java.io.OutputStream;

/** A filesystem this app can put files on. */
public interface WritableFs extends Fs {
    /** Creates a file of a known size; stream the bytes in with {@link #openWrite}. */
    FsEntry createFile(FsEntry dir, String name, long size) throws IOException;

    FsEntry createDirectory(FsEntry dir, String name) throws IOException;

    OutputStream openWrite(FsEntry file) throws IOException;

    /** Deletes a file or an empty directory from {@code dir}. */
    void delete(FsEntry dir, FsEntry entry) throws IOException;

    /** True when writing is allowed; when it is not, {@link #writeRefusal()} says why. */
    boolean writable();

    String writeRefusal();
}
