package com.example.caposbackground;

import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.ContentResolver;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.example.caposbackground.escpos.UsbEscPosConnection;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "MainActivity";
    private static final int NOTIFICATION_PERMISSION_REQUEST = 1;
    private static final int STORAGE_PERMISSION_REQUEST = 2;
    /** Extra from {@link BootCompletedReceiver} when startForegroundService is blocked. */
    public static final String EXTRA_AUTO_START = "auto_start";

    private final ActivityResultLauncher<String[]> selectConfigFileLauncher = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(),
            uri -> {
                if (uri == null) return;
                try {
                    getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception e) {
                    Log.w(TAG, "Persistable permission not granted; installing from temporary access", e);
                }
                applySelectedConfig(uri);
            });
    private final ActivityResultLauncher<Intent> selectConfigFileFallbackLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
                android.net.Uri uri = result.getData().getData();
                if (uri == null) return;
                applySelectedConfig(uri);
            });

    /** Server state from broadcasts (works even when getInstance() is null). */
    private boolean serverRunning;
    private String serverUrl;
    /** Do not auto-start again in this session after the user taps Stop. */
    private boolean userStoppedThisSession;

    private Button buttonToggle;
    private Button buttonCopy;
    private TextView textUrl;
    private TextView labelUrl;
    private TextView status;

    private final BroadcastReceiver serverStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            runOnUiThread(() -> {
                if (HttpServerForegroundService.ACTION_SERVER_STARTED.equals(intent.getAction())) {
                    serverRunning = true;
                    serverUrl = intent.getStringExtra(HttpServerForegroundService.EXTRA_SERVER_URL);
                    if (serverUrl == null) serverUrl = "";
                    updateUi();
                } else if (HttpServerForegroundService.ACTION_SERVER_STOPPED.equals(intent.getAction())) {
                    serverRunning = false;
                    serverUrl = null;
                    updateUi();
                }
            });
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_main);
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });

        buttonToggle = findViewById(R.id.button_toggle);
        buttonCopy = findViewById(R.id.button_copy);
        textUrl = findViewById(R.id.text_url);
        labelUrl = findViewById(R.id.label_url);
        status = findViewById(R.id.status);

        ensureNotificationPermission();
        buttonToggle.setOnClickListener(v -> toggleServer());
        buttonCopy.setOnClickListener(v -> copyUrlToClipboard());
        findViewById(R.id.button_select_config).setOnClickListener(v -> openPrinterConfigFilePicker());
        requestUsbPrinterPermissionIfNeeded();
    }

    @Override
    protected void onResume() {
        super.onResume();
        HttpServerForegroundService svc = HttpServerForegroundService.getInstance();
        if (svc != null && svc.isRunning()) {
            serverRunning = true;
            serverUrl = svc.getServerUrl();
            if (buttonToggle != null) updateUi();
            return;
        }
        if (buttonToggle != null) updateUi();
        if (userStoppedThisSession) return;
        boolean fromBootFallback = getIntent() != null && getIntent().getBooleanExtra(EXTRA_AUTO_START, false);
        boolean shouldRun = fromBootFallback
                || HttpServerForegroundService.isAutoStartEnabled(this)
                || PrinterConfig.hasUsableConfig(this);
        if (shouldRun) {
            Log.i(TAG, "Auto-starting HTTP service from UI so printing is available immediately");
            startServer();
        }
    }

    /** Copy printer_ips.json into app storage, reload IPs, then start HTTP so the first print works. */
    private void applySelectedConfig(Uri uri) {
        try {
            PrinterConfig.installFromUri(this, uri);
            PrintQueueManager queue = PrintQueueManager.getInstance(this);
            queue.reloadPrinterConfig();
            Toast.makeText(this, getString(R.string.printer_config_loaded, queue.getConfigSummary()),
                    Toast.LENGTH_LONG).show();
            startServerIfNeeded();
            requestUsbPrinterPermissionIfNeeded();
        } catch (Exception e) {
            Log.e(TAG, "Failed to install printer_ips.json", e);
            Toast.makeText(this, getString(R.string.printer_config_select_failed) + ": " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    /** If thermal or kitchen is USB, ask for USB printer access while the UI is visible. */
    private void requestUsbPrinterPermissionIfNeeded() {
        try {
            PrintQueueManager queue = PrintQueueManager.getInstance(this);
            if (queue != null) queue.reloadPrinterConfig();
            PrinterConfig cfg = new PrinterConfig(this);
            if (cfg.usesAnyUsbPrinter()) {
                UsbEscPosConnection.requestPermissionIfNeeded(this);
            }
        } catch (Exception e) {
            Log.w(TAG, "USB permission prompt skipped", e);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter();
        filter.addAction(HttpServerForegroundService.ACTION_SERVER_STARTED);
        filter.addAction(HttpServerForegroundService.ACTION_SERVER_STOPPED);
        ContextCompat.registerReceiver(this, serverStateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    @Override
    protected void onStop() {
        super.onStop();
        uiHandler.removeCallbacksAndMessages(null);
        try {
            unregisterReceiver(serverStateReceiver);
        } catch (IllegalArgumentException ignored) { /* not registered */ }
    }

    private void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_PERMISSION_REQUEST);
            }
        }
    }

    /**
     * Ask for reboot-related permissions only after the HTTP server is already running.
     * Opening Settings in onCreate backgrounds the app and Android 12+ then blocks the service,
     * which is why the first print after selecting printer_ips.json failed.
     */
    private void requestRebootPermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && !Environment.isExternalStorageManager()) {
            Toast.makeText(this, R.string.allow_all_files_access, Toast.LENGTH_LONG).show();
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } catch (Exception e) {
                Log.w(TAG, "Could not open all-files access settings", e);
            }
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                try {
                    Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                } catch (Exception e) {
                    Log.w(TAG, "Could not request battery optimization exemption", e);
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, STORAGE_PERMISSION_REQUEST);
        }
    }

    private void toggleServer() {
        if (isServerRunning()) {
            stopServer();
        } else {
            startServer();
        }
    }

    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    /** Start HTTP immediately (never the boot-wait path) so the first print can be received. */
    private void startServerIfNeeded() {
        HttpServerForegroundService svc = HttpServerForegroundService.getInstance();
        if (svc != null && svc.isRunning()) return;
        startServer();
    }

    private void startServer() {
        try {
            HttpServerForegroundService.start(this);
            Toast.makeText(this, R.string.service_running, Toast.LENGTH_SHORT).show();
            updateUi();
            scheduleUiRefresh(0, 15);
            uiHandler.postDelayed(this::requestRebootPermissionsIfNeeded, 1500);
        } catch (Exception e) {
            Log.e(TAG, "Failed to start foreground service", e);
            Toast.makeText(this, "Cannot start service: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** Poll until we receive server URL from broadcast (handles getInstance() null). */
    private void scheduleUiRefresh(int attempt, int maxAttempts) {
        if (attempt >= maxAttempts) return;
        uiHandler.postDelayed(() -> {
            updateUi();
            if (!serverRunning) {
                scheduleUiRefresh(attempt + 1, maxAttempts);
            }
        }, 400);
    }

    private void stopServer() {
        userStoppedThisSession = true;
        HttpServerForegroundService.setAutoStartEnabled(this, false);
        stopService(new Intent(this, HttpServerForegroundService.class));
        serverRunning = false;
        serverUrl = null;
        updateUi();
    }

    private boolean isServerRunning() {
        return serverRunning;
    }

    private void updateUi() {
        if (serverRunning && serverUrl != null) {
            buttonToggle.setText(R.string.stop_server);
            textUrl.setText(serverUrl);
            textUrl.setVisibility(View.VISIBLE);
            labelUrl.setVisibility(View.VISIBLE);
            buttonCopy.setVisibility(View.VISIBLE);
            status.setText(R.string.service_running);
        } else {
            buttonToggle.setText(R.string.start_server);
            textUrl.setVisibility(View.GONE);
            labelUrl.setVisibility(View.GONE);
            buttonCopy.setVisibility(View.GONE);
            status.setText(R.string.server_stopped);
        }
    }

    /** Open system file picker so user can select printer_ips.json (e.g. from Download/CaposBackground). */
    private void openPrinterConfigFilePicker() {
        try {
            selectConfigFileLauncher.launch(new String[]{"*/*"});
        } catch (Exception e) {
            Log.w(TAG, "OpenDocument picker launch failed, trying fallback", e);
            try {
                Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
                fallback.setType("*/*");
                fallback.addCategory(Intent.CATEGORY_OPENABLE);
                selectConfigFileFallbackLauncher.launch(Intent.createChooser(fallback, "Select printer_ips.json"));
            } catch (Exception ex) {
                Log.e(TAG, "No file picker available", ex);
                Toast.makeText(this, R.string.printer_config_select_failed, Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void copyUrlToClipboard() {
        if (!serverRunning || serverUrl == null) return;
        String url = serverUrl;
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Server URL", url));
            Toast.makeText(this, R.string.url_copied, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == NOTIFICATION_PERMISSION_REQUEST && grantResults.length > 0
                && grantResults[0] != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Notification permission helps show that the server is running.", Toast.LENGTH_LONG).show();
        }
        if (requestCode == STORAGE_PERMISSION_REQUEST && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Storage access granted. Printer config can be read from Download/CaposBackground/.", Toast.LENGTH_SHORT).show();
        }
    }
}
