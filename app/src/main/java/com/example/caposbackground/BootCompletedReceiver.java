package com.example.caposbackground;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

/**
 * Starts the HTTP foreground service after reboot.
 * Also handles delayed retries: Android often blocks a second/third boot start if the
 * user never opened the app, and Downloads may not be readable at BOOT_COMPLETED.
 */
public class BootCompletedReceiver extends BroadcastReceiver {

    private static final String TAG = "BootCompleted";
    static final String ACTION_RETRY_BOOT_START = "com.example.caposbackground.RETRY_BOOT_START";
    private static final String ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON";
    private static final String ACTION_HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON";
    private static final long[] RETRY_DELAYS_MS = {15_000L, 45_000L, 120_000L};

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        boolean retry = ACTION_RETRY_BOOT_START.equals(action);
        if (!retry
                && !Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_USER_UNLOCKED.equals(action)
                && !ACTION_QUICKBOOT_POWERON.equals(action)
                && !ACTION_HTC_QUICKBOOT_POWERON.equals(action)) {
            return;
        }

        HttpServerForegroundService svc = HttpServerForegroundService.getInstance();
        if (svc != null && svc.isRunning()) {
            Log.i(TAG, "HTTP service already running after " + action);
            return;
        }

        boolean autoStart = HttpServerForegroundService.isAutoStartEnabled(context);
        boolean hasConfig = PrinterConfig.hasUsableConfig(context);
        if (!autoStart && !hasConfig) {
            Log.i(TAG, "Skip " + action + ": auto-start off and printer_ips.json not found");
            return;
        }

        Log.i(TAG, "Starting HTTP service after " + action
                + " autoStart=" + autoStart + " hasConfig=" + hasConfig);
        try {
            HttpServerForegroundService.startFromBoot(context);
        } catch (Exception e) {
            Log.e(TAG, "startForegroundService from boot failed", e);
        }

        if (!retry) {
            scheduleRetries(context);
        }
    }

    /** Extra alarms so reboot 2/3 still start the service if the first BOOT_COMPLETED start is dropped. */
    private static void scheduleRetries(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        for (int i = 0; i < RETRY_DELAYS_MS.length; i++) {
            Intent intent = new Intent(context, BootCompletedReceiver.class);
            intent.setAction(ACTION_RETRY_BOOT_START);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getBroadcast(context, i + 1, intent, flags);
            long when = SystemClock.elapsedRealtime() + RETRY_DELAYS_MS[i];
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, when, pi);
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, when, pi);
            }
            Log.d(TAG, "Scheduled boot retry #" + (i + 1) + " in " + (RETRY_DELAYS_MS[i] / 1000) + "s");
        }
    }
}
