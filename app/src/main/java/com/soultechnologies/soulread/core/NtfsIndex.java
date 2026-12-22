package com.soultechnologies.soulread.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The $I30 index of one directory: a B+ tree of file name entries.
 *
 * Entries live in the directory's $INDEX_ROOT attribute while they fit, then in
 * 4 KB index blocks held by $INDEX_ALLOCATION, with the root becoming the first
 * node of the tree. Every entry carries the file name key and the MFT reference
 * of the file it names, and entries are ordered by the case folded name, which
 * is the order Windows and ntfs-3g search by.
 *
 * Insertion splits a full block and pushes the median entry up; deletion takes
 * the entry out and frees a block that becomes empty, moving the parent's
 * pointer with it. Both paths are modelled on libntfs-3g's index code, because
 * a tree Windows reads has to be built the way Windows builds it.
 */
final class NtfsIndex {
    private final NtfsWriter w;
    private final NtfsRecord dir;
    private final Node root;
    private final Map<Long, Node> blocks = new LinkedHashMap<Long, Node>();
    private final List<Long> dirty = new ArrayList<Long>();
    private boolean rootDirty;
    private long freeHint;
    private long nextBlockVcn;

    NtfsIndex(NtfsWriter w, NtfsRecord dir) throws IOException {
        this.w = w;
        this.dir = dir;
        NtfsRecord.Attr ir = dir.attr(NtfsRecord.ATTR_INDEX_ROOT, NtfsWriter.INDEX_NAME);
        if (ir == null || ir.nonResident) {
            throw new IOException("this folder has no index this writer understands");
        }
        byte[] v = ir.residentValue();
        if (v.length < 32) {
            throw new IOException("the folder index is damaged");
        }
        long indexBlockSize = Bytes.u32(v, 8);
        if (indexBlockSize != w.indexBlockSize()) {
            throw new IOException("the folder index uses a block size this writer does not expect");
        }
        root = new Node();
        root.isRoot = true;
        root.capacity = w.rootIndexCapacity(dir, ir);
        root.entriesOffset = 16;
        root.leaf = (Bytes.u8(v, 16 + 12) & 1) == 0;
        parseEntries(v, 16, root);
        NtfsRecord.Attr ia = dir.attr(NtfsRecord.ATTR_INDEX_ALLOCATION, NtfsWriter.INDEX_NAME);
        if (ia != null && ia.nonResident) {
            loadBlocks(ia);
        }
        nextBlockVcn = 0;
        for (Long vcn : blocks.keySet()) {
            nextBlockVcn = Math.max(nextBlockVcn, vcn + w.clustersPerBlock());
        }
    }

    private void loadBlocks(NtfsRecord.Attr ia) throws IOException {
        long blockSize = w.indexBlockSize();
        long total = ia.dataSize / blockSize;
        for (long i = 0; i < total; i++) {
            long vcn = i * w.clustersPerBlock();
            byte[] raw = new byte[(int) blockSize];
            readStream(ia, vcn * (long) w.clusterSize(), raw);
            Node n = parseBlock(raw, vcn);
            if (n != null) {
                blocks.put(vcn, n);
            }
        }
    }

    private void readStream(NtfsRecord.Attr a, long offset, byte[] dst) throws IOException {
        int done = 0;
        long pos = offset;
        while (done < dst.length) {
            long vcn = pos / w.clusterSize();
            int inCluster = (int) (pos % w.clusterSize());
            long[] run = runFor(a.runs, vcn);
            if (run == null) {
                throw new IOException("read past the end of the folder index");
            }
            long left = (run[2] - (vcn - run[0])) * (long) w.clusterSize() - inCluster;
            int n = (int) Math.min(dst.length - done, left);
            long byteOffset = (run[1] + (vcn - run[0])) * (long) w.clusterSize() + inCluster;
            RunList.readAligned(w.dev(), byteOffset, dst, done, n);
            done += n;
            pos += n;
        }
    }

    private static long[] runFor(List<long[]> runs, long vcn) {
        for (long[] r : runs) {
            if (vcn >= r[0] && vcn < r[0] + r[2]) {
                return r;
            }
        }
        return null;
    }

    private Node parseBlock(byte[] raw, long vcn) {
        if (!Bytes.matches(raw, 0, "INDX")) {
            return null;
        }
        int usaOffset = Bytes.u16(raw, 4);
        int usaCount = Bytes.u16(raw, 6);
        if (!NtfsFs.applyFixup(raw, w.bytesPerSector(), usaOffset, usaCount)) {
            return null;
        }
        Node n = new Node();
        n.isRoot = false;
        n.vcn = vcn;
        n.capacity = w.indexBlockSize() - 24;
        n.entriesOffset = (int) Bytes.u32(raw, 24);
        n.leaf = (Bytes.u8(raw, 24 + 12) & 1) == 0;
        parseEntries(raw, 24, n);
        return n;
    }

    private void parseEntries(byte[] raw, int headerOffset, Node n) {
        long entriesOffset = Bytes.u32(raw, headerOffset);
        long indexLength = Bytes.u32(raw, headerOffset + 4);
        int pos = headerOffset + (int) entriesOffset;
        int end = headerOffset + (int) indexLength;
        if (end > raw.length) {
            end = raw.length;
        }
        while (pos + 16 <= end) {
            Ent e = new Ent();
            e.mref = Bytes.u64(raw, pos) & 0xFFFFFFFFFFFFL;
            int len = Bytes.u16(raw, pos + 8);
            int keyLen = Bytes.u16(raw, pos + 10);
            int flags = Bytes.u16(raw, pos + 12);
            if (len < 16 || pos + len > end) {
                break;
            }
            e.end = (flags & 0x02) != 0;
            if ((flags & 0x01) != 0 && len >= 24) {
                e.child = Bytes.u64(raw, pos + len - 8);
            }
            if (!e.end && keyLen > 0 && pos + 16 + keyLen <= pos + len) {
                e.key = new byte[keyLen];
                System.arraycopy(raw, pos + 16, e.key, 0, keyLen);
            }
            n.ents.add(e);
            pos += len;
        }
        if (n.ents.isEmpty() || !n.ents.get(n.ents.size() - 1).end) {
            Ent e = new Ent();
            e.end = true;
            n.ents.add(e);
        }
        n.entriesOffset = (int) entriesOffset;
    }

    // ------------------------------------------------------------------ insert

    void insert(byte[] key, long mref) throws IOException {
        for (int guard = 0; guard < 96; guard++) {
            Path path = descend(key, true);
            Node n = path.last();
            Ent e = new Ent();
            e.mref = mref;
            e.key = key;
            if (n.isRoot) {
                // the record's free space moves as the index allocation and bitmap grow
                n.capacity = w.rootIndexCapacity(dir,
                        dir.attr(NtfsRecord.ATTR_INDEX_ROOT, NtfsWriter.INDEX_NAME));
            }
            if (fits(n, e.length())) {
                n.ents.add(path.pos.get(path.pos.size() - 1), e);
                touch(n);
                return;
            }
            if (n.isRoot) {
                reparent();
            } else {
                split(n, path);
            }
        }
        throw new IOException("the folder index would not take the new name");
    }

    private boolean fits(Node n, int length) {
        return n.length() + length <= n.capacity;
    }

    /** Walks down to the node where {@code key} belongs. */
    private Path descend(byte[] key, boolean insert) throws IOException {
        Path path = new Path();
        Node n = root;
        for (int depth = 0; depth < 32; depth++) {
            int i = 0;
            long child = -1;
            for (; i < n.ents.size(); i++) {
                Ent e = n.ents.get(i);
                if (e.end) {
                    child = e.child;
                    break;
                }
                int cmp = collate(key, e.key);
                if (cmp == 0) {
                    if (insert) {
                        throw new IOException("a file with that name is already in the folder");
                    }
                    child = -1;
                    break;
                }
                if (cmp < 0) {
                    child = e.child;
                    break;
                }
            }
            path.nodes.add(n);
            path.pos.add(i);
            if (child < 0) {
                return path;
            }
            n = block(child);
        }
        throw new IOException("the folder index is too deep");
    }

    private Node block(long vcn) throws IOException {
        Node n = blocks.get(vcn);
        if (n == null) {
            throw new IOException("the folder index points at a block that is not there");
        }
        return n;
    }

    private void split(Node n, Path path) throws IOException {
        int count = n.ents.size() - 1;
        if (count < 2) {
            throw new IOException("a folder index block is too full to split");
        }
        int median = count / 2 - 1;
        Ent med = n.ents.get(median);
        long newVcn = allocBlock();
        Node dst = new Node();
        dst.isRoot = false;
        dst.vcn = newVcn;
        blocks.put(newVcn, dst);
        dst.capacity = n.capacity;
        dst.entriesOffset = n.entriesOffset;
        dst.leaf = n.leaf;
        List<Ent> tail = new ArrayList<Ent>(n.ents.subList(median + 1, n.ents.size()));
        n.ents.subList(median + 1, n.ents.size()).clear();
        dst.ents.addAll(tail);
        n.ents.remove(median);
        // the lower half needs its own end marker, pointing at the child the median had
        Ent end = new Ent();
        end.end = true;
        end.child = med.child;
        n.ents.add(end);
        Node parent = path.nodes.get(path.nodes.size() - 2);
        int pos = path.pos.get(path.pos.size() - 2);
        long oldChild = parent.ents.get(pos).child;
        Ent up = new Ent();
        up.mref = med.mref;
        up.key = med.key;
        up.child = oldChild;
        parent.ents.add(pos, up);
        parent.ents.get(pos + 1).child = newVcn;
        touch(n);
        touch(dst);
        touch(parent);
        if (parent.isRoot) {
            parent.capacity = w.rootIndexCapacity(dir,
                    dir.attr(NtfsRecord.ATTR_INDEX_ROOT, NtfsWriter.INDEX_NAME));
            if (parent.length() > parent.capacity) {
                // the root is full: push the whole level down into a block, nothing is lost
                reparent();
            }
        } else if (parent.length() > parent.capacity) {
            Path above = new Path();
            above.nodes.addAll(path.nodes.subList(0, path.nodes.size() - 1));
            above.pos.addAll(path.pos.subList(0, path.pos.size() - 1));
            split(parent, above);
        }
    }

    /** Turns a root-only index into a root plus one index block holding everything. */
    private void reparent() throws IOException {
        ensureAllocationAttrs();
        long vcn = allocBlock();
        Node dst = new Node();
        dst.isRoot = false;
        dst.vcn = vcn;
        blocks.put(vcn, dst);
        dst.capacity = w.indexBlockSize() - 24;
        dst.entriesOffset = NtfsRecord.align8(40 + (w.indexBlockSize() / w.bytesPerSector() + 1) * 2);
        dst.leaf = root.leaf;
        dst.ents.addAll(root.ents);
        root.ents.clear();
        Ent end = new Ent();
        end.end = true;
        end.child = vcn;
        root.ents.add(end);
        root.leaf = false;
        root.capacity = w.rootIndexCapacity(dir, dir.attr(NtfsRecord.ATTR_INDEX_ROOT, NtfsWriter.INDEX_NAME));
        touch(dst);
        rootDirty = true;
    }

    private void ensureAllocationAttrs() throws IOException {
        NtfsRecord.Attr bitmap = dir.attr(NtfsRecord.ATTR_BITMAP, NtfsWriter.INDEX_NAME);
        if (bitmap == null) {
            byte[] v = new byte[8];
            dir.add(NtfsRecord.Attr.resident(NtfsRecord.ATTR_BITMAP, NtfsWriter.INDEX_NAME, v));
        }
        NtfsRecord.Attr ia = dir.attr(NtfsRecord.ATTR_INDEX_ALLOCATION, NtfsWriter.INDEX_NAME);
        if (ia == null) {
            ia = NtfsRecord.Attr.nonResident(NtfsRecord.ATTR_INDEX_ALLOCATION, NtfsWriter.INDEX_NAME);
            ia.dataSize = 0;
            ia.initSize = 0;
            ia.allocSize = 0;
            dir.add(ia);
        }
        rootDirty = true;
    }

    /** Allocates one index block: its VCN, its clusters and its bit in the bitmap. */
    private long allocBlock() throws IOException {
        NtfsRecord.Attr bitmap = dir.attr(NtfsRecord.ATTR_BITMAP, NtfsWriter.INDEX_NAME);
        if (bitmap == null || bitmap.nonResident) {
            throw new IOException("this folder's index bitmap is not one this writer handles");
        }
        NtfsBitmap bm = new NtfsBitmap(w.dev(), w.clusterSize(), bitmap);
        long bit = bm.findFreeRun(1, freeHint);
        if (bit < 0) {
            bit = bm.findFreeRun(1, 0);
        }
        if (bit < 0) {
            // every slot the bitmap covers is taken: give it 64 more, in the record
            byte[] before = bitmap.residentValue().clone();
            bm.grow(bm.bits() + 64);
            if (dir.freeBytes() < 0) {
                bitmap.setResidentValue(before);
                throw new IOException("this folder has grown past what its record can index");
            }
            bit = bm.findFreeRun(1, freeHint);
            if (bit < 0) {
                throw new IOException("this folder's index has no free block slot");
            }
        }
        long vcn = bit * w.clustersPerBlock();
        NtfsRecord.Attr ia = dir.attr(NtfsRecord.ATTR_INDEX_ALLOCATION, NtfsWriter.INDEX_NAME);
        ensureAllocationCovers(ia, vcn + w.clustersPerBlock());
        bm.set(bit, true);
        freeHint = bit + 1;
        nextBlockVcn = Math.max(nextBlockVcn, vcn + w.clustersPerBlock());
        return vcn;
    }

    /** Makes sure $INDEX_ALLOCATION has clusters for the first {@code clusters} clusters. */
    private void ensureAllocationCovers(NtfsRecord.Attr ia, long clusters) throws IOException {
        long have = ia.clusters();
        if (have >= clusters) {
            return;
        }
        // a block at a time would leave a run per block, and the run list lives in the
        // folder's own record: take at least sixteen blocks in one go
        long need = Math.max(clusters - have, 16);
        long lcn = w.allocClusterRun(need);
        ia.runs.add(new long[]{have, lcn, need});
        ia.dataSize = (have + need) * (long) w.clusterSize();
        ia.initSize = ia.dataSize;
        ia.syncSizes(w.clusterSize());
        rootDirty = true;
    }

    private void freeBlock(long vcn) throws IOException {
        NtfsRecord.Attr bitmap = dir.attr(NtfsRecord.ATTR_BITMAP, NtfsWriter.INDEX_NAME);
        if (bitmap == null) {
            return;
        }
        NtfsBitmap bm = new NtfsBitmap(w.dev(), w.clusterSize(), bitmap);
        long bit = vcn / w.clustersPerBlock();
        bm.set(bit, false);
        blocks.remove(vcn);
    }

    private void touch(Node n) {
        if (n.isRoot) {
            rootDirty = true;
        } else if (!dirty.contains(n.vcn)) {
            dirty.add(n.vcn);
        }
    }

    // ------------------------------------------------------------------ delete

    void remove(byte[] key) throws IOException {
        Path path = descend(key, false);
        Node n = path.last();
        int pos = path.pos.get(path.pos.size() - 1);
        Ent e = n.ents.get(pos);
        if (e.end) {
            throw new IOException("that name is not in this folder");
        }
        if (e.child >= 0) {
            // an entry in a branch node: its successor from the leaf below takes its place
            List<Node> chain = new ArrayList<Node>(path.nodes);
            List<Integer> chainPos = new ArrayList<Integer>(path.pos);
            Node cur = block(e.child);
            while (true) {
                chain.add(cur);
                chainPos.add(0);
                Ent first = cur.ents.get(0);
                if (first.child < 0) {
                    break;
                }
                cur = block(first.child);
            }
            Ent succ = cur.ents.get(0);
            if (succ.end) {
                throw new IOException("the folder index has an empty block");
            }
            e.key = succ.key;
            e.mref = succ.mref;
            touch(n);
            removeLeafEntry(chain, chainPos);
            return;
        }
        if (n.isRoot || n.ents.size() > 2) {
            n.ents.remove(pos);
            touch(n);
            return;
        }
        removeLeafEntry(path.nodes, path.pos);
    }

    /** Takes an entry out of a block that would be left empty, and frees that block. */
    private void removeLeafEntry(List<Node> nodes, List<Integer> pos) throws IOException {
        int level = nodes.size() - 1;
        for (int guard = 0; guard < 32; guard++) {
            if (level <= 0) {
                leafify();
                return;
            }
            Node node = nodes.get(level);
            freeBlock(node.vcn);
            Node parent = nodes.get(level - 1);
            int pp = pos.get(level - 1);
            Ent pe = parent.ents.get(pp);
            if (!pe.end) {
                byte[] key = pe.key;
                long mref = pe.mref;
                parent.ents.remove(pp);
                touch(parent);
                insert(key, mref);
                return;
            }
            if (parent.ents.size() == 1) {
                if (parent.isRoot) {
                    leafify();
                    return;
                }
                level--;
                continue;
            }
            Ent prev = parent.ents.get(pp - 1);
            pe.child = prev.child;
            parent.ents.remove(pp - 1);
            touch(parent);
            insert(prev.key, prev.mref);
            return;
        }
        throw new IOException("the folder index would not give up the entry");
    }

    /** A directory with no index blocks: everything back in the root attribute. */
    private void leafify() throws IOException {
        for (Long vcn : new ArrayList<Long>(blocks.keySet())) {
            freeBlock(vcn);
        }
        blocks.clear();
        root.ents.clear();
        Ent end = new Ent();
        end.end = true;
        root.ents.add(end);
        root.leaf = true;
        dir.remove(dir.attr(NtfsRecord.ATTR_INDEX_ALLOCATION, NtfsWriter.INDEX_NAME));
        dir.remove(dir.attr(NtfsRecord.ATTR_BITMAP, NtfsWriter.INDEX_NAME));
        rootDirty = true;
    }

    // ------------------------------------------------------------------- write

    void flush() throws IOException {
        NtfsRecord.Attr ia = dir.attr(NtfsRecord.ATTR_INDEX_ALLOCATION, NtfsWriter.INDEX_NAME);
        for (Long vcn : dirty) {
            Node n = blocks.get(vcn);
            if (n != null && ia != null) {
                writeBlock(ia, n);
            }
        }
        dirty.clear();
        if (rootDirty) {
            NtfsRecord.Attr ir = dir.attr(NtfsRecord.ATTR_INDEX_ROOT, NtfsWriter.INDEX_NAME);
            ir.setResidentValue(rootValue());
            if (dir.freeBytes() < 0) {
                throw new IOException("the folder record has no room left for its index");
            }
        }
        rootDirty = false;
    }

    /** Drops index blocks past the last one in use, so the allocation matches the bitmap. */
    private void trimAllocation(NtfsRecord.Attr ia) throws IOException {
        NtfsRecord.Attr bitmap = dir.attr(NtfsRecord.ATTR_BITMAP, NtfsWriter.INDEX_NAME);
        if (bitmap == null) {
            return;
        }
        NtfsBitmap bm = new NtfsBitmap(w.dev(), w.clusterSize(), bitmap);
        long highest = -1;
        for (long bit = 0; bit < bm.bits(); bit++) {
            if (bm.get(bit)) {
                highest = bit;
            }
        }
        if (highest < 0) {
            return;
        }
        long wantBlocks = highest + 1;
        long wantBytes = wantBlocks * w.indexBlockSize();
        if (ia.dataSize > wantBytes) {
            ia.dataSize = wantBytes;
            ia.initSize = wantBytes;
        }
        long wantClusters = (wantBytes + w.clusterSize() - 1) / w.clusterSize();
        long haveClusters = ia.clusters();
        if (haveClusters > wantClusters) {
            long drop = haveClusters - wantClusters;
            while (drop > 0 && !ia.runs.isEmpty()) {
                long[] last = ia.runs.get(ia.runs.size() - 1);
                if (last[2] <= drop) {
                    w.freeClusters(last[1], last[2]);
                    ia.runs.remove(ia.runs.size() - 1);
                    drop -= last[2];
                } else {
                    w.freeClusters(last[1] + last[2] - drop, drop);
                    last[2] -= drop;
                    drop = 0;
                }
            }
            ia.syncSizes(w.clusterSize());
            ia.dataSize = Math.min(ia.dataSize, ia.allocSize);
            ia.initSize = ia.dataSize;
            ia.syncSizes(w.clusterSize());
        }
    }

    private void writeBlock(NtfsRecord.Attr ia, Node n) throws IOException {
        byte[] raw = blockBytes(n);
        int size = raw.length;
        int done = 0;
        long pos = n.vcn * (long) w.clusterSize();
        while (done < size) {
            long vcn = pos / w.clusterSize();
            int inCluster = (int) (pos % w.clusterSize());
            long[] run = runFor(ia.runs, vcn);
            if (run == null) {
                throw new IOException("write past the end of the folder index");
            }
            long left = (run[2] - (vcn - run[0])) * (long) w.clusterSize() - inCluster;
            int len = (int) Math.min(size - done, left);
            long byteOffset = (run[1] + (vcn - run[0])) * (long) w.clusterSize() + inCluster;
            w.writeAligned(byteOffset, raw, done, len);
            done += len;
            pos += len;
        }
    }

    private byte[] rootValue() {
        int len = 16 + root.length();
        byte[] v = new byte[len];
        NtfsRecord.put32(v, 0, NtfsRecord.ATTR_FILE_NAME);
        NtfsRecord.put32(v, 4, 1); // COLLATION_FILE_NAME
        NtfsRecord.put32(v, 8, w.indexBlockSize());
        v[12] = (byte) w.clustersPerBlock();
        NtfsRecord.put32(v, 16, 16);
        NtfsRecord.put32(v, 20, root.length());
        NtfsRecord.put32(v, 24, root.length());
        v[28] = (byte) (root.leaf ? 0 : 1);
        writeEntries(root, v, 16 + 16);
        return v;
    }

    private byte[] blockBytes(Node n) {
        byte[] raw = new byte[w.indexBlockSize()];
        int bps = w.bytesPerSector();
        int usaCount = raw.length / bps + 1;
        NtfsRecord.put32(raw, 0, 0x58444E49); // "INDX"
        NtfsRecord.put16(raw, 4, 40);
        NtfsRecord.put16(raw, 6, usaCount);
        NtfsRecord.put64(raw, 16, n.vcn);
        NtfsRecord.put32(raw, 24, n.entriesOffset);
        NtfsRecord.put32(raw, 28, n.length());
        NtfsRecord.put32(raw, 32, raw.length - 24);
        raw[36] = (byte) (n.leaf ? 0 : 1);
        writeEntries(n, raw, 24 + n.entriesOffset);
        NtfsRecord.put16(raw, 40, 1);
        for (int i = 1; i < usaCount; i++) {
            int pos = i * bps - 2;
            NtfsRecord.put16(raw, 40 + i * 2, Bytes.u16(raw, pos));
            NtfsRecord.put16(raw, pos, 1);
        }
        return raw;
    }

    private void writeEntries(Node n, byte[] dst, int start) {
        int p = start;
        for (Ent e : n.ents) {
            int len = e.length();
            NtfsRecord.put64(dst, p, e.mref & 0xFFFFFFFFFFFFL);
            NtfsRecord.put16(dst, p + 8, len);
            NtfsRecord.put16(dst, p + 10, e.key == null ? 0 : e.key.length);
            int flags = (e.end ? 0x02 : 0) | (e.child >= 0 ? 0x01 : 0);
            NtfsRecord.put16(dst, p + 12, flags);
            NtfsRecord.put16(dst, p + 14, 0);
            if (e.key != null) {
                System.arraycopy(e.key, 0, dst, p + 16, e.key.length);
            }
            if (e.child >= 0) {
                NtfsRecord.put64(dst, p + len - 8, e.child);
            }
            p += len;
        }
    }

    /** A readable dump of the tree, for the image tests. */
    String dump() {
        StringBuilder sb = new StringBuilder();
        sb.append("root leaf=").append(root.leaf).append(" cap=").append(root.capacity)
                .append(" len=").append(root.length()).append(" entries=").append(root.ents.size()).append("\n");
        appendEntries(sb, root, "  ");
        for (Map.Entry<Long, Node> e : blocks.entrySet()) {
            Node n = e.getValue();
            sb.append("block vcn=").append(n.vcn).append(" leaf=").append(n.leaf)
                    .append(" len=").append(n.length()).append(" entries=").append(n.ents.size()).append("\n");
            appendEntries(sb, n, "  ");
        }
        return sb.toString();
    }

    private static void appendEntries(StringBuilder sb, Node n, String pad) {
        for (Ent e : n.ents) {
            String name = "";
            if (e.key != null && e.key.length >= 66) {
                int len = e.key[64] & 0xFF;
                name = Bytes.utf16le(e.key, 66, Math.min(len, (e.key.length - 66) / 2));
            }
            sb.append(pad).append(e.end ? "END" : name).append(" mref=").append(e.mref)
                    .append(" child=").append(e.child).append(" len=").append(e.length()).append("\n");
        }
    }

    /** How many names the folder holds, not counting the index's own end marker. */
    int count() {
        int n = 0;
        for (Ent e : root.ents) {
            if (!e.end) {
                n++;
            }
        }
        for (Node node : blocks.values()) {
            for (Ent e : node.ents) {
                if (!e.end) {
                    n++;
                }
            }
        }
        return n;
    }

    // -------------------------------------------------------------- collation

    /** COLLATION_FILE_NAME: the case folded name decides the order. */
    private int collate(byte[] a, byte[] b) {
        int la = nameLength(a);
        int lb = nameLength(b);
        int n = Math.min(la, lb);
        for (int i = 0; i < n; i++) {
            int ca = w.upcase(Bytes.u16(a, 66 + i * 2));
            int cb = w.upcase(Bytes.u16(b, 66 + i * 2));
            if (ca != cb) {
                return ca < cb ? -1 : 1;
            }
        }
        if (la != lb) {
            return la < lb ? -1 : 1;
        }
        return 0;
    }

    private static int nameLength(byte[] key) {
        if (key == null || key.length < 66) {
            return 0;
        }
        int n = key[64] & 0xFF;
        if (66 + n * 2 > key.length) {
            n = (key.length - 66) / 2;
        }
        return n;
    }

    // -------------------------------------------------------------- structures

    static final class Ent {
        long mref;
        byte[] key;
        long child = -1;
        boolean end;

        int length() {
            int len = 16 + (key == null ? 0 : key.length) + (child >= 0 ? 8 : 0);
            return NtfsRecord.align8(len);
        }
    }

    static final class Node {
        boolean isRoot;
        long vcn;
        boolean leaf;
        int capacity;
        int entriesOffset = 16;
        final List<Ent> ents = new ArrayList<Ent>();

        int length() {
            int len = entriesOffset;
            for (Ent e : ents) {
                len += e.length();
            }
            return len;
        }
    }

    static final class Path {
        final List<Node> nodes = new ArrayList<Node>();
        final List<Integer> pos = new ArrayList<Integer>();

        Node last() {
            return nodes.get(nodes.size() - 1);
        }
    }
}
