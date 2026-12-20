package com.soultechnologies.soulread;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Persistent user preferences, bookmarks, recent files, and operation log. */
final class AppPrefs {
    private static final String PREF = "soulread_prefs";
    private static final String KEY_LIGHT_THEME = "light_theme";
    private static final String KEY_GRID_VIEW = "grid_view";
    private static final String KEY_SORT_MODE = "sort_mode";
    private static final String KEY_CONFLICT = "conflict_policy";
    private static final String KEY_VERIFY_CHECKSUM = "verify_checksum";
    private static final String KEY_READ_ONLY_LOCK = "read_only_lock";
    private static final String KEY_BOOKMARKS_PREFIX = "bm_";
    private static final String KEY_RECENT_PREFIX = "recent_";
    private static final String KEY_OP_LOG = "op_log";

    static final int SORT_NAME_ASC = 0;
    static final int SORT_NAME_DESC = 1;
    static final int SORT_SIZE_DESC = 2;
    static final int SORT_SIZE_ASC = 3;
    static final int SORT_DATE_DESC = 4;
    static final int SORT_DATE_ASC = 5;

    static final int CONFLICT_RENAME = 0;
    static final int CONFLICT_SKIP = 1;
    static final int CONFLICT_OVERWRITE = 2;

    static final class LogEntry {
        final String time;
        final String action;
        final String detail;
        final boolean ok;

        LogEntry(String time, String action, String detail, boolean ok) {
            this.time = time;
            this.action = action;
            this.detail = detail;
            this.ok = ok;
        }
    }

    private final SharedPreferences sp;

    AppPrefs(Context context) {
        this.sp = context.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    boolean isLightTheme() {
        return sp.getBoolean(KEY_LIGHT_THEME, false);
    }

    void setLightTheme(boolean light) {
        sp.edit().putBoolean(KEY_LIGHT_THEME, light).apply();
    }

    boolean isGridView() {
        return sp.getBoolean(KEY_GRID_VIEW, false);
    }

    void setGridView(boolean grid) {
        sp.edit().putBoolean(KEY_GRID_VIEW, grid).apply();
    }

    int getSortMode() {
        return sp.getInt(KEY_SORT_MODE, SORT_NAME_ASC);
    }

    void setSortMode(int mode) {
        sp.edit().putInt(KEY_SORT_MODE, mode).apply();
    }

    int getConflictPolicy() {
        return sp.getInt(KEY_CONFLICT, CONFLICT_RENAME);
    }

    void setConflictPolicy(int policy) {
        sp.edit().putInt(KEY_CONFLICT, policy).apply();
    }

    boolean isVerifyChecksum() {
        return sp.getBoolean(KEY_VERIFY_CHECKSUM, false);
    }

    void setVerifyChecksum(boolean verify) {
        sp.edit().putBoolean(KEY_VERIFY_CHECKSUM, verify).apply();
    }

    boolean isReadOnlyLock() {
        return sp.getBoolean(KEY_READ_ONLY_LOCK, false);
    }

    void setReadOnlyLock(boolean locked) {
        sp.edit().putBoolean(KEY_READ_ONLY_LOCK, locked).apply();
    }

    // ---------------------------------------------------------------- bookmarks (paths per volume)

    List<String> getBookmarks(String volumeKey) {
        return readStringList(KEY_BOOKMARKS_PREFIX + safeKey(volumeKey));
    }

    void toggleBookmark(String volumeKey, String path) {
        String k = KEY_BOOKMARKS_PREFIX + safeKey(volumeKey);
        List<String> list = readStringList(k);
        if (list.contains(path)) {
            list.remove(path);
        } else {
            list.add(0, path);
            if (list.size() > 30) {
                list = list.subList(0, 30);
            }
        }
        writeStringList(k, list);
    }

    boolean isBookmarked(String volumeKey, String path) {
        return getBookmarks(volumeKey).contains(path);
    }

    // ---------------------------------------------------------------- recent files (paths per volume)

    List<String> getRecent(String volumeKey) {
        return readStringList(KEY_RECENT_PREFIX + safeKey(volumeKey));
    }

    void addRecent(String volumeKey, String fullPath) {
        String k = KEY_RECENT_PREFIX + safeKey(volumeKey);
        List<String> list = readStringList(k);
        list.remove(fullPath);
        list.add(0, fullPath);
        if (list.size() > 25) {
            list = list.subList(0, 25);
        }
        writeStringList(k, list);
    }

    // ---------------------------------------------------------------- operation log

    void addLog(String action, String detail, boolean ok) {
        String time = new SimpleDateFormat("MM/dd HH:mm", Locale.US).format(new Date());
        try {
            JSONArray arr = new JSONArray(sp.getString(KEY_OP_LOG, "[]"));
            JSONObject obj = new JSONObject();
            obj.put("t", time);
            obj.put("a", action);
            obj.put("d", detail);
            obj.put("ok", ok);
            JSONArray next = new JSONArray();
            next.put(obj);
            for (int i = 0; i < arr.length() && i < 99; i++) {
                next.put(arr.get(i));
            }
            sp.edit().putString(KEY_OP_LOG, next.toString()).apply();
        } catch (Exception ignored) {
            // keep going
        }
    }

    List<LogEntry> getLogs() {
        List<LogEntry> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(sp.getString(KEY_OP_LOG, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                out.add(new LogEntry(
                        o.optString("t", ""),
                        o.optString("a", ""),
                        o.optString("d", ""),
                        o.optBoolean("ok", true)));
            }
        } catch (Exception ignored) {
            // empty log
        }
        return out;
    }

    void clearLogs() {
        sp.edit().remove(KEY_OP_LOG).apply();
    }

    static String sortLabel(int mode) {
        switch (mode) {
            case SORT_NAME_DESC:
                return "الاسم (ي - أ)";
            case SORT_SIZE_DESC:
                return "الحجم (الأكبر)";
            case SORT_SIZE_ASC:
                return "الحجم (الأصغر)";
            case SORT_DATE_DESC:
                return "التاريخ (الأحدث)";
            case SORT_DATE_ASC:
                return "التاريخ (الأقدم)";
            default:
                return "الاسم (أ - ي)";
        }
    }

    static String conflictLabel(int policy) {
        switch (policy) {
            case CONFLICT_SKIP:
                return "تخطي الموجود (مزامنة)";
            case CONFLICT_OVERWRITE:
                return "استبدال الموجود";
            default:
                return "إعادة تسمية تلقائية";
        }
    }

    private List<String> readStringList(String key) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(sp.getString(key, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                out.add(arr.getString(i));
            }
        } catch (Exception ignored) {
            // empty
        }
        return out;
    }

    private void writeStringList(String key, List<String> items) {
        JSONArray arr = new JSONArray();
        for (String s : items) {
            arr.put(s);
        }
        sp.edit().putString(key, arr.toString()).apply();
    }

    private static String safeKey(String s) {
        if (s == null || s.trim().isEmpty()) {
            return "default";
        }
        return s.replaceAll("[^a-zA-Z0-9_-]", "_");
    }
}
