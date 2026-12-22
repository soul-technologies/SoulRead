package com.soultechnologies.soulread.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A saved list of everything on one volume, so search and the media view do not have to walk a
 * two terabyte drive over USB every time. Walking it once is minutes; reading the saved list is
 * instant. It is only a cache: it is rebuilt when the volume changes, and every item carries the
 * cluster or record number the filesystem needs to open it.
 */
public final class VolumeIndex {

    public static final class Item {
        public final String path;
        public final String name;
        public final boolean directory;
        public final long size;
        public final long modified;
        public final long id;
        public final int flags;
        /** "video", "image", "audio" or "doc", from the name. */
        public final String kind;

        Item(String path, String name, boolean directory, long size, long modified, long id, int flags) {
            this.path = path;
            this.name = name;
            this.directory = directory;
            this.size = size;
            this.modified = modified;
            this.id = id;
            this.flags = flags;
            this.kind = MediaKind.of(name);
        }

        /** The entry a reader can open, without listing its folder first. */
        public FsEntry entry() {
            return new FsEntry(name, directory, size, modified, id, flags);
        }

        /** The folder this item lives in, "" for the root. */
        public String folder() {
            int slash = path.lastIndexOf('/');
            return slash > 0 ? path.substring(0, slash) : "";
        }
    }

    /**
     * The search filter: a substring of the name, a media kind, and the folder to stay inside.
     *
     * @param queryLower  lower-cased search text, or empty for everything
     * @param kind        "all", "video", "image", "audio" (see Fmt.kindOf)
     * @param scopePrefix a folder path to stay inside, or null/empty for the whole volume
     */
    public static boolean matches(Item it, String queryLower, String kind, String scopePrefix) {
        if (it == null || it.directory) {
            return false;
        }
        if (queryLower != null && !queryLower.isEmpty()
                && !it.name.toLowerCase(java.util.Locale.ROOT).contains(queryLower)) {
            return false;
        }
        if (kind != null && !kind.equals("all") && !kind.equals(it.kind)) {
            return false;
        }
        if (scopePrefix != null && !scopePrefix.isEmpty()) {
            if (!it.path.equals(scopePrefix) && !it.path.startsWith(scopePrefix + "/")) {
                return false;
            }
        }
        return true;
    }

    public interface Sink {
        void onProgress(int found, String folder);

        boolean isCancelled();
    }

    public static final class Result {
        public final List<Item> items = new ArrayList<>();
        public long builtAt;
        public boolean truncated;

        public int files() {
            int n = 0;
            for (Item i : items) {
                if (!i.directory) {
                    n++;
                }
            }
            return n;
        }

        public int folders() {
            return items.size() - files();
        }
    }

    private VolumeIndex() {
    }

    /** Walks the whole volume, breadth first, and stops at {@code maxItems}. */
    public static Result build(Fs fs, int maxItems, Sink sink) throws IOException {
        Result result = new Result();
        // plain lists: the root folder is represented by a null entry, which a deque refuses
        List<FsEntry> dirs = new ArrayList<>();
        List<String> paths = new ArrayList<>();
        dirs.add(null);
        paths.add("");
        for (int next = 0; next < dirs.size(); next++) {
            FsEntry dir = dirs.get(next);
            String base = paths.get(next);
            List<FsEntry> children;
            try {
                children = fs.list(dir);
            } catch (IOException e) {
                continue;
            }
            for (FsEntry child : children) {
                if (child.name.equals(".") || child.name.equals("..")) {
                    continue;
                }
                String path = base.isEmpty() ? child.name : base + "/" + child.name;
                result.items.add(new Item(path, child.name, child.directory, child.size,
                        child.modifiedMillis, child.id, child.flags));
                if (child.directory) {
                    dirs.add(child);
                    paths.add(path);
                }                if (result.items.size() >= maxItems) {
                    result.truncated = true;
                    result.builtAt = System.currentTimeMillis();
                    return result;
                }
            }
            if (sink != null) {
                if (sink.isCancelled()) {
                    result.truncated = true;
                    return result;
                }
                sink.onProgress(result.items.size(), base);
            }
        }
        result.builtAt = System.currentTimeMillis();
        return result;
    }

    public static List<Item> search(Result index, String query, int limit) {
        List<Item> out = new ArrayList<>();
        if (index == null) {
            return out;
        }
        String q = query == null ? "" : query.toLowerCase(Locale.ROOT);
        for (Item i : index.items) {
            if (q.isEmpty() || i.name.toLowerCase(Locale.ROOT).contains(q)) {
                out.add(i);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }

    public static void save(Result result, File out, String volumeKey) throws IOException {
        File parent = out.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("could not create the index folder");
        }
        File tmp = new File(out.getPath() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8")) {
            w.write("soulread-index\t1\t" + escape(volumeKey) + "\t" + result.builtAt + "\t"
                    + result.truncated + "\n");
            for (Item i : result.items) {
                w.write(escape(i.path));
                w.write('\t');
                w.write(escape(i.name));
                w.write('\t');
                w.write(i.directory ? "d" : "f");
                w.write('\t');
                w.write(Long.toString(i.size));
                w.write('\t');
                w.write(Long.toString(i.modified));
                w.write('\t');
                w.write(Long.toString(i.id));
                w.write('\t');
                w.write(Integer.toString(i.flags));
                w.write('\n');
            }
        }
        //noinspection ResultOfMethodCallIgnored
        out.delete();
        if (!tmp.renameTo(out)) {
            throw new IOException("could not save the index");
        }
    }

    /** The saved index, or null when there is none for this volume. */
    public static Result load(File in, String volumeKey) {
        if (in == null || !in.isFile()) {
            return null;
        }
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(new FileInputStream(in), "UTF-8"))) {
            String head = r.readLine();
            if (head == null) {
                return null;
            }
            String[] h = head.split("\t", -1);
            if (h.length < 5 || !"soulread-index".equals(h[0]) || !"1".equals(h[1])) {
                return null;
            }
            if (!h[2].equals(escape(volumeKey))) {
                return null;
            }
            Result result = new Result();
            result.builtAt = Long.parseLong(h[3]);
            result.truncated = Boolean.parseBoolean(h[4]);
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.split("\t", -1);
                if (f.length < 7) {
                    continue;
                }
                result.items.add(new Item(f[0], f[1], "d".equals(f[2]),
                        Long.parseLong(f[3]), Long.parseLong(f[4]),
                        Long.parseLong(f[5]), Integer.parseInt(f[6])));
            }
            return result;
        } catch (Exception e) {
            return null;
        }
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }
}
