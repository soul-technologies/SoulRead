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

    /** Renames a file or directory inside {@code dir}. */
    FsEntry rename(FsEntry dir, FsEntry entry, String newName) throws IOException;

    /** Moves a file or directory from {@code fromDir} to {@code toDir}. */
    FsEntry move(FsEntry fromDir, FsEntry entry, FsEntry toDir) throws IOException;

    /** True when writing is allowed; when it is not, {@link #writeRefusal()} says why. */
    boolean writable();

    String writeRefusal();
}
