package com.soultechnologies.soulread.core;

/** One entry in a directory listing. */
public final class FsEntry {
    public final String name;
    public final boolean directory;
    public final long size;
    public final long modifiedMillis;
    /** NTFS: MFT record number. FAT/exFAT: first cluster of the file or directory. */
    public final long id;
    /** Filesystem specific. exFAT uses bit 1 for "clusters are contiguous" (NoFatChain). */
    public final int flags;
    /**
     * The folder this entry was listed from, when a writer needs to go back and change the
     * entry itself (a folder that grows has to have its size updated where it lives).
     * Null means the volume root.
     */
    public FsEntry parent;

    public FsEntry(String name, boolean directory, long size, long modifiedMillis, long id) {
        this(name, directory, size, modifiedMillis, id, 0);
    }

    public FsEntry(String name, boolean directory, long size, long modifiedMillis, long id, int flags) {
        this.name = name;
        this.directory = directory;
        this.size = size;
        this.modifiedMillis = modifiedMillis;
        this.id = id;
        this.flags = flags;
    }

    @Override
    public String toString() {
        return (directory ? "D " : "F ") + name + " (" + size + ")";
    }
}
