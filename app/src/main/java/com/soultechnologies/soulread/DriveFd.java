package com.soultechnologies.soulread;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.ProxyFileDescriptorCallback;
import android.os.storage.StorageManager;
import android.system.ErrnoException;
import android.system.OsConstants;

import com.soultechnologies.soulread.core.Fs;
import com.soultechnologies.soulread.core.FsEntry;
import com.soultechnologies.soulread.core.RandomAccess;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One file on the drive, handed out as a real file descriptor that can be seeked.
 *
 * The drive is readable only through this app: no other process can open a path on it, and a
 * plain path or a MediaDataSource is not something the media framework or another player can
 * use. A proxy descriptor is: the platform mounts it like a file, our callback answers the
 * reads from the drive, and anything that takes a descriptor - the player, the thumbnail
 * retriever, an external app given a content URI - gets a seekable file without a copy.
 *
 * The descriptor only lives as long as this app does: if the app dies, reads fail, which is
 * the same thing that happens to the drive when the cable comes out.
 */
final class DriveFd {
    private static final Map<String, Source> OPEN = new ConcurrentHashMap<>();
    private static final AtomicLong SEQ = new AtomicLong(1);
    private static Handler handler;
    /** Descriptors currently open: while this is above zero the process has to stay alive. */
    private static final AtomicLong LIVE = new AtomicLong(0);
    /** A hand-off leaves an entry behind for each file; keep a handful, not the whole session. */
    private static final int MAX_REGISTERED = 8;
    /** One read may not hold the drive for longer than this; the framework asks again. */
    private static final int MAX_READ = 64 * 1024;

    /** A file on the drive, kept so a content URI can be served later. */
    static final class Source {
        final Fs fs;
        final FsEntry entry;

        Source(Fs fs, FsEntry entry) {
            this.fs = fs;
            this.entry = entry;
        }
    }

    private DriveFd() {
    }

    private static synchronized Handler handler() {
        if (handler == null) {
            HandlerThread thread = new HandlerThread("drive-fd");
            thread.start();
            handler = new Handler(thread.getLooper());
        }
        return handler;
    }

    /** A seekable descriptor over the drive, or null when the platform will not make one. */
    static ParcelFileDescriptor open(Context context, Fs fs, FsEntry entry) throws IOException {
        if (context == null || fs == null || entry == null || entry.directory) {
            return null;
        }
        StorageManager sm = (StorageManager) context.getSystemService(Context.STORAGE_SERVICE);
        if (sm == null) {
            return null;
        }
        final RandomAccess source = fs.randomAccess(entry);
        final long size = entry.size;
        ProxyFileDescriptorCallback callback = new ProxyFileDescriptorCallback() {
            @Override
            public long onGetSize() {
                return size;
            }

            @Override
            public int onRead(long offset, int length, byte[] data) throws ErrnoException {
                if (offset < 0) {
                    throw new ErrnoException("readAt", OsConstants.EINVAL);
                }
                if (offset >= size) {
                    return 0;
                }
                int want = (int) Math.min((long) length, size - offset);
                if (want > data.length) {
                    want = data.length;
                }
                if (want > MAX_READ) {
                    want = MAX_READ;
                }
                try {
                    int n = source.readAt(offset, data, 0, want);
                    return n < 0 ? 0 : n;
                } catch (IOException e) {
                    throw new ErrnoException("readAt", OsConstants.EIO);
                }
            }

            @Override
            public void onRelease() {
                try {
                    source.close();
                } catch (IOException ignored) {
                    // the descriptor is going away either way
                }
                if (LIVE.decrementAndGet() <= 0) {
                    LIVE.set(0);
                    HoldService.release(context);
                }
            }
        };
        ParcelFileDescriptor fd = sm.openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY, callback, handler());
        if (fd != null) {
            // a reader outside the app keeps reading through us: stay alive for it
            LIVE.incrementAndGet();
            HoldService.hold(context, "بيقرا من الهارد", entry.name);
        }
        return fd;
    }

    /** Register a file so another app can open it by content URI, and return that URI. */
    static Uri uriFor(Context context, Fs fs, FsEntry entry) {
        while (OPEN.size() >= MAX_REGISTERED) {
            String oldest = null;
            for (String key : OPEN.keySet()) {
                oldest = key;
                break;
            }
            if (oldest == null) {
                break;
            }
            OPEN.remove(oldest);
        }
        String token = Long.toString(SEQ.getAndIncrement(), 36);
        OPEN.put(token, new Source(fs, entry));
        return new Uri.Builder()
                .scheme("content")
                .authority(context.getPackageName() + ".drive")
                .appendPath("f")
                .appendPath(token)
                .appendPath(entry.name)
                .build();
    }

    static Source sourceOf(Uri uri) {
        if (uri == null) {
            return null;
        }
        java.util.List<String> parts = uri.getPathSegments();
        if (parts.size() < 2 || !"f".equals(parts.get(0))) {
            return null;
        }
        return OPEN.get(parts.get(1));
    }

    /** Forget every registered file: called when the drive goes away. */
    static void clear() {
        OPEN.clear();
    }
}
