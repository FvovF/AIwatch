package com.application.watch.demo;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * Теперь это только окно статуса: вся логика моста живёт в BridgeService
 * и продолжает работать при закрытом приложении и погашенном экране.
 */
public class MainActivity extends Activity implements BridgeService.UiListener {

    private TextView statusView;
    private TextView logView;
    private ScrollView logScroll;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        statusView = findViewById(R.id.status);
        logView = findViewById(R.id.log);
        logScroll = findViewById(R.id.log_scroll);
        startBridge();
        askPermissionsOnce();
    }

    @Override
    protected void onStart() {
        super.onStart();
        BridgeService.setUi(this);
        statusView.setText(BridgeService.currentStatus());
        logView.setText("");
        for (String line : BridgeService.snapshotLog()) appendLog(line);
    }

    @Override
    protected void onStop() {
        super.onStop();
        BridgeService.setUi(null);
    }

    private void startBridge() {
        try {
            Intent i = new Intent(this, BridgeService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Exception e) {
            appendLog("Не удалось запустить сервис: " + e.getMessage());
        }
    }

    private void askPermissionsOnce() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        SharedPreferences prefs = getSharedPreferences("bridge", MODE_PRIVATE);
        boolean asked = prefs.getBoolean("asked_batt", false);
        if (pm != null && !asked && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
            prefs.edit().putBoolean("asked_batt", true).apply();
            try {
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                try {
                    startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                } catch (Exception ignored) {
                }
            }
        }
    }

    @Override
    public void onLog(String line) {
        runOnUiThread(() -> appendLog(line));
    }

    @Override
    public void onStatus(final String status) {
        runOnUiThread(() -> statusView.setText(status));
    }

    private void appendLog(String line) {
        logView.append(line + "\n");
        logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
    }
}
