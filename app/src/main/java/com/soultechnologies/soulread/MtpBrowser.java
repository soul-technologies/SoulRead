package com.soultechnologies.soulread;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.mtp.MtpDevice;
import android.mtp.MtpObjectInfo;
import android.mtp.MtpStorageInfo;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * A phone or a camera in file-transfer mode, through Android's own MTP client.
 *
 * Nothing of ours speaks MTP: the platform class does, so there is no protocol code to
 * get wrong and no third-party licence to carry. What this class adds is a small shape
 * the browser can use: storage units as folders, object handles as entries, and a copy
 * that streams through a pipe so a two-gigabyte video never lands in memory.
 */
public final class MtpBrowser {
    /** One row: a storage unit, a folder, or a file. */
    public static final class Entry {
        public final int handle;
        public final String name;
        public final boolean directory;
        public final long size;

        Entry(int handle, String name, boolean directory, long size) {
            this.handle = handle;
            this.name = name;
            this.directory = directory;
            this.size = size;
        }
    }

    /** Where the bytes of a copy go. */
    public interface Sink {
        java.io.OutputStream open() throws IOException;
    }

    private final MtpDevice device;
    private boolean closed;

    private MtpBrowser(MtpDevice device) {
        this.device = device;
    }

    /** True when the device exposes a still-image (PTP/MTP) interface. */
    public static boolean isMtp(UsbDevice d) {
        if (d == null) {
            return false;
        }
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            if (d.getInterface(i).getInterfaceClass() == 0x06) {
                return true;
            }
        }
        return false;
    }

    public static MtpBrowser open(UsbManager manager, UsbDevice d) throws IOException {
        if (!isMtp(d)) {
            throw new IOException("this device does not offer file transfer");
        }
        android.hardware.usb.UsbDeviceConnection conn = manager.openDevice(d);
        if (conn == null) {
            throw new IOException("could not open the phone or camera");
        }
        MtpDevice dev = new MtpDevice(d);
        if (!dev.open(conn)) {
            conn.close();
            throw new IOException("the phone or camera refused to open");
        }
        return new MtpBrowser(dev);
    }

    /** The device's storage units as top-level folders. */
    public List<Entry> storages() {
        List<Entry> out = new ArrayList<>();
        int[] ids = device.getStorageIds();
        if (ids == null) {
            return out;
        }
        for (int id : ids) {
            MtpStorageInfo info = device.getStorageInfo(id);
            if (info == null) {
                continue;
            }
            String name = info.getDescription();
            if (name == null || name.trim().isEmpty()) {
                name = info.getVolumeIdentifier();
            }
            if (name == null || name.trim().isEmpty()) {
                name = "ذاكرة";
            }
            out.add(new Entry(id, name, true, info.getMaxCapacity()));
        }
        return out;
    }

    /** The children of a storage unit or of a folder. */
    public List<Entry> list(int parentHandle) {
        List<Entry> out = new ArrayList<>();
        int storage = parentHandle;
        int parent = 0;
        if (!isStorage(parentHandle)) {
            storage = (int) device.getStorageId(parentHandle);
            parent = parentHandle;
        }
        int[] handles = device.getObjectHandles(storage, 0, parent);
        if (handles == null) {
            return out;
        }
        for (int h : handles) {
            MtpObjectInfo info = device.getObjectInfo(h);
            if (info == null) {
                continue;
            }
            boolean dir = info.getFormat() == android.mtp.MtpConstants.FORMAT_ASSOCIATION;
            out.add(new Entry(h, info.getName(), dir, info.getCompressedSize()));
        }
        return out;
    }

    private boolean isStorage(int handle) {
        int[] ids = device.getStorageIds();
        if (ids == null) {
            return false;
        }
        for (int id : ids) {
            if (id == handle) {
                return true;
            }
        }
        return false;
    }

    public byte[] thumbnail(int handle) {
        try {
            return device.getThumbnail(handle);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Copy one file off the device into a sink, streaming through a pipe so the size of
     * the file does not decide how much memory the copy needs.
     */
    public void copy(int handle, final Sink sink) throws IOException {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        ParcelFileDescriptor read = pipe[0];
        ParcelFileDescriptor write = pipe[1];
        Thread writer = new Thread(new Runnable() {
            @Override
            public void run() {
                java.io.InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(read);
                java.io.OutputStream out = null;
                try {
                    out = sink.open();
                    byte[] buf = new byte[256 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                    out.flush();
                } catch (IOException ignored) {
                } finally {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                    try {
                        if (out != null) {
                            out.close();
                        }
                    } catch (IOException ignored) {
                    }
                }
            }
        }, "mtp-copy");
        writer.setDaemon(true);
        writer.start();
        boolean ok;
        try {
            ok = device.importFile(handle, write);
        } finally {
            try {
                write.close();
            } catch (IOException ignored) {
            }
        }
        try {
            writer.join(60_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!ok) {
            throw new IOException("the phone or camera stopped the copy");
        }
    }

    /** Copy one file to a plain file on the phone. */
    public void copyToFile(int handle, File dest) throws IOException {
        final File target = dest;
        copy(handle, new Sink() {
            @Override
            public java.io.OutputStream open() throws IOException {
                return new java.io.FileOutputStream(target);
            }
        });
    }

    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            device.close();
        } catch (RuntimeException ignored) {
        }
    }
}
