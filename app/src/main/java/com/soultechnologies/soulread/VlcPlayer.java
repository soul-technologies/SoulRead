package com.soultechnologies.soulread;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;

import java.util.ArrayList;

/**
 * The second player: libVLC, used only for files the built-in player cannot open.
 *
 * The built-in one is MediaPlayer, which is the phone's own decoders and therefore the
 * cheapest and the fastest, and it stays the default. When it refuses a file - an AVI with
 * DivX inside, a WMV, an AC3 or DTS soundtrack - this one opens it instead, reading the
 * drive through the same descriptor the rest of the app uses.
 *
 * libVLC is LGPL v2.1 and is loaded as a shared library, so it stays replaceable; the app's
 * own code carries no obligation from it.
 */
final class VlcPlayer {
    private static LibVLC libVlc;

    private VlcPlayer() {
    }

    static synchronized LibVLC libVlc(Activity act) {
        if (libVlc == null) {
            ArrayList<String> args = new ArrayList<>();
            args.add("--no-sub-autodetect-file");
            args.add("--audio-time-stretch");
            libVlc = new LibVLC(act.getApplicationContext(), args);
        }
        return libVlc;
    }

    private static int dp(Activity act, int value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                act.getResources().getDisplayMetrics());
    }

    private static String time(long ms) {
        if (ms <= 0) {
            return "0:00";
        }
        long total = ms / 1000L;
        long h = total / 3600L;
        long m = (total / 60L) % 60L;
        long s = total % 60L;
        if (h > 0) {
            return String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s);
        }
        return String.format(java.util.Locale.US, "%d:%02d", m, s);
    }

    /**
     * Open a file from the drive with libVLC. Returns the dialog, or null when libVLC could
     * not even start on this file.
     */
    static AlertDialog play(final Activity act, final AppColors colors, final Uri uri,
                            final String name, final Runnable onClosed) {
        final LibVLC vlc;
        try {
            vlc = libVlc(act);
        } catch (Throwable t) {
            return null;
        }
        final MediaPlayer mp = new MediaPlayer(vlc);
        final Media media;
        try {
            media = new Media(vlc, uri);
        } catch (Throwable t) {
            mp.release();
            return null;
        }

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        box.setBackgroundColor(colors.bg);
        box.setPadding(dp(act, 14), dp(act, 10), dp(act, 14), dp(act, 8));

        TextView title = new TextView(act);
        title.setText(name);
        title.setTextColor(colors.text);
        title.setTextSize(14);
        title.setSingleLine(true);
        box.addView(title);

        final FrameLayout frame = new FrameLayout(act);
        frame.setBackgroundColor(Color.BLACK);
        final SurfaceView surface = new SurfaceView(act);
        frame.addView(surface, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 220));
        flp.topMargin = dp(act, 8);
        box.addView(frame, flp);

        final TextView clock = new TextView(act);
        clock.setTextColor(colors.muted);
        clock.setTextSize(12);
        clock.setText("0:00 / 0:00");
        box.addView(clock);

        final SeekBar bar = new SeekBar(act);
        box.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        final Button play = new Button(act);
        play.setText("إيقاف مؤقت");
        play.setTextColor(colors.goldText);
        row.addView(play, new LinearLayout.LayoutParams(0, dp(act, 44), 1f));
        final Button close = new Button(act);
        close.setText("إغلاق");
        close.setTextColor(colors.text);
        row.addView(close, new LinearLayout.LayoutParams(0, dp(act, 44), 1f));
        box.addView(row);

        TextView engine = new TextView(act);
        engine.setText("بيتشغّل بمحرّك libVLC " + LibVLC.version()
                + " لأن المشغل المدمج مش قادر يفتح الملف ده.");
        engine.setTextColor(colors.muted);
        engine.setTextSize(11);
        box.addView(engine);

        final AlertDialog dialog = new AlertDialog.Builder(act)
                .setView(box)
                .create();
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                try {
                    mp.stop();
                } catch (Throwable ignored) {
                }
                try {
                    mp.getVLCVout().detachViews();
                } catch (Throwable ignored) {
                }
                try {
                    mp.release();
                } catch (Throwable ignored) {
                }
                try {
                    media.release();
                } catch (Throwable ignored) {
                }
                if (onClosed != null) {
                    onClosed.run();
                }
            }
        });

        final boolean[] seeking = {false};
        mp.setEventListener(new MediaPlayer.EventListener() {
            @Override
            public void onEvent(MediaPlayer.Event event) {
                switch (event.type) {
                    case MediaPlayer.Event.Playing:
                        play.setText("إيقاف مؤقت");
                        break;
                    case MediaPlayer.Event.Paused:
                    case MediaPlayer.Event.Stopped:
                        play.setText("تشغيل");
                        break;
                    case MediaPlayer.Event.EndReached:
                        if (dialog.isShowing()) {
                            dialog.dismiss();
                        }
                        break;
                    case MediaPlayer.Event.EncounteredError:
                        clock.setText("مش قادر يشغّل الملف ده");
                        break;
                    case MediaPlayer.Event.LengthChanged:
                        bar.setMax((int) Math.max(1, event.getLengthChanged() / 1000L));
                        break;
                    case MediaPlayer.Event.TimeChanged:
                        if (!seeking[0]) {
                            int secs = (int) (event.getTimeChanged() / 1000L);
                            bar.setProgress(secs);
                            clock.setText(time(event.getTimeChanged()) + " / " + time(mp.getLength()));
                        }
                        break;
                    default:
                        break;
                }
            }
        });

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    clock.setText(time(progress * 1000L) + " / " + time(mp.getLength()));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                seeking[0] = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                seeking[0] = false;
                mp.setTime(seekBar.getProgress() * 1000L);
            }
        });

        play.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (mp.isPlaying()) {
                    mp.pause();
                } else {
                    mp.play();
                }
            }
        });
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });

        try {
            mp.getVLCVout().setVideoView(surface);
            mp.getVLCVout().attachViews();
            mp.setMedia(media);
            mp.play();
        } catch (Throwable t) {
            dialog.dismiss();
            return null;
        }
        return dialog;
    }
}
