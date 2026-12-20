import com.soultechnologies.soulread.core.*;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.security.MessageDigest;

/** Checks positional reads: sequential in odd chunks, then random seeks against the same bytes. */
public class RATest {
    public static void main(String[] a) throws Exception {
        File image = new File(a[0]);
        String path = a[1];
        try (ImageBlockDevice dev = new ImageBlockDevice(image, false)) {
            Volume v = PartitionTable.parse(dev).get(0);
            Fs fs = FsDetector.open(v.open(dev));
            FsEntry dir = null;
            FsEntry file = null;
            String[] parts = path.split("/");
            for (int i = 0; i < parts.length; i++) {
                if (parts[i].isEmpty()) {
                    continue;
                }
                FsEntry found = null;
                for (FsEntry e : fs.list(dir)) {
                    if (e.name.equals(parts[i])) {
                        found = e;
                    }
                }
                if (found == null) {
                    System.out.println("MISSING " + parts[i]);
                    return;
                }
                if (i == parts.length - 1) {
                    file = found;
                } else {
                    dir = found;
                }
            }
            if (file == null) {
                System.out.println("MISSING file");
                return;
            }
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            try (InputStream in = fs.open(file)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    all.write(buf, 0, n);
                }
            }
            byte[] whole = all.toByteArray();
            String want = hex(md5(whole));

            try (RandomAccess ra = fs.randomAccess(file)) {
                if (ra.size() != whole.length) {
                    System.out.println("FAIL size " + ra.size() + " vs " + whole.length);
                    return;
                }
                MessageDigest md = MessageDigest.getInstance("MD5");
                long pos = 0;
                byte[] buf = new byte[3000];
                while (pos < ra.size()) {
                    int n = ra.readAt(pos, buf, 0, buf.length);
                    if (n <= 0) {
                        break;
                    }
                    md.update(buf, 0, n);
                    pos += n;
                }
                String sequential = hex(md.digest());
                if (!sequential.equals(want)) {
                    System.out.println("FAIL sequential " + sequential + " vs " + want);
                    return;
                }
                // now jump around: the bytes at an offset must be the same however we got there
                java.util.Random r = new java.util.Random(7);
                for (int i = 0; i < 40; i++) {
                    long at = whole.length == 0 ? 0 : Math.abs(r.nextLong() % whole.length);
                    int len = (int) Math.min(1000, whole.length - at);
                    if (len <= 0) {
                        continue;
                    }
                    byte[] got = new byte[len];
                    int n = ra.readAt(at, got, 0, len);
                    if (n != len) {
                        System.out.println("FAIL short read at " + at + " (" + n + "/" + len + ")");
                        return;
                    }
                    for (int k = 0; k < len; k++) {
                        if (got[k] != whole[(int) at + k]) {
                            System.out.println("FAIL byte " + (at + k) + " differs");
                            return;
                        }
                    }
                }
                System.out.println("OK " + path + " size=" + whole.length + " md5=" + want
                        + " (sequential and 40 random seeks match)");
            }
        }
    }

    private static byte[] md5(byte[] data) throws Exception {
        return MessageDigest.getInstance("MD5").digest(data);
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append(String.format("%02x", x));
        }
        return sb.toString();
    }
}
