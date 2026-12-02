package com.example.caposbackground;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Foreground service that runs the HTTP server in the background so it can receive
 * requests even when the app is not in the foreground.
 */
public class HttpServerForegroundService extends Service {

    private static final String TAG = "HttpServerService";
    /**
     * Current service instance when running. Set when the service is created and when the server starts;
     * cleared in onDestroy. Use {@link #getInstance()} to get from outside this class.
     */
    static volatile HttpServerForegroundService instance;

    /**
     * Returns the running service instance, or null if the service is not running.
     * Call from MainActivity or any component that needs the server URL or running state.
     */
    public static HttpServerForegroundService getInstance() {
        return instance;
    }

    public static final String CHANNEL_ID = "http_server_channel";
    public static final int NOTIFICATION_ID = 1001;
    private static final String PREFS_NAME = "capos_service";
    /** Remember that the user (or a successful boot start) wants the HTTP service after reboot. */
    private static final String KEY_AUTO_START = "auto_start_enabled";

    private static final long PRINT_POLL_INTERVAL_MS = 8000L;
    private static final int BOOT_CONFIG_ATTEMPTS = 15;
    private static final long BOOT_CONFIG_RETRY_MS = 2000L;

    private final IBinder binder = new LocalBinder();
    private final AtomicBoolean bootWaitStarted = new AtomicBoolean(false);
    private MobileHttpServer httpServer;
    private int port = MobileHttpServer.DEFAULT_PORT;
    private boolean isRunning;

    private final Handler printPollHandler = new Handler(Looper.getMainLooper());
    private final Runnable printPollRunnable = this::pollDatabaseAndEnqueuePrintJobs;
    private ReceiptDbHelper receiptDbHelper;

    public class LocalBinder extends Binder {
        HttpServerForegroundService getService() {
            return HttpServerForegroundService.this;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        Log.d(TAG, "onCreate");
        createNotificationChannel();
        // Must call startForeground() immediately so the service is not killed (Android 8+)
        Notification notification = buildNotification(getString(R.string.service_running));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.d(TAG, "onStartCommand action=" + (intent != null ? intent.getAction() : "null"));
        if (intent != null && ACTION_STOP_SERVICE.equals(intent.getAction())) {
            setAutoStartEnabled(this, false);
            stopSelf();
            return START_NOT_STICKY;
        }
        instance = this;
        if (isRunning()) {
            return START_STICKY;
        }
        // UI / sticky restart must open the HTTP port immediately. Boot-wait is only for reboot.
        boolean fromBoot = intent != null && intent.getBooleanExtra(EXTRA_FROM_BOOT, false);
        if (fromBoot) {
            waitForConfigThenStart();
            return START_STICKY;
        }
        startServer();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        instance = null;
        stopServer();
        Intent stopped = new Intent(ACTION_SERVER_STOPPED);
        stopped.setPackage(getPackageName());
        sendBroadcast(stopped);
        stopForeground(true);
        super.onDestroy();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.channel_name),
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription(getString(R.string.channel_description));
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification(String contentText) {
        Intent notificationIntent = new Intent(this, MainActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, notificationIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, HttpServerForegroundService.class);
        stopIntent.setAction(ACTION_STOP_SERVICE);
        PendingIntent stopPendingIntent = PendingIntent.getService(
                this, 0, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(contentText)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentIntent(pendingIntent)
                .addAction(android.R.drawable.ic_delete, getString(R.string.stop_server), stopPendingIntent)
                .setOngoing(true)
                .build();
    }

    /** Broadcast action sent when the HTTP server has successfully started. */
    public static final String ACTION_SERVER_STARTED = "com.example.caposbackground.SERVER_STARTED";
    /** Broadcast action sent when the HTTP server has stopped. */
    public static final String ACTION_SERVER_STOPPED = "com.example.caposbackground.SERVER_STOPPED";
    /** Intent extra: server URL (e.g. http://192.168.1.10:8080). */
    public static final String EXTRA_SERVER_URL = "server_url";
    /** Intent action to stop the service (e.g. from notification). */
    public static final String ACTION_STOP_SERVICE = "com.example.caposbackground.STOP_SERVICE";
    /** Intent action to start the HTTP server (use this when starting the service from the app). */
    public static final String ACTION_START_SERVER = "com.example.caposbackground.START_SERVER";
    /** True when the service was started from {@link BootCompletedReceiver}. */
    public static final String EXTRA_FROM_BOOT = "from_boot";

    /** Start the foreground HTTP service from the UI. */
    public static void start(Context context) {
        start(context, false);
    }

    /** Start after reboot; the service waits for printer_ips.json before opening the HTTP port. */
    public static void startFromBoot(Context context) {
        start(context, true);
    }

    private static void start(Context context, boolean fromBoot) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Intent intent = new Intent(app, HttpServerForegroundService.class);
        intent.setAction(ACTION_START_SERVER);
        intent.putExtra(EXTRA_FROM_BOOT, fromBoot);
        intent.setPackage(app.getPackageName());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            app.startForegroundService(intent);
        } else {
            app.startService(intent);
        }
    }

    public static void setAutoStartEnabled(Context context, boolean enabled) {
        if (context == null) return;
        context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO_START, enabled).apply();
        Log.i(TAG, "auto-start after reboot set to " + enabled);
    }

    public static boolean isAutoStartEnabled(Context context) {
        if (context == null) return false;
        return context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_START, false);
    }

    /**
     * After reboot, retry until Downloads is mounted and printer_ips.json is visible.
     * If the file is not visible yet but auto-start is enabled (service ran before),
     * start anyway so later reboots still print; the poll reloads IPs when storage is ready.
     * Do not stopSelf() on a failed file check — that is what killed printing on reboot 2+.
     */
    private void waitForConfigThenStart() {
        if (isRunning()) return;
        if (!bootWaitStarted.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                for (int attempt = 1; attempt <= BOOT_CONFIG_ATTEMPTS; attempt++) {
                    if (isRunning()) return;
                    if (PrinterConfig.hasUsableConfig(this)) {
                        Log.i(TAG, "printer_ips.json found after reboot (attempt " + attempt + ")");
                        startServer();
                        return;
                    }
                    Log.i(TAG, "Waiting for printer_ips.json in Downloads (attempt "
                            + attempt + "/" + BOOT_CONFIG_ATTEMPTS + ")");
                    try {
                        Thread.sleep(BOOT_CONFIG_RETRY_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (isRunning()) return;
                if (isAutoStartEnabled(this)) {
                    Log.w(TAG, "Config not visible yet; starting HTTP anyway because auto-start is enabled");
                    startServer();
                    return;
                }
                Log.w(TAG, "printer_ips.json not found and auto-start is off; stopping service");
                stopSelf();
            } finally {
                bootWaitStarted.set(false);
            }
        }, "BootConfigWait").start();
    }

    private synchronized void startServer() {
        if (httpServer != null) {
            Log.d(TAG, "startServer: already running");
            return;
        }
        Log.d(TAG, "startServer: starting HTTP server on port " + port);
        try {
            PrintQueueManager.getInstance(this).reloadPrinterConfig();
            httpServer = new MobileHttpServer(this, port);
            httpServer.start(30000);
            isRunning = true;
            setAutoStartEnabled(this, true);
            if (receiptDbHelper == null) receiptDbHelper = new ReceiptDbHelper(this);
            int cleared = receiptDbHelper.deleteAllPending();
            if (cleared > 0) {
                Log.i(TAG, "Cleared " + cleared + " stale pending receipt(s) from previous session");
            }
            startPrintPoll();
            String url = getServerUrl();
            Log.i(TAG, "HTTP server started on port " + port + " " + getLocalIpAddress());
            Intent broadcast = new Intent(ACTION_SERVER_STARTED);
            broadcast.setPackage(getPackageName());
            broadcast.putExtra(EXTRA_SERVER_URL, url);
            sendBroadcast(broadcast);
        } catch (IOException e) {
            Log.e(TAG, "Failed to start HTTP server", e);
            isRunning = false;
        }
    }

    private void stopServer() {
        stopPrintPoll();
        if (httpServer != null) {
            try {
                httpServer.stop();
            } catch (Exception e) {
                Log.e(TAG, "Error stopping server", e);
            }
            httpServer = null;
        }
        isRunning = false;
    }

    /** Reload printer IPs from config file. Does not dispatch print jobs (HTTP only). */
    private void pollDatabaseAndEnqueuePrintJobs() {
        try {
            PrintQueueManager queue = PrintQueueManager.getInstance(this);
            queue.reloadPrinterConfig();
        } catch (Exception e) {
            Log.e(TAG, "Print poll failed", e);
        } finally {
            if (isRunning) {
                printPollHandler.postDelayed(printPollRunnable, PRINT_POLL_INTERVAL_MS);
            }
        }
    }

    private void startPrintPoll() {
        printPollHandler.removeCallbacks(printPollRunnable);
        printPollHandler.postDelayed(printPollRunnable, PRINT_POLL_INTERVAL_MS);
        Log.d(TAG, "Print poll started (every " + (PRINT_POLL_INTERVAL_MS / 1000) + " sec)");
    }

    private void stopPrintPoll() {
        printPollHandler.removeCallbacks(printPollRunnable);
        Log.d(TAG, "Print poll stopped");
    }

    /**
     * Get the device's local IP address (e.g. on WiFi) for displaying the server URL.
     */
    public String getLocalIpAddress() {
        try {
            for (Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces(); en.hasMoreElements(); ) {
                NetworkInterface intf = en.nextElement();
                for (Enumeration<java.net.InetAddress> enumIpAddr = intf.getInetAddresses(); enumIpAddr.hasMoreElements(); ) {
                    java.net.InetAddress inetAddress = enumIpAddr.nextElement();
                    if (!inetAddress.isLoopbackAddress() && inetAddress instanceof Inet4Address) {
                        return inetAddress.getHostAddress();
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Error getting IP", e);
        }
        return "127.0.0.1";
    }

    public boolean isRunning() {
        return isRunning && httpServer != null && httpServer.isAlive();
    }

    public int getPort() {
        return port;
    }

    /**
     * Returns the base URL clients can use to reach this server (e.g. http://192.168.1.10:8080).
     */
    public String getServerUrl() {
        return "http://" + getLocalIpAddress() + ":" + getPort();
    }
}
