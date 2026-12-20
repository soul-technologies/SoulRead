package com.soultechnologies.soulread.core;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/** A read-only filesystem on one volume. */
public interface Fs {
    /** "NTFS", "exFAT", "FAT32", "FAT16" or "FAT12". */
    String typeName();

    /** The volume label, or an empty string. */
    String label();

    /** Lists a directory. Pass null for the root. */
    List<FsEntry> list(FsEntry dir) throws IOException;

    /** Opens a file for reading. */
    InputStream open(FsEntry file) throws IOException;

    /**
     * A seekable view of one file, for playing or showing it without copying it first.
     * Filesystems that cannot do this throw and the app falls back to a copy.
     */
    RandomAccess randomAccess(FsEntry file) throws IOException;

    /** Free space in bytes, or -1 when the filesystem does not say cheaply. */
    long freeBytes();

    /** Total size in bytes, or -1 when unknown. */
    long totalBytes();

    /** Sector size in bytes, or 512 if unspecified. */
    default int sectorSize() {
        return 512;
    }

    /** Cluster (allocation unit) size in bytes, or 0 if unknown. */
    default int clusterSize() {
        return 0;
    }
}
