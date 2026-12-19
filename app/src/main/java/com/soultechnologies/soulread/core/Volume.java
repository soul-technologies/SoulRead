package com.soultechnologies.soulread.core;

/** One partition (or the whole device when there is no partition table). */
public final class Volume {
    public final String scheme;
    public final int index;
    public final long startLba;
    public final long blockCount;
    public final String typeName;
    public final String name;

    public Volume(String scheme, int index, long startLba, long blockCount, String typeName, String name) {
        this.scheme = scheme;
        this.index = index;
        this.startLba = startLba;
        this.blockCount = blockCount;
        this.typeName = typeName;
        this.name = name == null ? "" : name;
    }

    public BlockDevice open(BlockDevice base) {
        if (startLba == 0 && blockCount == base.blockCount()) {
            return base;
        }
        return new SliceBlockDevice(base, startLba, blockCount);
    }

    @Override
    public String toString() {
        return scheme + " " + index + " [" + startLba + "+" + blockCount + "] " + typeName + " " + name;
    }
}
