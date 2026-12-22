package com.soultechnologies.soulread.core;

import java.util.List;
import java.util.Locale;

/**
 * What a USB device is, from its descriptors and, for a drive, from SCSI INQUIRY.
 *
 * Pure: the class codes are USB-IF constants written out as numbers so this can be
 * proven without an Android device attached.
 */
public final class UsbKind {
    private UsbKind() {
    }

    public static final int CLASS_AUDIO = 0x01;
    public static final int CLASS_COMM = 0x02;
    public static final int CLASS_HID = 0x03;
    public static final int CLASS_PRINTER = 0x07;
    public static final int CLASS_MASS_STORAGE = 0x08;
    public static final int CLASS_HUB = 0x09;
    public static final int CLASS_CDC_DATA = 0x0A;
    public static final int CLASS_SMART_CARD = 0x0B;
    public static final int CLASS_CONTENT_SECURITY = 0x0D;
    public static final int CLASS_VIDEO = 0x0E;
    public static final int CLASS_WIRELESS = 0xE0;
    public static final int CLASS_VENDOR = 0xFF;

    /** Interface classes: what the device can do. */
    public static String kindOf(int interfaceClass, int subclass, int protocol) {
        switch (interfaceClass) {
            case CLASS_MASS_STORAGE:
                return "storage";
            case CLASS_HID:
                if (protocol == 1) {
                    return "keyboard";
                }
                if (protocol == 2) {
                    return "mouse";
                }
                return "hid";
            case CLASS_HUB:
                return "hub";
            case 0x06:
                // still image: a camera, or a phone that is in file-transfer mode
                return "camera";
            case CLASS_VIDEO:
                return "video";
            case CLASS_AUDIO:
                return "audio";
            case CLASS_PRINTER:
                return "printer";
            case CLASS_CDC_DATA:
            case CLASS_COMM:
                return "serial";
            case CLASS_SMART_CARD:
                return "smartcard";
            case CLASS_CONTENT_SECURITY:
                return "security";
            case CLASS_WIRELESS:
                return "wireless";
            case CLASS_VENDOR:
                return "vendor";
            default:
                return "unknown";
        }
    }

    /**
     * The device as a whole. A device class of 0 means "look at the interfaces", which is
     * what almost every composite device reports.
     *
     * @param interfaces {class, subclass, protocol} triples, one per interface
     */
    public static String deviceKind(int deviceClass, List<int[]> interfaces) {
        if (deviceClass != 0) {
            return kindOf(deviceClass, 0, 0);
        }
        String best = "unknown";
        int bestRank = -1;
        for (int[] i : interfaces) {
            if (i == null || i.length < 3) {
                continue;
            }
            String k = kindOf(i[0], i[1], i[2]);
            int rank = rank(k);
            if (rank > bestRank) {
                best = k;
                bestRank = rank;
            }
        }
        return best;
    }

    /** Which of two interfaces better describes the device to a person holding it. */
    private static int rank(String kind) {
        switch (kind) {
            case "storage":
                return 9;
            case "camera":
                return 8;
            case "keyboard":
                return 7;
            case "mouse":
                return 6;
            case "hub":
                return 5;
            case "video":
                return 4;
            case "audio":
                return 3;
            case "printer":
                return 2;
            case "serial":
            case "smartcard":
            case "wireless":
                return 1;
            case "vendor":
                return 0;
            default:
                return -1;
        }
    }

    /**
     * Which kind of disk, from SCSI INQUIRY: the peripheral device type and the vendor and
     * product text. A bridge chip hides the real medium, so the model text is all we have,
     * and when it says nothing the honest answer is a plain disk.
     *
     * @param peripheralType inquiry[0] & 0x1f: 0x00 is a direct-access disk
     * @param model          the vendor and product text from the drive
     */
    public static String diskKind(int peripheralType, String model) {
        if (peripheralType == 0x05) {
            return "cd";
        }
        if (peripheralType != 0x00) {
            return "disk";
        }
        String m = model == null ? "" : model.toLowerCase(Locale.ROOT);
        if (m.contains("card") || m.contains("reader") || m.contains("sd/mmc")
                || m.contains("mmc") || m.contains("sdxc")) {
            return "cardreader";
        }
        if (m.contains("flash") || m.contains("pen") || m.contains("cruzer")
                || m.contains("datatraveler") || m.contains("ultra fit")
                || m.contains("jumpdrive") || m.contains("usb disk")) {
            return "flash";
        }
        return "disk";
    }

    /** The Arabic the app shows. */
    public static String arabic(String kind) {
        if (kind == null) {
            return "جهاز غير معروف";
        }
        switch (kind) {
            case "flash":
                return "فلاشة";
            case "disk":
                return "هارد";
            case "cardreader":
                return "قارئ كروت";
            case "cd":
                return "أسطوانة";
            case "storage":
                return "وحدة تخزين";
            case "camera":
                return "كاميرا أو موبايل (MTP)";
            case "keyboard":
                return "كيبورد";
            case "mouse":
                return "ماوس";
            case "hid":
                return "جهاز إدخال";
            case "hub":
                return "موزّع USB";
            case "video":
                return "كاميرا ويب";
            case "audio":
                return "صوت";
            case "printer":
                return "طابعة";
            case "serial":
                return "جهاز تسلسلي";
            case "smartcard":
                return "قارئ كروت ذكية";
            case "wireless":
                return "لاسلكي";
            case "vendor":
                return "جهاز خاص";
            default:
                return "جهاز غير معروف";
        }
    }
}
