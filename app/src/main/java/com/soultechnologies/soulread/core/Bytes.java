package com.soultechnologies.soulread.core;

/** Little-endian readers over byte arrays, with bounds kept explicit. */
public final class Bytes {
    private Bytes() {
    }

    public static int u8(byte[] b, int o) {
        return b[o] & 0xFF;
    }

    public static int u16(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    public static long u32(byte[] b, int o) {
        return ((long) (b[o] & 0xFF))
                | ((long) (b[o + 1] & 0xFF) << 8)
                | ((long) (b[o + 2] & 0xFF) << 16)
                | ((long) (b[o + 3] & 0xFF) << 24);
    }

    public static long u64(byte[] b, int o) {
        long low = u32(b, o);
        long high = u32(b, o + 4);
        return low | (high << 32);
    }

    public static int s16(byte[] b, int o) {
        return (short) u16(b, o);
    }

    public static long s32(byte[] b, int o) {
        return (int) u32(b, o);
    }

    /** Reads {@code len} little-endian bytes as an unsigned value (len 1..8). */
    public static long leUnsigned(byte[] b, int o, int len) {
        long v = 0;
        for (int i = len - 1; i >= 0; i--) {
            v = (v << 8) | (b[o + i] & 0xFFL);
        }
        return v;
    }

    /** Reads {@code len} little-endian bytes as a signed value (len 1..8). */
    public static long leSigned(byte[] b, int o, int len) {
        long v = leUnsigned(b, o, len);
        if (len > 0 && len < 8) {
            long signBit = 1L << (len * 8 - 1);
            if ((v & signBit) != 0) {
                v -= (1L << (len * 8));
            }
        }
        return v;
    }

    public static String ascii(byte[] b, int o, int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append((char) (b[o + i] & 0xFF));
        }
        return sb.toString();
    }

    public static String utf16le(byte[] b, int o, int chars) {
        StringBuilder sb = new StringBuilder(chars);
        for (int i = 0; i < chars; i++) {
            sb.append((char) u16(b, o + i * 2));
        }
        return sb.toString();
    }

    public static boolean matches(byte[] b, int o, String ascii) {
        if (b.length < o + ascii.length()) {
            return false;
        }
        for (int i = 0; i < ascii.length(); i++) {
            if ((char) (b[o + i] & 0xFF) != ascii.charAt(i)) {
                return false;
            }
        }
        return true;
    }
}
