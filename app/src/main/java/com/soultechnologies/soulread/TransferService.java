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

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Foreground service (dataSync) keeping long USB copy/upload/extract jobs alive with a live
 * progress notification and direct Cancel action across Android 8–16.
 */
public final class TransferService extends Service {
    static final String CHANNEL_ID = "soulread_transfers";
    static final int NOTIF_ID = 1001;
    static final String ACTION_START = "com.soultechnologies.soulread.TRANSFER_START";
    static final String ACTION_PROGRESS = "com.soultechnologies.soulread.TRANSFER_PROGRESS";
    static final String ACTION_STOP = "com.soultechnologies.soulread.TRANSFER_STOP";
    static final String ACTION_CANCEL = "com.soultechnologies.soulread.TRANSFER_CANCEL";

    static final String EXTRA_TITLE = "title";
    static final String EXTRA_TEXT = "text";
    static final String EXTRA_PROGRESS = "progress";
    static final String EXTRA_MAX = "max";

    static final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    static final AtomicBoolean active = new AtomicBoolean(false);

    static void start(Context ctx, String title, String text) {
        cancelRequested.set(false);
        active.set(true);
        Intent i = new Intent(ctx, TransferService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_TEXT, text);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (RuntimeException ignored) {
            // Android 12+ background start restrictions if activity already left foreground
        }
    }

    static void update(Context ctx, String title, String text, int progress, int max) {
        if (!active.get()) {
            return;
        }
        Intent i = new Intent(ctx, TransferService.class)
                .setAction(ACTION_PROGRESS)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_TEXT, text)
                .putExtra(EXTRA_PROGRESS, progress)
                .putExtra(EXTRA_MAX, max);
        try {
            ctx.startService(i);
        } catch (RuntimeException ignored) {
            // best effort
        }
    }

    static void stop(Context ctx) {
        active.set(false);
        try {
            ctx.stopService(new Intent(ctx, TransferService.class));
        } catch (RuntimeException ignored) {
            // already stopped
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (ACTION_CANCEL.equals(action)) {
            cancelRequested.set(true);
            active.set(false);
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            active.set(false);
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
        String title = intent.getStringExtra(EXTRA_TITLE);
        String text = intent.getStringExtra(EXTRA_TEXT);
        int progress = intent.getIntExtra(EXTRA_PROGRESS, 0);
        int max = intent.getIntExtra(EXTRA_MAX, 0);
        if (title == null) title = "Soul Read";
        if (text == null) text = "جاري النقل…";
        Notification notif = buildNotification(title, text, progress, max);
        if (ACTION_START.equals(action)) {
            startForegroundCompat(notif);
        } else {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                try {
                    nm.notify(NOTIF_ID, notif);
                } catch (SecurityException ignored) {
                    // POST_NOTIFICATIONS denied on API 33+
                }
            }
        }
        return START_NOT_STICKY;
    }

    private void startForegroundCompat(Notification notif) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (RuntimeException ignored) {
            // FGS start rejected by OS policy; transfer still runs inside Activity
        }
    }

    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (RuntimeException ignored) {
            // already stopped
        }
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "نقل الملفات", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("تقدم نسخ ورفع الملفات من وإلى الهارد الخارجي");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification(String title, String text, int progress, int max) {
        Intent openIntent = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 1, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent cancelIntent = new Intent(this, TransferService.class).setAction(ACTION_CANCEL);
        PendingIntent cancelPi = PendingIntent.getService(this, 2, cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_drive)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(max, progress, max <= 0)
                .addAction(new Notification.Action.Builder(null, "إلغاء", cancelPi).build());
        return b.build();
    }

    @Override
    public void onDestroy() {
        active.set(false);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
