package com.soultechnologies.soulread;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;

import com.soultechnologies.soulread.core.Fs;
import com.soultechnologies.soulread.core.FsEntry;
import com.soultechnologies.soulread.core.RandomAccess;

/**
 * The cover art a music file carries in its own tags, read straight off the drive through the
 * same positional reader the player uses. Returns null when the file has no picture, and the row
 * then shows a note instead of an empty box.
 */
final class AudioCover {

    private AudioCover() {
    }

    static Bitmap cover(Fs fs, FsEntry entry, int maxPx) {
        if (fs == null || entry == null || entry.size <= 0) {
            return null;
        }
        RandomAccess ra = null;
        DriveMediaSource source = null;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            ra = fs.randomAccess(entry);
            source = new DriveMediaSource(ra);
            retriever.setDataSource(source);
            byte[] art = retriever.getEmbeddedPicture();
            if (art == null || art.length == 0) {
                return null;
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(art, 0, art.length, bounds);
            int sample = 1;
            while (bounds.outWidth / (sample * 2) > maxPx || bounds.outHeight / (sample * 2) > maxPx) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(art, 0, art.length, opts);
        } catch (Exception | OutOfMemoryError e) {
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
                // nothing left to release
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
}
