package com.devziyad.necesse;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Keeps a game download alive while the screen is off or the app is in the background. The work itself
 * is GameFiles.run; GameFiles.begin() must have been called first.
 */
public class GameFilesService extends Service {
    static final String EXTRA_VERIFY = "verify";
    private static final String CHANNEL = "game-files";
    private static final int NOTIFICATION = 1;

    private NotificationManager notifications;
    private long lastUpdate;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean verify = intent != null && intent.getBooleanExtra(EXTRA_VERIFY, false);
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(
                new NotificationChannel(CHANNEL, "Game files", NotificationManager.IMPORTANCE_LOW));
        startForeground(NOTIFICATION, build("Starting\u2026", -1, true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);

        PowerManager.WakeLock lock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "necesse:game-files");
        lock.acquire(3 * 60 * 60 * 1000L);
        GameFiles.setOnChange(() -> {
            long now = System.currentTimeMillis();
            if (now - lastUpdate < 1000) return;
            lastUpdate = now;
            notifications.notify(NOTIFICATION, build(GameFiles.message, GameFiles.progress, true));
        });
        new Thread(() -> {
            try {
                GameFiles.run(this, verify);
            } finally {
                GameFiles.setOnChange(null);
                if (lock.isHeld()) lock.release();
                stopForeground(STOP_FOREGROUND_DETACH);
                // Stays on screen after the service ends, for someone who looked away.
                notifications.notify(NOTIFICATION, build(GameFiles.message, -1, false));
                stopSelf();
            }
        }, "game-files-service").start();
        return START_NOT_STICKY;
    }

    private Notification build(String text, float progress, boolean ongoing) {
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(ongoing ? android.R.drawable.stat_sys_download : android.R.drawable.stat_sys_download_done)
                .setContentTitle("Necesse game files")
                .setContentText(text)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(true)
                .setContentIntent(android.app.PendingIntent.getActivity(this, 0,
                        new Intent(this, GameFilesActivity.class), android.app.PendingIntent.FLAG_IMMUTABLE));
        if (ongoing) {
            if (progress >= 0) builder.setProgress(1000, Math.round(progress * 1000), false);
            else builder.setProgress(0, 0, true);
        } else {
            builder.setAutoCancel(true);
        }
        return builder.build();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
