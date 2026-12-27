package com.soultechnologies.soulread;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Keeps Soul Read alive while something outside the app is reading the drive.
 *
 * The drive is served by this app's own process: a player handed a content URI reads through
 * our descriptor. A backgrounded app with no service gets killed within minutes on MIUI, and
 * the film stops in the middle - so while any descriptor is open, this service holds the
 * process up with a quiet notification, and lets go the moment the last one closes.
 */
public final class HoldService extends Service {
    private static final String CHANNEL_ID = "soulread_playback";
    private static final int NOTIF_ID = 1002;
    private static final String ACTION_HOLD = "com.soultechnologies.soulread.HOLD";
    private static final String ACTION_RELEASE = "com.soultechnologies.soulread.RELEASE";
    private static final String EXTRA_TITLE = "title";
    private static final String EXTRA_TEXT = "text";

    private static final AtomicInteger HOLDS = new AtomicInteger(0);

    static void hold(Context ctx, String title, String text) {
        if (HOLDS.getAndIncrement() > 0) {
            return;
        }
        Intent i = new Intent(ctx, HoldService.class)
                .setAction(ACTION_HOLD)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_TEXT, text);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (RuntimeException ignored) {
            // the app stays usable without it; the player may stop if MIUI kills us
        }
    }

    static void release(Context ctx) {
        if (HOLDS.decrementAndGet() > 0) {
            return;
        }
        HOLDS.set(0);
        try {
            ctx.startService(new Intent(ctx, HoldService.class).setAction(ACTION_RELEASE));
        } catch (RuntimeException ignored) {
            // already gone
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "تشغيل من الهارد",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("التطبيق شغال عشان مشغل تاني أو مشغل التطبيق يقرا من الهارد");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            return START_NOT_STICKY;
        }
        if (ACTION_RELEASE.equals(intent.getAction())) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                } else {
                    stopForeground(true);
                }
            } catch (RuntimeException ignored) {
                // already stopped
            }
            stopSelf();
            return START_NOT_STICKY;
        }
        String title = intent.getStringExtra(EXTRA_TITLE);
        String text = intent.getStringExtra(EXTRA_TEXT);
        if (title == null) {
            title = "Soul Read";
        }
        if (text == null) {
            text = "بيقرا من الهارد…";
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, buildNotification(title, text),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, buildNotification(title, text));
            }
        } catch (RuntimeException ignored) {
            // FGS policy refused it; nothing else to do
        }
        return START_NOT_STICKY;
    }

    private Notification buildNotification(String title, String text) {
        Intent openIntent = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 3, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_drive)
                .setOngoing(true)
                .setContentIntent(openPi)
                .setPriority(Notification.PRIORITY_LOW);
        return b.build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
