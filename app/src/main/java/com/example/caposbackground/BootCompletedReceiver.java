package com.example.caposbackground;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Starts the HTTP foreground service after the device reboots, but only when
 * {@code printer_ips.json} is present in the public Downloads folder.
 */
public class BootCompletedReceiver extends BroadcastReceiver {

    private static final String TAG = "BootCompleted";
    private static final String ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON";
    private static final String ACTION_HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !ACTION_QUICKBOOT_POWERON.equals(action)
                && !ACTION_HTC_QUICKBOOT_POWERON.equals(action)) {
            return;
        }

        if (!PrinterConfig.existsInDownloads(context)) {
            Log.i(TAG, "Skip auto-start after reboot: printer_ips.json not found in Downloads");
            return;
        }

        try {
            HttpServerForegroundService.start(context);
            Log.i(TAG, "Auto-started HTTP service after " + action);
        } catch (Exception e) {
            Log.e(TAG, "Failed to auto-start HTTP service after reboot", e);
        }
    }
}
