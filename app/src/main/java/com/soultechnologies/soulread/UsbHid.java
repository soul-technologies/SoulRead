package com.soultechnologies.soulread;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import com.soultechnologies.soulread.core.HidInput;

import java.io.IOException;

/**
 * A keyboard or a mouse on the OTG cable.
 *
 * The app asks the device for boot-protocol reports, which every keyboard and mouse
 * understands, and reads them off the interrupt endpoint. A keyboard sends eight bytes
 * (modifiers, a reserved byte, six held keys); a mouse sends buttons, dx, dy and often a
 * wheel. The parsing itself lives in HidInput, where it can be proven without hardware.
 */
public final class UsbHid {
    public interface Listener {
        void onKey(int androidKey, char typed, boolean shift);

        void onMouse(int dx, int dy, int wheel, boolean left);
    }

    private final UsbDeviceConnection conn;
    private final UsbInterface iface;
    private final UsbEndpoint in;
    private final boolean keyboard;
    private final Listener listener;
    private volatile boolean closed;
    private int[] held = new int[0];
    private boolean wasLeft;
    private Thread thread;

    private UsbHid(UsbDeviceConnection conn, UsbInterface iface, UsbEndpoint in,
                   boolean keyboard, Listener listener) {
        this.conn = conn;
        this.iface = iface;
        this.in = in;
        this.keyboard = keyboard;
        this.listener = listener;
    }

    public static boolean isKeyboard(UsbDevice d) {
        return find(d, 1) != null;
    }

    public static boolean isMouse(UsbDevice d) {
        return find(d, 2) != null;
    }

    private static UsbInterface find(UsbDevice d, int protocol) {
        if (d == null) {
            return null;
        }
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface it = d.getInterface(i);
            if (it.getInterfaceClass() == UsbConstants.USB_CLASS_HID
                    && it.getInterfaceProtocol() == protocol) {
                return it;
            }
        }
        return null;
    }

    public static UsbHid open(UsbManager manager, UsbDevice d, Listener listener) throws IOException {
        boolean keyboard = isKeyboard(d);
        UsbInterface it = find(d, keyboard ? 1 : 2);
        if (it == null) {
            throw new IOException("this device is neither a keyboard nor a mouse");
        }
        UsbEndpoint in = null;
        for (int i = 0; i < it.getEndpointCount(); i++) {
            UsbEndpoint ep = it.getEndpoint(i);
            if (ep.getDirection() == UsbConstants.USB_DIR_IN) {
                in = ep;
                break;
            }
        }
        if (in == null) {
            throw new IOException("the device has no input endpoint");
        }
        UsbDeviceConnection c = manager.openDevice(d);
        if (c == null) {
            throw new IOException("could not open the device");
        }
        if (!c.claimInterface(it, true)) {
            c.close();
            throw new IOException("could not claim the device");
        }
        // HID class request, SET_PROTOCOL, boot protocol
        c.controlTransfer(0x21, 0x0B, 0, it.getId(), null, 0, 200);
        UsbHid h = new UsbHid(c, it, in, keyboard, listener);
        h.start();
        return h;
    }

    public boolean isKeyboard() {
        return keyboard;
    }

    private void start() {
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                int size = Math.max(8, in.getMaxPacketSize());
                byte[] buf = new byte[size];
                while (!closed) {
                    int n;
                    try {
                        n = conn.bulkTransfer(in, buf, buf.length, 300);
                    } catch (RuntimeException e) {
                        break;
                    }
                    if (n <= 0) {
                        continue;
                    }
                    if (closed) {
                        break;
                    }
                    try {
                        dispatch(buf, n);
                    } catch (RuntimeException ignored) {
                        // a malformed report must never stop the reader
                    }
                }
            }
        }, keyboard ? "usb-keyboard" : "usb-mouse");
        thread.setDaemon(true);
        thread.start();
    }

    private void dispatch(byte[] buf, int n) {
        if (keyboard) {
            HidInput.Keys keys = HidInput.keyboard(buf, held);
            held = keys.held;
            for (int u : keys.pressed) {
                listener.onKey(HidInput.androidKey(u), HidInput.character(u, keys.shift), keys.shift);
            }
        } else {
            HidInput.Mouse m = HidInput.mouse(buf);
            boolean left = m.leftDown();
            boolean click = left && !wasLeft;
            wasLeft = left;
            if (m.dx != 0 || m.dy != 0 || m.wheel != 0 || click) {
                listener.onMouse(m.dx, m.dy, m.wheel, click);
            }
        }
    }

    public void close() {
        closed = true;
        try {
            conn.releaseInterface(iface);
        } catch (RuntimeException ignored) {
        }
        try {
            conn.close();
        } catch (RuntimeException ignored) {
        }
    }
}
