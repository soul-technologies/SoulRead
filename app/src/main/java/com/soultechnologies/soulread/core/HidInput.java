package com.soultechnologies.soulread.core;

/**
 * A USB keyboard and mouse, read as plain numbers.
 *
 * Boot-protocol reports only, which is what a keyboard and a mouse send when asked
 * politely, and which every keyboard and mouse understands:
 *   keyboard: byte 0 modifiers, byte 1 reserved, bytes 2..7 the six held usages
 *   mouse:    byte 0 buttons, byte 1 dx, byte 2 dy, byte 3 wheel (optional)
 *
 * Pure, so the parsing can be proven without a keyboard in hand.
 */
public final class HidInput {
    private HidInput() {
    }

    /** Android key codes, so the app can hand a key straight to its own navigation. */
    public static final int KEY_UP = 19;
    public static final int KEY_DOWN = 20;
    public static final int KEY_LEFT = 21;
    public static final int KEY_RIGHT = 22;
    public static final int KEY_ENTER = 66;
    public static final int KEY_BACKSPACE = 67;
    public static final int KEY_SPACE = 62;
    public static final int KEY_TAB = 61;
    public static final int KEY_ESCAPE = 111;
    public static final int KEY_FORWARD_DEL = 112;
    public static final int KEY_PAGE_UP = 92;
    public static final int KEY_PAGE_DOWN = 93;
    public static final int KEY_MOVE_HOME = 122;
    public static final int KEY_MOVE_END = 123;
    public static final int KEY_A = 29;
    public static final int KEY_0 = 7;

    /** One keyboard report, compared with the one before it. */
    public static final class Keys {
        public final int[] held;
        public final int[] pressed;
        public final int[] released;
        public final boolean shift;
        public final boolean ctrl;
        public final boolean alt;

        Keys(int[] held, int[] pressed, int[] released, boolean shift, boolean ctrl, boolean alt) {
            this.held = held;
            this.pressed = pressed;
            this.released = released;
            this.shift = shift;
            this.ctrl = ctrl;
            this.alt = alt;
        }

        public boolean empty() {
            return pressed.length == 0 && released.length == 0;
        }
    }

    /** @param previous the previous report's held usages, or null on the first report */
    public static Keys keyboard(byte[] report, int[] previous) {
        if (report == null || report.length < 8) {
            return new Keys(new int[0], new int[0], new int[0], false, false, false);
        }
        int mods = report[0] & 0xFF;
        int[] held = new int[6];
        int n = 0;
        for (int i = 2; i < 8 && n < held.length; i++) {
            int u = report[i] & 0xFF;
            if (u == 0) {
                continue;
            }
            boolean dup = false;
            for (int k = 0; k < n; k++) {
                if (held[k] == u) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                held[n++] = u;
            }
        }
        int[] now = new int[n];
        System.arraycopy(held, 0, now, 0, n);
        int[] prev = previous == null ? new int[0] : previous;

        int[] pressed = new int[n];
        int pn = 0;
        for (int u : now) {
            if (!contains(prev, u)) {
                pressed[pn++] = u;
            }
        }
        int[] released = new int[prev.length];
        int rn = 0;
        for (int u : prev) {
            if (!contains(now, u)) {
                released[rn++] = u;
            }
        }
        int[] p = new int[pn];
        System.arraycopy(pressed, 0, p, 0, pn);
        int[] r = new int[rn];
        System.arraycopy(released, 0, r, 0, rn);
        return new Keys(now, p, r, (mods & 0x22) != 0, (mods & 0x11) != 0, (mods & 0x44) != 0);
    }

    private static boolean contains(int[] a, int v) {
        for (int x : a) {
            if (x == v) {
                return true;
            }
        }
        return false;
    }

    /** The Android key code for a HID usage, or 0 when the app has no use for it. */
    public static int androidKey(int usage) {
        if (usage >= 0x04 && usage <= 0x1D) {
            return KEY_A + (usage - 0x04);
        }
        if (usage >= 0x1E && usage <= 0x26) {
            return KEY_0 + (usage - 0x1E);
        }
        if (usage == 0x27) {
            return KEY_0 + 9;
        }
        switch (usage) {
            case 0x28:
                return KEY_ENTER;
            case 0x29:
                return KEY_ESCAPE;
            case 0x2A:
                return KEY_BACKSPACE;
            case 0x2B:
                return KEY_TAB;
            case 0x2C:
                return KEY_SPACE;
            case 0x4A:
                return KEY_MOVE_HOME;
            case 0x4B:
                return KEY_PAGE_UP;
            case 0x4C:
                return KEY_FORWARD_DEL;
            case 0x4D:
                return KEY_MOVE_END;
            case 0x4E:
                return KEY_PAGE_DOWN;
            case 0x4F:
                return KEY_RIGHT;
            case 0x50:
                return KEY_LEFT;
            case 0x51:
                return KEY_DOWN;
            case 0x52:
                return KEY_UP;
            default:
                return 0;
        }
    }

    /** The character a usage types, honouring shift; 0 when it types nothing useful here. */
    public static char character(int usage, boolean shift) {
        if (usage >= 0x04 && usage <= 0x1D) {
            char c = (char) ('a' + (usage - 0x04));
            return shift ? Character.toUpperCase(c) : c;
        }
        if (usage >= 0x1E && usage <= 0x26) {
            String plain = "123456789";
            String shifted = "!@#$%^&*(";
            return (shift ? shifted : plain).charAt(usage - 0x1E);
        }
        if (usage == 0x27) {
            return shift ? ')' : '0';
        }
        if (usage == 0x2C) {
            return ' ';
        }
        return 0;
    }

    /** One mouse report. */
    public static final class Mouse {
        public final int buttons;
        public final int dx;
        public final int dy;
        public final int wheel;

        Mouse(int buttons, int dx, int dy, int wheel) {
            this.buttons = buttons;
            this.dx = dx;
            this.dy = dy;
            this.wheel = wheel;
        }

        public boolean leftDown() {
            return (buttons & 1) != 0;
        }
    }

    public static Mouse mouse(byte[] report) {
        if (report == null || report.length < 3) {
            return new Mouse(0, 0, 0, 0);
        }
        int wheel = report.length > 3 ? (byte) report[3] : 0;
        return new Mouse(report[0] & 0xFF, (byte) report[1], (byte) report[2], wheel);
    }
}
