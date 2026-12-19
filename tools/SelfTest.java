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
            if (type == FsType.NTFS) {
                dumpNtfs(volDev);
            }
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

    private static void dumpNtfs(BlockDevice dev) throws IOException {
        byte[] b = new byte[dev.blockSize()];
        dev.read(0, b, 0, b.length);
        int bps = Bytes.u16(b, 11);
        int spc = Bytes.u8(b, 13);
        long total = Bytes.u64(b, 40);
        long mft = Bytes.u64(b, 48);
        int cpr = b[64];
        int cpi = b[68];
        System.err.println("NTFSDBG bps=" + bps + " spc=" + spc + " total=" + total
                + " mft=" + mft + " cpr=" + cpr + " cpi=" + cpi);
        int recSize = cpr > 0 ? cpr * bps * spc : (1 << Math.min(16, -cpr));
        byte[] rec = new byte[recSize];
        long off = mft * (long) bps * spc;
        dev.read(off / bps, rec, 0, recSize);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 16; i++) {
            sb.append(String.format("%02x", rec[i]));
        }
        System.err.println("NTFSDBG recSize=" + recSize + " off=" + off + " head=" + sb
                + " usaOff=" + Bytes.u16(rec, 4) + " usaCount=" + Bytes.u16(rec, 6)
                + " tail0=" + (rec[510] & 0xFF) + "," + (rec[511] & 0xFF)
                + " tail1=" + (rec[1022] & 0xFF) + "," + (rec[1023] & 0xFF)
                + " usn=" + (rec[Bytes.u16(rec, 4)] & 0xFF));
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
