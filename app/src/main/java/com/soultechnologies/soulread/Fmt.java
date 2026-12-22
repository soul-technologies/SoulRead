package com.soultechnologies.soulread;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

final class Fmt {
    private Fmt() {
    }

    static String size(long bytes) {
        if (bytes < 0) {
            return "-";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        double v = bytes;
        String[] units = {"KB", "MB", "GB", "TB", "PB"};
        int i = -1;
        while (v >= 1024 && i < units.length - 1) {
            v /= 1024;
            i++;
        }
        return String.format(Locale.US, v >= 100 ? "%.0f %s" : "%.1f %s", v, units[i]);
    }

    static String date(long millis) {
        if (millis <= 0) {
            return "";
        }
        return new SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.US).format(new Date(millis));
    }

    static String duration(long millis) {
        if (millis < 0) {
            return "--:--";
        }
        long totalSec = millis / 1000L;
        long sec = totalSec % 60L;
        long min = (totalSec / 60L) % 60L;
        long hrs = totalSec / 3600L;
        if (hrs > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", hrs, min, sec);
        }
        return String.format(Locale.US, "%02d:%02d", min, sec);
    }

    /** "audio", "video", "image" or "doc": what the app can do with a file. */
    static String kindOf(String name) {
        // one mapping, shared with the search index and the type filter
        return com.soultechnologies.soulread.core.MediaKind.of(name);
    }

    /** The kind in one Arabic word, for a row that has room for one. */
    static String kindLabel(String name) {
        String k = kindOf(name);
        if (k.equals("video")) {
            return "فيديو";
        }
        if (k.equals("image")) {
            return "صورة";
        }
        if (k.equals("audio")) {
            return "صوت";
        }
        return "ملف";
    }

    static boolean isMedia(String name) {
        String kind = kindOf(name);
        return kind.equals("audio") || kind.equals("video");
    }

    static boolean isImage(String name) {
        return kindOf(name).equals("image");
    }

    static boolean isVideo(String name) {
        return kindOf(name).equals("video");
    }

    static String extOf(String name) {
        if (name == null) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.US) : "";
    }

    static boolean isPdf(String name) {
        return "pdf".equals(extOf(name));
    }

    static boolean isZip(String name) {
        return "zip".equals(extOf(name));
    }

    static boolean isTextFile(String name) {
        switch (extOf(name)) {
            case "txt":
            case "md":
            case "log":
            case "csv":
            case "json":
            case "xml":
            case "html":
            case "htm":
            case "ini":
            case "cfg":
            case "conf":
            case "properties":
            case "yaml":
            case "yml":
            case "java":
            case "kt":
            case "py":
            case "js":
            case "ts":
            case "css":
            case "sql":
            case "sh":
            case "bat":
            case "c":
            case "cpp":
            case "h":
            case "srt":
            case "vtt":
                return true;
            default:
                return false;
        }
    }

    static String mimeOf(String name) {
        if (name == null) {
            return "application/octet-stream";
        }
        String ext = extOf(name);
        switch (ext) {
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "png":
                return "image/png";
            case "gif":
                return "image/gif";
            case "webp":
                return "image/webp";
            case "bmp":
                return "image/bmp";
            case "heic":
                return "image/heic";
            case "heif":
                return "image/heif";
            case "svg":
                return "image/svg+xml";
            case "mp4":
            case "m4v":
                return "video/mp4";
            case "mkv":
                return "video/x-matroska";
            case "avi":
                return "video/x-msvideo";
            case "mov":
                return "video/quicktime";
            case "webm":
                return "video/webm";
            case "3gp":
                return "video/3gpp";
            case "mp3":
                return "audio/mpeg";
            case "m4a":
            case "aac":
                return "audio/mp4";
            case "flac":
                return "audio/flac";
            case "opus":
                return "audio/opus";
            case "wav":
                return "audio/wav";
            case "ogg":
                return "audio/ogg";
            case "wma":
                return "audio/x-ms-wma";
            case "pdf":
                return "application/pdf";
            case "epub":
                return "application/epub+zip";
            case "rtf":
                return "application/rtf";
            case "txt":
            case "md":
            case "log":
            case "ini":
            case "cfg":
            case "conf":
            case "properties":
            case "yaml":
            case "yml":
            case "java":
            case "kt":
            case "py":
            case "js":
            case "ts":
            case "css":
            case "sql":
            case "sh":
            case "bat":
            case "c":
            case "cpp":
            case "h":
            case "srt":
            case "vtt":
                return "text/plain";
            case "csv":
                return "text/csv";
            case "json":
                return "application/json";
            case "xml":
                return "application/xml";
            case "html":
            case "htm":
                return "text/html";
            case "zip":
                return "application/zip";
            case "tar":
                return "application/x-tar";
            case "gz":
                return "application/gzip";
            case "rar":
                return "application/x-rar-compressed";
            case "7z":
                return "application/x-7z-compressed";
            case "doc":
                return "application/msword";
            case "docx":
                return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xls":
                return "application/vnd.ms-excel";
            case "xlsx":
                return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "ppt":
                return "application/vnd.ms-powerpoint";
            case "pptx":
                return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "apk":
                return "application/vnd.android.package-archive";
            default:
                return "application/octet-stream";
        }
    }
}
