package com.soultechnologies.soulread;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Remembers how far a copy got, so a copy that dies at 90 percent continues instead of starting
 * again. The record is tied to the source file's size and modification time: if the file on the
 * drive changed since, the partial copy is thrown away rather than completed into a broken file.
 */
final class Resume {
    private static final String FILE = "soulread_resume";

    private Resume() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** The byte offset worth resuming from, or 0 when the partial copy cannot be trusted. */
    static long usableFrom(Context context, String key, long sourceSize, long sourceModified, long onDisk) {
        if (onDisk <= 0 || onDisk >= sourceSize) {
            clear(context, key);
            return 0;
        }
        try {
            SharedPreferences p = prefs(context);
            long size = p.getLong(key + ".size", -1);
            long modified = p.getLong(key + ".mtime", -1);
            long offset = p.getLong(key + ".offset", -1);
            if (size == sourceSize && modified == sourceModified && offset == onDisk) {
                return offset;
            }
        } catch (RuntimeException ignored) {
            // a broken record just means starting over
        }
        clear(context, key);
        return 0;
    }

    static void record(Context context, String key, long sourceSize, long sourceModified, long offset) {
        try {
            prefs(context).edit()
                    .putLong(key + ".size", sourceSize)
                    .putLong(key + ".mtime", sourceModified)
                    .putLong(key + ".offset", offset)
                    .apply();
        } catch (RuntimeException ignored) {
            // losing the record only costs the resume
        }
    }

    static void clear(Context context, String key) {
        try {
            prefs(context).edit()
                    .remove(key + ".size")
                    .remove(key + ".mtime")
                    .remove(key + ".offset")
                    .apply();
        } catch (RuntimeException ignored) {
            // nothing to clear
        }
    }
}
