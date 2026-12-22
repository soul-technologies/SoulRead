package com.soultechnologies.soulread.core;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** What a file is, from its name: "video", "image", "audio" or "doc". */
public final class MediaKind {
    private MediaKind() {
    }

    private static final Set<String> VIDEO = new HashSet<>(Arrays.asList(
            "mp4", "m4v", "mkv", "avi", "mov", "webm", "3gp", "3g2", "ts", "m2ts", "flv", "wmv", "mpg", "mpeg", "ogv"));

    private static final Set<String> IMAGE = new HashSet<>(Arrays.asList(
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "svg", "tif", "tiff", "dng", "avif"));

    private static final Set<String> AUDIO = new HashSet<>(Arrays.asList(
            "mp3", "m4a", "aac", "flac", "opus", "wav", "ogg", "oga", "wma", "amr", "mid", "m4b", "ape", "aiff"));

    public static String of(String name) {
        if (name == null) {
            return "doc";
        }
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return "doc";
        }
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (VIDEO.contains(ext)) {
            return "video";
        }
        if (IMAGE.contains(ext)) {
            return "image";
        }
        if (AUDIO.contains(ext)) {
            return "audio";
        }
        return "doc";
    }
}
