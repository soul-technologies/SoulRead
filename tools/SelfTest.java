import com.soultechnologies.soulread.core.*;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Walks every volume of a disk image and prints a manifest:
 *
 *   VOL|<index>|<scheme>|<startLba>|<blocks>|<fs>|<label>|<totalBytes>
 *   D|<vol>|<path>
 *   F|<vol>|<size>|<md5>|<path>
 *
 * The CI image test diffs this against what the mounted filesystem really holds.
 */
public final class SelfTest {
    private static int errors = 0;

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: SelfTest <image>...");
            System.exit(2);
        }
        List<String> lines = new ArrayList<>();
        for (String path : args) {
            File f = new File(path);
            if (!f.isFile()) {
                System.err.println("missing image " + path);
                errors++;
                continue;
            }
            try (ImageBlockDevice dev = new ImageBlockDevice(f)) {
                walk(dev, lines);
            } catch (Exception e) {
                System.err.println("IMAGE FAILED " + path + ": " + e);
                e.printStackTrace();
                errors++;
            }
        }
        Collections.sort(lines);
        for (String l : lines) {
            System.out.println(l);
        }
        System.err.println("errors=" + errors);
        System.exit(errors == 0 ? 0 : 1);
    }

    private static void walk(BlockDevice dev, List<String> lines) throws IOException {
        List<Volume> volumes = PartitionTable.parse(dev);
        for (Volume v : volumes) {
            BlockDevice volDev = v.open(dev);
            FsType type = FsDetector.detect(volDev);
            String fsName = FsDetector.name(type);
            Fs fs;
            try {
                fs = FsDetector.open(volDev);
            } catch (IOException e) {
                System.err.println("volume " + v.index + " not readable: " + e);
                e.printStackTrace();
                lines.add("VOL|" + v.index + "|" + v.scheme + "|" + v.startLba + "|" + v.blockCount
                        + "|" + fsName + "|" + v.name + "|-1|ERROR " + e);
                continue;
            }
            lines.add("VOL|" + v.index + "|" + v.scheme + "|" + v.startLba + "|" + v.blockCount
                    + "|" + fs.typeName() + "|" + (v.name.isEmpty() ? fs.label() : v.name) + "|" + fs.totalBytes());
            walkDir(fs, null, "", v.index, lines);
        }
    }

    private static void walkDir(Fs fs, FsEntry dir, String prefix, int vol, List<String> lines) throws IOException {
        List<FsEntry> entries = fs.list(dir);
        for (FsEntry e : entries) {
            String path = prefix.isEmpty() ? e.name : prefix + "/" + e.name;
            if (e.directory) {
                lines.add("D|" + vol + "|" + path);
                walkDir(fs, e, path, vol, lines);
            } else {
                String md5;
                try (InputStream in = fs.open(e)) {
                    md5 = md5(in);
                }
                lines.add("F|" + vol + "|" + e.size + "|" + md5 + "|" + path);
            }
        }
    }

    private static String md5(InputStream in) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }
}
