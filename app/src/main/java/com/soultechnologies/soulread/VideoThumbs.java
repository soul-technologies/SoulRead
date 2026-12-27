package com.soultechnologies.soulread;

import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.os.Build;

import com.soultechnologies.soulread.core.Fs;
import com.soultechnologies.soulread.core.FsEntry;
import com.soultechnologies.soulread.core.RandomAccess;

/**
 * One frame of a video, taken straight off the drive.
 *
 * The retriever reads through DriveMediaSource, the same positional reader the player uses, so
 * nothing is copied and the whole file is never in memory: it seeks to the index and then to
 * the frame it wants, a few kilobytes at a time. That matters on a spinning USB drive.
 */
final class VideoThumbs {

    private VideoThumbs() {
    }

    /** A frame no larger than maxPx on its longest side, or null when it cannot be decoded. */
    static Bitmap frame(android.content.Context context, Fs fs, FsEntry entry, int maxPx) {
        if (fs == null || entry == null || entry.size <= 0) {
            return null;
        }
        RandomAccess ra = null;
        DriveMediaSource source = null;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        android.os.ParcelFileDescriptor fd = null;
        try {
            // A descriptor the framework can seek is the only form that works here: the
            // retriever runs in another process and cannot reach the drive by path.
            try {
                fd = DriveFd.open(context, fs, entry);
            } catch (java.io.IOException ignored) {
                fd = null;
            }
            if (fd != null) {
                retriever.setDataSource(fd.getFileDescriptor());
            } else {
                ra = fs.randomAccess(entry);
                source = new DriveMediaSource(ra);
                retriever.setDataSource(source);
            }
            long atUs = frameTimeUs(retriever);
            Bitmap bmp = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                bmp = retriever.getScaledFrameAtTime(atUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxPx, maxPx);
            }
            if (bmp == null) {
                bmp = retriever.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (bmp == null) {
                // a broken index still usually has a decodable first key frame
                bmp = retriever.getFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (bmp == null) {
                return null;
            }
            return fit(bmp, maxPx);
        } catch (Exception | OutOfMemoryError e) {
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
                // nothing left to release
            }
            if (fd != null) {
                try {
                    fd.close();
                } catch (java.io.IOException ignored) {
                }
            }
            if (source != null) {
                try {
                    source.close();
                } catch (Exception ignored) {
                    // the retriever already closed it
                }
            } else if (ra != null) {
                try {
                    ra.close();
                } catch (Exception ignored) {
                    // nothing to close
                }
            }
        }
    }

    /**
     * A fifth of the way in, capped at 30 s. The first key frame of a clip is very often a
     * black fade, which is exactly the thumbnail that tells him nothing.
     */
    private static long frameTimeUs(MediaMetadataRetriever retriever) {
        long ms = 0;
        try {
            String d = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (d != null) {
                ms = Long.parseLong(d.trim());
            }
        } catch (RuntimeException ignored) {
            // no duration: fall back to a second in
        }
        if (ms <= 0) {
            return 1000000L;
        }
        long at = Math.min(ms / 5L, 30000L);
        if (at < 1L) {
            at = 1L;
        }
        return at * 1000L;
    }

    /** Shrinks to fit inside a maxPx square, keeping the aspect ratio. */
    private static Bitmap fit(Bitmap src, int maxPx) {
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0) {
            return src;
        }
        int longest = Math.max(w, h);
        if (longest <= maxPx) {
            return src;
        }
        float scale = (float) maxPx / (float) longest;
        int nw = Math.max(1, Math.round(w * scale));
        int nh = Math.max(1, Math.round(h * scale));
        try {
            Bitmap out = Bitmap.createScaledBitmap(src, nw, nh, true);
            if (out != src) {
                src.recycle();
            }
            return out;
        } catch (OutOfMemoryError e) {
            return src;
        }
    }
}
