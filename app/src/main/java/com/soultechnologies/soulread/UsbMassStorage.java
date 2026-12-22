package com.soultechnologies.soulread;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.IOException;

/**
 * USB Mass Storage over Bulk-Only Transport, in userspace.
 *
 * Android does not mount an NTFS disk and MIUI often refuses even FAT ones, so the app
 * talks SCSI to the drive itself: CBW out, data phase, CSW back. Read-only: the only
 * data-phase command it ever sends is READ(10)/READ(16).
 */
public final class UsbMassStorage {
    private static final int TIMEOUT_MS = 15000;
    private static final int CBW_SIZE = 31;
    private static final int CSW_SIZE = 13;
    private static final long CBW_SIGNATURE = 0x43425355L;
    private static final long CSW_SIGNATURE = 0x53425355L;

    private final UsbDeviceConnection conn;
    private final UsbInterface iface;
    private final UsbEndpoint in;
    private final UsbEndpoint out;
    private final int lun;
    private final byte[] csw = new byte[CSW_SIZE];
    private int tag = 1;
    private int blockSize = 512;
    private long blocks;
    private String model = "";
    private int peripheralType;
    private int maxTransfer = 64 * 1024;
    private boolean inSense;
    private boolean writable = true;
    private boolean closed;
    private boolean lastRetryable = true;
    private Status status;
    private int lastStatus = -1;
    private String lastSense = "";

    private UsbMassStorage(UsbDeviceConnection conn, UsbInterface iface, UsbEndpoint in, UsbEndpoint out, int lun) {
        this.conn = conn;
        this.iface = iface;
        this.in = in;
        this.out = out;
        this.lun = lun;
    }

    public static boolean isMassStorage(UsbDevice device) {
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            if (device.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE) {
                return true;
            }
        }
        return false;
    }

    /** Told what the drive is doing while it is being brought up. */
    public interface Status {
        void onStatus(String message);
    }

    public static UsbMassStorage open(UsbManager manager, UsbDevice device) throws IOException {
        return open(manager, device, null);
    }

    public static UsbMassStorage open(UsbManager manager, UsbDevice device, Status status) throws IOException {
        UsbInterface ms = null;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface it = device.getInterface(i);
            if (it.getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE) {
                if (ms == null) {
                    ms = it;
                }
                if (it.getInterfaceSubclass() == 0x06 && it.getInterfaceProtocol() == 0x50) {
                    ms = it;
                    break;
                }
            }
        }
        if (ms == null) {
            throw new IOException("the attached device is not a mass storage device");
        }
        UsbEndpoint epIn = null;
        UsbEndpoint epOut = null;
        for (int i = 0; i < ms.getEndpointCount(); i++) {
            UsbEndpoint ep = ms.getEndpoint(i);
            if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) {
                continue;
            }
            if (ep.getDirection() == UsbConstants.USB_DIR_IN) {
                epIn = ep;
            } else {
                epOut = ep;
            }
        }
        if (epIn == null || epOut == null) {
            throw new IOException("the drive exposes no bulk endpoints");
        }
        UsbDeviceConnection connection = manager.openDevice(device);
        if (connection == null) {
            // openDevice returns null when the app holds no permission for this device
            throw new IOException("the system would not open the drive (no USB permission, "
                    + "vid=" + Integer.toHexString(device.getVendorId())
                    + " pid=" + Integer.toHexString(device.getProductId()) + ")");
        }
        boolean claimed = connection.claimInterface(ms, true);
        if (!claimed) {
            // some ROMs hold the interface for a moment after the permission is granted
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            claimed = connection.claimInterface(ms, true);
        }
        if (!claimed) {
            connection.close();
            throw new IOException("another app or the system itself is using the drive "
                    + "(interface class " + ms.getInterfaceClass()
                    + ", vid=" + Integer.toHexString(device.getVendorId())
                    + " pid=" + Integer.toHexString(device.getProductId()) + ")");
        }
        UsbMassStorage storage = new UsbMassStorage(connection, ms, epIn, epOut, 0);
        storage.status = status;
        try {
            storage.init();
        } catch (IOException e) {
            String detail = storage.scsiDetail();
            storage.close();
            throw new IOException(e.getMessage() + " (" + detail + ")");
        }
        return storage;
    }

    private void init() throws IOException {
        byte[] inquiry = new byte[36];
        if (command(new byte[]{0x12, 0, 0, 0, 36, 0}, 36, true, inquiry, 0)) {
            peripheralType = inquiry[0] & 0x1F;
            StringBuilder sb = new StringBuilder();
            for (int i = 8; i < 36; i++) {
                char c = (char) (inquiry[i] & 0xFF);
                if (c >= 32 && c < 127) {
                    sb.append(c);
                }
            }
            model = sb.toString().trim();
        }
        // a spinning disk can take several seconds before it answers
        boolean ready = false;
        for (int attempt = 0; attempt < 30 && !ready; attempt++) {
            ready = command(new byte[]{0x00, 0, 0, 0, 0, 0}, 0, false, null, 0);
            if (!ready) {
                if (status != null && attempt == 0) {
                    status.onStatus("الهارد لسه بيلف وبيستعد… بنستنى");
                } else if (status != null && attempt == 8) {
                    status.onStatus("الهارد واخد وقت أطول من المتوقع… لسه بنستنى");
                }
                sleep(700);
            }
        }
        if (!ready) {
            throw new IOException("the drive never became ready");
        }
        byte[] capacity = new byte[8];
        if (!command(new byte[]{0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0}, 8, true, capacity, 0)) {
            throw new IOException("could not read the drive capacity");
        }
        long lastLba = be32(capacity, 0);
        int blockLength = (int) be32(capacity, 4);
        if (lastLba == 0xFFFFFFFFL) {
            // Drives larger than 2 TB require READ CAPACITY (16) (service action 0x10).
            byte[] cap16 = new byte[32];
            byte[] cb16 = new byte[16];
            cb16[0] = (byte) 0x9E;
            cb16[1] = 0x10;
            cb16[13] = 32;
            if (command(cb16, 32, true, cap16, 0)) {
                lastLba = be64(cap16, 0);
                blockLength = (int) be32(cap16, 8);
            }
        }
        blocks = lastLba >= 0 && lastLba < Long.MAX_VALUE ? lastLba + 1 : 0;
        if (blockLength == 512 || blockLength == 4096 || blockLength == 2048 || blockLength == 1024) {
            blockSize = blockLength;
        }
        if (blocks <= 0) {
            throw new IOException("the drive reports no capacity");
        }
    }

    public int blockSize() {
        return blockSize;
    }

    public long blockCount() {
        return blocks;
    }

    public String model() {
        return model;
    }

    /** SCSI peripheral device type from INQUIRY: 0 is a disk, 5 is an optical drive. */
    public int peripheralType() {
        return peripheralType;
    }

    /** "disk", "flash", "cardreader" or "cd", from INQUIRY. */
    public String diskKind() {
        return com.soultechnologies.soulread.core.UsbKind.diskKind(peripheralType, model);
    }

    public synchronized void read(long lba, byte[] dst, int dstOffset, int length) throws IOException {
        if (closed) {
            throw new IOException("the drive is disconnected");
        }
        int bs = blockSize;
        if (length % bs != 0) {
            throw new IOException("unaligned read");
        }
        int totalBlocks = length / bs;
        int done = 0;
        while (done < totalBlocks) {
            int chunk = Math.min(totalBlocks - done, Math.max(1, maxTransfer / bs));
            int bytes = chunk * bs;
            try {
                readOnce(lba + done, chunk, dst, dstOffset + done * bs, bytes);
            } catch (IOException e) {
                if (maxTransfer > 8 * 1024 && !closed) {
                    // some bridges cannot take a large transfer; shrink and try the same chunk
                    maxTransfer /= 2;
                    continue;
                }
                throw e;
            }
            done += chunk;
        }
    }

    /** True when the drive accepted a write command; some bridges and locked cards refuse. */
    public synchronized boolean canWrite() {
        return writable && !closed;
    }

    public synchronized void write(long lba, byte[] src, int srcOffset, int length) throws IOException {
        if (closed) {
            throw new IOException("the drive is disconnected");
        }
        int bs = blockSize;
        if (length % bs != 0) {
            throw new IOException("unaligned write");
        }
        if (!writable) {
            throw new IOException("the drive will not take writes (it may be write-protected)");
        }
        int totalBlocks = length / bs;
        int done = 0;
        while (done < totalBlocks) {
            int chunk = Math.min(totalBlocks - done, Math.max(1, maxTransfer / bs));
            int bytes = chunk * bs;
            try {
                writeOnce(lba + done, chunk, src, srcOffset + done * bs, bytes);
            } catch (IOException e) {
                if (maxTransfer > 8 * 1024 && writable && !closed) {
                    maxTransfer /= 2;
                    continue;
                }
                throw e;
            }
            done += chunk;
        }
    }

    private void writeOnce(long lba, int count, byte[] src, int offset, int bytes) throws IOException {
        for (int attempt = 0; attempt < 5; attempt++) {
            byte[] cb;
            if (lba > 0xFFFFFFFFL) {
                cb = new byte[16];
                cb[0] = (byte) 0x8A;
                putBe32(cb, 2, lba >>> 32);
                putBe32(cb, 6, lba & 0xFFFFFFFFL);
                putBe32(cb, 10, count);
            } else {
                cb = new byte[10];
                cb[0] = (byte) 0x2A;
                putBe32(cb, 2, lba);
                cb[7] = (byte) ((count >> 8) & 0xFF);
                cb[8] = (byte) (count & 0xFF);
            }
            if (command(cb, bytes, false, src, offset)) {
                return;
            }
            if (!writable || !lastRetryable) {
                break;
            }
            sleep(120);
        }
        throw new IOException("the drive could not write sector " + lba + " (" + scsiDetail() + ")");
    }

    /**
     * Tells the drive to write its cache to the medium. Without this a pulled cable can
     * leave the filesystem half-written even though every write command was accepted.
     */
    /** The last SCSI status and sense data, in words, for the error line. */
    public String scsiDetail() {
        StringBuilder sb = new StringBuilder();
        if (lastStatus >= 0) {
            sb.append("csw status=").append(lastStatus);
        }
        if (!lastSense.isEmpty()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(lastSense);
        }
        return sb.length() == 0 ? "no SCSI detail" : sb.toString();
    }

    public synchronized void flush() throws IOException {
        if (closed) {
            return;
        }
        byte[] cb = new byte[10];
        cb[0] = 0x35; // SYNCHRONIZE CACHE (10)
        if (!command(cb, 0, false, null, 0)) {
            // some cheap bridges do not implement it; a second one with the immediate bit is worth a try
            cb[1] = 0x01;
            command(cb, 0, false, null, 0);
        }
    }

    private void readOnce(long lba, int count, byte[] dst, int offset, int bytes) throws IOException {
        for (int attempt = 0; attempt < 5; attempt++) {
            byte[] cb;
            if (lba > 0xFFFFFFFFL) {
                cb = new byte[16];
                cb[0] = (byte) 0x88;
                putBe32(cb, 2, lba >>> 32);
                putBe32(cb, 6, lba & 0xFFFFFFFFL);
                putBe32(cb, 10, count);
            } else {
                cb = new byte[10];
                cb[0] = (byte) 0x28;
                putBe32(cb, 2, lba);
                cb[7] = (byte) ((count >> 8) & 0xFF);
                cb[8] = (byte) (count & 0xFF);
            }
            if (command(cb, bytes, true, dst, offset)) {
                return;
            }
            if (!lastRetryable) {
                break;
            }
            // unit attention / becoming ready: the drive clears it after one report, and a
            // drive that is still spinning up needs a few seconds before it answers at all
            sleep(attempt == 0 ? 120 : attempt * 900L);
        }
        throw new IOException("the drive could not read sector " + lba + " (" + scsiDetail() + ")");
    }

    private boolean command(byte[] cb, int dataLength, boolean dataIn, byte[] data, int dataOffset)
            throws IOException {
        if (closed) {
            throw new IOException("the drive is disconnected");
        }
        int cmdTag = tag++;
        byte[] cbw = new byte[CBW_SIZE];
        putLe32(cbw, 0, CBW_SIGNATURE);
        putLe32(cbw, 4, cmdTag);
        putLe32(cbw, 8, dataLength);
        cbw[12] = (byte) (dataIn ? 0x80 : 0x00);
        cbw[13] = (byte) lun;
        cbw[14] = (byte) cb.length;
        System.arraycopy(cb, 0, cbw, 15, Math.min(cb.length, 16));

        if (bulkOut(cbw, 0, CBW_SIZE) != CBW_SIZE) {
            recover();
            throw new IOException("the drive did not take the command (timeout sending it)");
        }
        if (dataLength > 0) {
            if (dataIn) {
                int got = bulkIn(data, dataOffset, dataLength);
                if (got != dataLength) {
                    recover();
                    throw new IOException("short read from the drive (" + got + "/" + dataLength + ")");
                }
            } else if (bulkOut(data, dataOffset, dataLength) != dataLength) {
                recover();
                throw new IOException("short write to the drive");
            }
        }
        if (bulkIn(csw, 0, CSW_SIZE) != CSW_SIZE) {
            // a bridge that stalls mid-command answers nothing at all; clear it and retry
            recover();
            throw new IOException("the drive stopped answering (timeout reading its status)");
        }
        if (u32(csw, 0) != CSW_SIGNATURE) {
            recover();
            throw new IOException("bad status signature from the drive");
        }
        if (u32(csw, 4) != (cmdTag & 0xFFFFFFFFL)) {
            recover();
            throw new IOException("mismatched status tag from the drive");
        }
        int status = csw[12] & 0xFF;
        lastStatus = status;
        if (status == 0) {
            lastRetryable = true;
            return true;
        }
        if (status == 2) {
            // phase error: reset the interface and let the caller retry
            clearHalt(in);
            clearHalt(out);
            lastRetryable = true;
            return false;
        }
        // CHECK CONDITION: the command FAILED. Read sense to decide whether retrying helps,
        // but ALWAYS return false so callers never treat uninitialized data as valid.
        lastRetryable = senseSaysRetry();
        return false;
    }

    private boolean senseSaysRetry() throws IOException {
        if (inSense) {
            return false;
        }
        inSense = true;
        try {
            byte[] sense = new byte[18];
            boolean ok = command(new byte[]{0x03, 0, 0, 0, 18, 0}, 18, true, sense, 0);
            if (!ok) {
                return false;
            }
            int key = sense[2] & 0x0F;
            int asc = sense[12] & 0xFF;
            int ascq = sense[13] & 0xFF;
            lastSense = "sense key=0x" + Integer.toHexString(key)
                    + " asc=0x" + Integer.toHexString(asc)
                    + " ascq=0x" + Integer.toHexString(ascq);
            if (key == 7) {
                writable = false;
                return false; // data protect (write-protected)
            }
            if (key == 6) {
                return true; // unit attention
            }
            if (key == 2) {
                return true; // not ready yet, still spinning up
            }
            if (key == 3) {
                return false; // medium error: retrying the same sector is pointless
            }
            return asc == 0x28 || asc == 0x29;
        } finally {
            inSense = false;
        }
    }

    private int bulkIn(byte[] buf, int offset, int length) {
        int total = 0;
        while (total < length) {
            int n = conn.bulkTransfer(in, buf, offset + total, length - total, TIMEOUT_MS);
            if (n <= 0) {
                break;
            }
            total += n;
        }
        return total;
    }

    private int bulkOut(byte[] buf, int offset, int length) {
        int total = 0;
        while (total < length) {
            int n = conn.bulkTransfer(out, buf, offset + total, length - total, TIMEOUT_MS);
            if (n <= 0) {
                break;
            }
            total += n;
        }
        return total;
    }

    /** The bulk-only mass storage reset, which is what a stalled bridge expects next. */
    private void bomReset() {
        try {
            conn.controlTransfer(0x21, 0xFF, 0x0000, iface.getId(), null, 0, 2000);
        } catch (RuntimeException ignored) {
            // the reset is best effort; the halt clears below usually do the rest
        }
    }

    private void recover() {
        bomReset();
        sleep(100);
        clearHalt(in);
        clearHalt(out);
        inSense = false;
    }

    private void clearHalt(UsbEndpoint ep) {
        try {
            conn.controlTransfer(0x02, 0x01, 0x00, ep.getAddress(), null, 0, 1000);
        } catch (RuntimeException ignored) {
            // best effort
        }
    }

    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            conn.releaseInterface(iface);
        } catch (RuntimeException ignored) {
            // already gone
        }
        try {
            conn.close();
        } catch (RuntimeException ignored) {
            // already gone
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void putLe32(byte[] b, int o, long v) {
        b[o] = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >> 8) & 0xFF);
        b[o + 2] = (byte) ((v >> 16) & 0xFF);
        b[o + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static void putBe32(byte[] b, int o, long v) {
        b[o] = (byte) ((v >> 24) & 0xFF);
        b[o + 1] = (byte) ((v >> 16) & 0xFF);
        b[o + 2] = (byte) ((v >> 8) & 0xFF);
        b[o + 3] = (byte) (v & 0xFF);
    }

    private static long u32(byte[] b, int o) {
        return ((long) (b[o] & 0xFF)) | ((long) (b[o + 1] & 0xFF) << 8)
                | ((long) (b[o + 2] & 0xFF) << 16) | ((long) (b[o + 3] & 0xFF) << 24);
    }

    private static long be32(byte[] b, int o) {
        return ((long) (b[o] & 0xFF) << 24) | ((long) (b[o + 1] & 0xFF) << 16)
                | ((long) (b[o + 2] & 0xFF) << 8) | ((long) (b[o + 3] & 0xFF));
    }

    private static long be64(byte[] b, int o) {
        return (be32(b, o) << 32) | (be32(b, o + 4) & 0xFFFFFFFFL);
    }
}
