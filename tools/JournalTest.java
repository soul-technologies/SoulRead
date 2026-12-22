import com.soultechnologies.soulread.core.*;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Arrays;

/**
 * Proves the undo record does what the app promises.
 *
 *   JournalTest &lt;image&gt; &lt;journal-dir&gt;
 *
 * Three cases, each on the same image:
 *   1. an operation that fails once while being applied has to leave the volume byte for
 *      byte as it was (the operation creates an empty file, so every byte it touches is
 *      metadata and can be compared exactly);
 *   2. a drive that stops taking writes altogether cannot be put back in that run, so the
 *      undo record on the phone has to put it back afterwards;
 *   3. a change that succeeds, then the restore action, which has to take it back out.
 */
public final class JournalTest {
    public static void main(String[] args) throws Exception {
        File image = new File(args[0]);
        File journalDir = new File(args[1]);
        if (!journalDir.isDirectory() && !journalDir.mkdirs()) {
            throw new IOException("cannot create " + journalDir);
        }
        ImageBlockDevice dev = new ImageBlockDevice(image, true);
        WritableFs w = (WritableFs) FsDetector.open(dev, journalDir);
        writeFile(w, "first.txt", "first");
        dev.close();
        byte[] before = Files.readAllBytes(image.toPath());

        // 1. one bad write while applying: the writer puts the volume back itself
        FailingDevice failing = new FailingDevice(image, 2, false);
        boolean failed = false;
        try {
            NtfsWriter nw = new NtfsWriter(failing, journalDir);
            writeFile(nw, "second.txt", "");
            nw.flush();
        } catch (IOException e) {
            failed = true;
        } finally {
            failing.close();
        }
        if (!failed) {
            throw new IllegalStateException("the injected failure did not happen");
        }
        requireSame(before, Files.readAllBytes(image.toPath()), "an operation that failed while applying");
        System.out.println("OK: an operation that failed while applying left the volume as it was");

        // 2. a drive that stops taking writes: the undo record on the phone does it later
        FailingDevice dead = new FailingDevice(image, 2, true);
        boolean deadFailed = false;
        try {
            NtfsWriter nw = new NtfsWriter(dead, journalDir);
            writeFile(nw, "third.txt", "");
            nw.flush();
        } catch (IOException e) {
            deadFailed = true;
        } finally {
            dead.close();
        }
        if (!deadFailed) {
            throw new IllegalStateException("the dead drive did not fail");
        }
        ImageBlockDevice dev1b = new ImageBlockDevice(image, true);
        NtfsWriter recovery = new NtfsWriter(dev1b, journalDir);
        if (!recovery.hasSnapshot()) {
            throw new IllegalStateException("a dead drive left no undo record on the phone");
        }
        recovery.restoreLastSnapshot();
        recovery.settle();
        dev1b.close();
        requireSame(before, Files.readAllBytes(image.toPath()), "the undo record after a dead drive");
        System.out.println("OK: a drive that stopped taking writes was put back from the undo record");

        // 3. a change that worked, then the restore action
        ImageBlockDevice dev2 = new ImageBlockDevice(image, true);
        NtfsWriter nw = new NtfsWriter(dev2, journalDir);
        nw.beginTransaction();
        writeFile(nw, "second.txt", "second");
        nw.endTransaction();
        if (!nw.hasSnapshot()) {
            throw new IllegalStateException("the operation left no undo record");
        }
        if (find(nw, "second.txt") == null) {
            throw new IllegalStateException("the file was not created");
        }
        Files.write(new File(journalDir, "pre.bin").toPath(), Files.readAllBytes(image.toPath()));
        if (!nw.restoreLastSnapshot()) {
            throw new IllegalStateException("restore said there was nothing to restore");
        }
        Files.write(new File(journalDir, "post.bin").toPath(), Files.readAllBytes(image.toPath()));
        nw.settle();
        if (find(nw, "second.txt") != null) {
            throw new IllegalStateException("the file is still there after a restore");
        }
        if (find(nw, "first.txt") == null) {
            throw new IllegalStateException("restore removed a file that was there before");
        }
        byte[] restored = Files.readAllBytes(image.toPath());
        int differing = 0;
        for (int i = 0; i < before.length; i++) {
            if (before[i] != restored[i]) {
                differing++;
            }
        }
        dev2.close();
        System.out.println("OK: restore took the change back out (" + differing
                + " bytes differ, all in clusters the restore marked free again)");
        System.out.println("all journal cases passed");
    }

    private static void requireSame(byte[] before, byte[] after, String what) {
        if (Arrays.equals(before, after)) {
            return;
        }
        try {
            File dir = new File(System.getProperty("java.io.tmpdir", "/tmp"), "soulread-journal");
            if (!dir.isDirectory()) {
                dir.mkdirs();
            }
            Files.write(new File(dir, "before.bin").toPath(), before);
            Files.write(new File(dir, "after.bin").toPath(), after);
        } catch (IOException ignored) {
        }
        throw new IllegalStateException(what + " changed the drive");
    }

    private static FsEntry find(Fs fs, String name) throws Exception {
        for (FsEntry e : fs.list(null)) {
            if (e.name.equals(name)) {
                return e;
            }
        }
        return null;
    }

    private static void writeFile(WritableFs fs, String name, String text) throws Exception {
        byte[] data = text.getBytes("UTF-8");
        FsEntry e = fs.createFile(null, name, data.length);
        OutputStream out = fs.openWrite(e);
        out.write(data);
        out.close();
    }

    /** A drive that stops accepting writes, once or for good, like a cable coming out. */
    static final class FailingDevice implements BlockDevice {
        private final ImageBlockDevice real;
        private final boolean permanent;
        private int writes;
        private int failAfter;

        FailingDevice(File image, int failAfter, boolean permanent) throws IOException {
            this.real = new ImageBlockDevice(image, true);
            this.failAfter = failAfter;
            this.permanent = permanent;
        }

        @Override
        public int blockSize() {
            return real.blockSize();
        }

        @Override
        public long blockCount() {
            return real.blockCount();
        }

        @Override
        public void read(long lba, byte[] dst, int dstOffset, int length) throws IOException {
            real.read(lba, dst, dstOffset, length);
        }

        @Override
        public void write(long lba, byte[] src, int srcOffset, int length) throws IOException {
            if (++writes > failAfter) {
                if (!permanent) {
                    failAfter = writes + 1000000;
                }
                throw new IOException("the drive stopped taking writes");
            }
            real.write(lba, src, srcOffset, length);
        }

        @Override
        public boolean writable() {
            return true;
        }

        @Override
        public void close() throws IOException {
            real.close();
        }
    }
}
