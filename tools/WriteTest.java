import com.soultechnologies.soulread.core.*;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Exercises the write path against a disk image.
 *
 *   write  &lt;image&gt; &lt;vol&gt;        create a fixed tree and print it as EXPECT lines
 *   fuzz   &lt;image&gt; &lt;n&gt; &lt;seed&gt;  run n random operations
 *   verify &lt;image&gt;                print the tree the reader sees
 *
 * The EXPECT lines use the same shape as the CI manifest, so a mounted view of the
 * image can be diffed against what the writer meant to write.
 */
public final class WriteTest {
    private static final String[] NAMES = {
            "hello.txt", "ملف عربي.txt", "notes-2026.md", "photo-01.jpg", "a-very-long-name-for-a-file.txt",
            "data.bin", "قائمة.txt", "readme", "backup.tar", "video clip.mp4"
    };

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: WriteTest <write|fuzz|verify> <image> [vol] [n] [seed]");
            System.exit(2);
        }
        String mode = args[0];
        File image = new File(args[1]);
        try (ImageBlockDevice dev = new ImageBlockDevice(image, true)) {
            List<Volume> volumes = PartitionTable.parse(dev);
            Volume v = volumes.get(0);
            BlockDevice vol = v.open(dev);
            FsType type = FsDetector.detect(vol);
            String journal = System.getProperty("journal");
            File journalDir = journal != null ? new File(journal)
                    : new File(image.getAbsolutePath() + ".journal");
            Fs fs = FsDetector.open(vol, journalDir);
            if (!(fs instanceof WritableFs)) {
                System.err.println(FsDetector.name(type) + " is read-only here");
                System.exit(3);
            }
            WritableFs writer = (WritableFs) fs;
            if (!writer.writable()) {
                System.err.println("refused: " + writer.writeRefusal());
                System.exit(4);
            }
            if ("write".equals(mode)) {
                int volIndex = args.length > 2 ? Integer.parseInt(args[2]) : 0;
                fixedTree(writer, volIndex);
            } else if ("fuzz".equals(mode)) {
                int ops = args.length > 2 ? Integer.parseInt(args[2]) : 100;
                long seed = args.length > 3 ? Long.parseLong(args[3]) : 1L;
                fuzz(writer, ops, seed);
            } else if ("growth".equals(mode)) {
                int count = args.length > 2 ? Integer.parseInt(args[2]) : 3000;
                growth(writer, count);
            } else if ("verify".equals(mode)) {
                walk(fs, null, "");
            } else {
                System.err.println("unknown mode " + mode);
                System.exit(2);
            }
        }
    }

    private static void fixedTree(WritableFs fs, int vol) throws Exception {
        writeFile(fs, null, "hello.txt", "hello from Soul Read\n".getBytes(StandardCharsets.UTF_8), vol);
        writeFile(fs, null, "ملف عربي طويل الاسم.txt", "محتوى عربي\n".getBytes(StandardCharsets.UTF_8), vol);
        writeFile(fs, null, "empty.txt", new byte[0], vol);
        writeFile(fs, null, "big.bin", pattern(300_000), vol);
        // A file made empty and then filled. This is the NTFS writer's own behaviour: its
        // first bytes sit inside the record, and once the record fills up they move out into
        // clusters. FAT and exFAT allocate the whole chain at creation from the size they are
        // given and their openWrite never extends it, so this case only means something on
        // NTFS - and the app always creates a file with its real size on those filesystems.
        if (fs instanceof NtfsWriter) {
            FsEntry grown = fs.createFile(null, "grown.bin", 0);
            try (OutputStream out = fs.openWrite(grown)) {
                out.write(pattern(5000));
            }
            expectFile(fs, null, "grown.bin", pattern(5000), vol, "");
        }
        FsEntry docs = fs.createDirectory(null, "docs");
        System.out.println("EXPECT|D|" + vol + "|docs");
        writeFile(fs, docs, "report.txt", "report body\n".getBytes(StandardCharsets.UTF_8), vol, "docs/");
        FsEntry deep = fs.createDirectory(docs, "deep");
        System.out.println("EXPECT|D|" + vol + "|docs/deep");
        writeFile(fs, deep, "notes.md", pattern(9000), vol, "docs/deep/");
        FsEntry many = fs.createDirectory(null, "many");
        System.out.println("EXPECT|D|" + vol + "|many");
        for (int i = 1; i <= 120; i++) {
            writeFile(fs, many, String.format("file-%03d.txt", i),
                    ("file " + i + "\n").getBytes(StandardCharsets.UTF_8), vol, "many/");
        }
        FsEntry arabic = fs.createDirectory(null, "مجلد عربي");
        System.out.println("EXPECT|D|" + vol + "|مجلد عربي");
        writeFile(fs, arabic, "قائمة.txt", pattern(4096), vol, "مجلد عربي/");
        // delete the empty file, then keep writing: the freed slot must be reusable
        for (FsEntry e : fs.list(null)) {
            if (e.name.equals("empty.txt")) {
                fs.delete(null, e);
            }
        }
        writeFile(fs, null, "after-delete.txt", "still writable\n".getBytes(StandardCharsets.UTF_8), vol);
        System.out.println("EXPECT|DELETED|" + vol + "|empty.txt");
        // rename changes the name in the record and the entry in the folder index;
        // move changes both and the parent the record points at
        byte[] body = "still writable\n".getBytes(StandardCharsets.UTF_8);
        fs.rename(null, find(fs, null, "after-delete.txt"), "renamed-file.txt");
        System.out.println("EXPECT|DELETED|" + vol + "|after-delete.txt");
        expectFile(fs, null, "renamed-file.txt", body, vol, "");
        // a folder is only deleted when it is empty, and then it goes completely
        FsEntry temp = fs.createDirectory(null, "temp");
        System.out.println("EXPECT|D|" + vol + "|temp");
        writeFile(fs, temp, "inside.txt", "x".getBytes(StandardCharsets.UTF_8), vol, "temp/");
        boolean refused = false;
        try {
            fs.delete(null, temp);
        } catch (java.io.IOException e) {
            refused = true;
        }
        if (!refused) {
            throw new IllegalStateException("deleting a folder that still holds a file was allowed");
        }
        System.out.println("EXPECT|DELETED|" + vol + "|temp/inside.txt");
        fs.delete(temp, find(fs, temp, "inside.txt"));
        fs.delete(null, temp);
        System.out.println("EXPECT|DELETED|" + vol + "|temp");
        fs.move(null, find(fs, null, "renamed-file.txt"), docs);
        System.out.println("EXPECT|DELETED|" + vol + "|renamed-file.txt");
        expectFile(fs, docs, "renamed-file.txt", body, vol, "docs/");
    }

    /**
     * One folder with many files in it: this is what grows the MFT (and its bitmap)
     * and the folder's own index until both have to move on. The image test runs it
     * and then asks fsck and the kernel whether the volume is still sound.
     */
    private static void growth(WritableFs fs, int count) throws Exception {
        FsEntry dir = fs.createDirectory(null, "grow");
        byte[] body = "growth\n".getBytes(StandardCharsets.UTF_8);
        for (int i = 1; i <= count; i++) {
            String name = String.format("g%05d.txt", i);
            FsEntry entry = fs.createFile(dir, name, body.length);
            try (OutputStream out = fs.openWrite(entry)) {
                out.write(body);
            }
            if (i % 500 == 0) {
                System.out.println("growth: " + i + " files");
            }
        }
        List<FsEntry> listing = fs.list(dir);
        if (listing.size() != count) {
            throw new IllegalStateException("the folder lists " + listing.size() + " entries, not " + count);
        }
        System.out.println("growth done: " + count + " files in one folder");
    }

    private static void writeFile(WritableFs fs, FsEntry dir, String name, byte[] data, int vol, String prefix)
            throws Exception {
        FsEntry entry = fs.createFile(dir, name, data.length);
        try (OutputStream out = fs.openWrite(entry)) {
            out.write(data);
        }
        List<FsEntry> listing = fs.list(dir);
        FsEntry found = null;
        for (FsEntry e : listing) {
            if (e.name.equals(name)) {
                found = e;
            }
        }
        if (found == null) {
            throw new IllegalStateException("just created " + name + " but the listing does not have it");
        }
        if (found.size != data.length) {
            throw new IllegalStateException(name + ": size " + found.size + " instead of " + data.length);
        }
        byte[] back = readAll(fs, found);
        if (!java.util.Arrays.equals(back, data)) {
            throw new IllegalStateException(name + ": the bytes read back differ from what was written");
        }
        System.out.println("EXPECT|F|" + vol + "|" + data.length + "|" + md5(data) + "|" + prefix + name);
    }

    private static void writeFile(WritableFs fs, FsEntry dir, String name, byte[] data, int vol) throws Exception {
        writeFile(fs, dir, name, data, vol, "");
    }

    private static FsEntry find(Fs fs, FsEntry dir, String name) throws Exception {
        for (FsEntry e : fs.list(dir)) {
            if (e.name.equals(name)) {
                return e;
            }
        }
        throw new IllegalStateException("no " + name + " in the listing");
    }

    /** Checks a file that is already there and prints the line the CI manifest compares. */
    private static void expectFile(WritableFs fs, FsEntry dir, String name, byte[] data, int vol,
                                   String prefix) throws Exception {
        FsEntry found = find(fs, dir, name);
        if (found.size != data.length) {
            throw new IllegalStateException(name + ": size " + found.size + " instead of " + data.length);
        }
        byte[] back = readAll(fs, found);
        if (!java.util.Arrays.equals(back, data)) {
            throw new IllegalStateException(name + ": the bytes read back differ");
        }
        System.out.println("EXPECT|F|" + vol + "|" + data.length + "|" + md5(data) + "|" + prefix + name);
    }

    private static void fuzz(WritableFs fs, int ops, long seed) throws Exception {
        int refusals = 0;
        Random random = new Random(seed);
        List<String> dirs = new ArrayList<>();
        dirs.add("");
        for (int i = 0; i < ops; i++) {
            String dirPath = dirs.get(random.nextInt(dirs.size()));
            FsEntry dir = resolve(fs, dirPath);
            int what = random.nextInt(10);
            try {
            if (what < 7) {
                String name = "f" + i + "-" + NAMES[random.nextInt(NAMES.length)];
                int size = random.nextInt(4) == 0 ? random.nextInt(200_000) : random.nextInt(2000);
                writeQuiet(fs, dir, name, pattern(size));
            } else if (what < 9) {
                String name = "d" + i;
                fs.createDirectory(dir, name);
                dirs.add(dirPath.isEmpty() ? name : dirPath + "/" + name);
            } else if (what == 9) {
                List<FsEntry> files = new ArrayList<>();
                for (FsEntry e : fs.list(dir)) {
                    if (!e.directory) {
                        files.add(e);
                    }
                }
                if (!files.isEmpty()) {
                    FsEntry victim = files.get(random.nextInt(files.size()));
                    fs.rename(dir, victim, "r" + i + "-" + NAMES[random.nextInt(NAMES.length)]);
                }
            } else {
                List<FsEntry> files = new ArrayList<>();
                for (FsEntry e : fs.list(dir)) {
                    if (!e.directory) {
                        files.add(e);
                    }
                }
                if (!files.isEmpty()) {
                    fs.delete(dir, files.get(random.nextInt(files.size())));
                }
            }
            } catch (java.io.IOException refused) {
                // a refusal is allowed (a full record, a name already there); anything else
                // still stops the run, so a real fault cannot hide in here
                refusals++;
                System.out.println("REFUSED after " + i + " operations: " + refused.getMessage());
            }
        }
        System.out.println("fuzz done: " + ops + " operations, seed " + seed + ", "
                + refusals + " refused");
    }

    private static void writeQuiet(WritableFs fs, FsEntry dir, String name, byte[] data) throws Exception {
        FsEntry entry = fs.createFile(dir, name, data.length);
        try (OutputStream out = fs.openWrite(entry)) {
            out.write(data);
        }
    }

    private static FsEntry resolve(Fs fs, String path) throws Exception {
        if (path.isEmpty()) {
            return null;
        }
        FsEntry current = null;
        for (String part : path.split("/")) {
            FsEntry next = null;
            for (FsEntry e : fs.list(current)) {
                if (e.name.equals(part) && e.directory) {
                    next = e;
                }
            }
            if (next == null) {
                return null;
            }
            current = next;
        }
        return current;
    }

    private static byte[] pattern(int size) {
        byte[] out = new byte[size];
        for (int i = 0; i < size; i++) {
            out[i] = (byte) (i * 31 + (i >> 8));
        }
        return out;
    }

    private static byte[] readAll(Fs fs, FsEntry entry) throws Exception {
        try (InputStream in = fs.open(entry)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static void walk(Fs fs, FsEntry dir, String prefix) throws Exception {
        List<FsEntry> entries = fs.list(dir);
        entries.sort((a, b) -> a.name.compareTo(b.name));
        for (FsEntry e : entries) {
            String path = prefix.isEmpty() ? e.name : prefix + "/" + e.name;
            if (e.directory) {
                System.out.println("D|" + path);
                walk(fs, e, path);
            } else {
                System.out.println("F|" + e.size + "|" + md5(readAll(fs, e)) + "|" + path);
            }
        }
    }

    private static String md5(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
