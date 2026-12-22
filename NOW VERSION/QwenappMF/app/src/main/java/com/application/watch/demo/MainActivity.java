package com.application.watch.demo;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * Теперь это только окно статуса: вся логика моста живёт в BridgeService
 * и продолжает работать при закрытом приложении и погашенном экране.
 * Главный экран сам проверяет Bluetooth и Mi Fitness и показывает
 * результат в статусе — приложение при проблемах не закрывается.
 */
public class MainActivity extends Activity implements BridgeService.UiListener {

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(L10n.wrap(base));
    }

    private static boolean btPrompted = false;

    /** Какой мост выбран в настройках ("bridge_app"): notify (по умолчанию) или mf. */
    private static boolean notifyBridge(Context ctx) {
        return "notify".equals(ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE)
                .getString("bridge_app", "notify"));
    }

    private static String[] bridgePkgs(Context ctx) {
        return notifyBridge(ctx)
                ? new String[]{"com.mc.xiaomi1", "com.mc.xiaomi1.huawei"}
                : new String[]{"com.mi.health", "com.xiaomi.wearable"};
    }

    private static String bridgeName(Context ctx) {
        return notifyBridge(ctx) ? "Notify For Xiaomi" : "Mi Fitness";
    }

    private TextView statusView;
    private View dotView;
    private TextView logView;
    private TextView logToggle;
    private ScrollView logScroll;
    private boolean logExpanded;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // жёсткий предохранитель: даже если интерфейс развалится, экран
        // не останется пустым — покажем причину текстом
        try {
            CrashGuard.install(this);
            setContentView(R.layout.activity_main);
            statusView = findViewById(R.id.status);
            try {
                dotView = findViewById(R.id.status_dot);
            } catch (Throwable e) {
                dotView = null; // не совпал тип — покажем статус без цветной точки
            }
            logView = findViewById(R.id.log);
            logToggle = findViewById(R.id.log_toggle);
            logScroll = findViewById(R.id.log_scroll);
            findViewById(R.id.log_header).setOnClickListener(v -> setLogExpanded(!logExpanded));
            setLogExpanded(false);
            findViewById(R.id.btn_open_chat).setOnClickListener(v -> {
                try {
                    startActivity(new Intent(this, ChatActivity.class));
                } catch (Throwable e) {
                    appendLog(getString(R.string.err_open_chat, e.getMessage()));
                }
            });
            findViewById(R.id.btn_settings).setOnClickListener(v -> {
                try {
                    startActivity(new Intent(this, SettingsActivity.class));
                } catch (Throwable e) {
                    appendLog(getString(R.string.err_open_settings, e.getMessage()));
                }
            });
            // кнопка подписки: канал в Telegram открывается в браузере/приложении
            findViewById(R.id.btn_telegram).setOnClickListener(v -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://t.me/FvovFt")));
                } catch (Throwable e) {
                    appendLog(getString(R.string.err_open_tg, e.getMessage()));
                }
            });
            findViewById(R.id.btn_open_notify).setOnClickListener(v -> openBridgeManually());
            findViewById(R.id.btn_exit).setOnClickListener(v -> stopAndExit());
            UiStyle.apply(this, 640);
            animateEntrance();
        } catch (Throwable e) {
            showFallbackUi(e);
        }
        try {
            startBridge();
        } catch (Throwable ignored) {
        }
        try {
            askPermissionsOnce();
        } catch (Throwable ignored) {
        }
        // «tg @FvovFt» и повтор логов добавляются в onStart — здесь они не нужны
        appendLog(getString(R.string.log_reminder, bridgeName(this)));
    }

    /** Минимальный экран вместо упавшего интерфейса — никогда не бывает пустым. */
    private void showFallbackUi(Throwable e) {
        try {
            TextView tv = new TextView(this);
            tv.setTextSize(14);
            tv.setPadding(48, 96, 48, 48);
            tv.setText(getString(R.string.main_fallback, e));
            setContentView(tv);
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        BridgeService.setUi(this);
        updateBridgeButton(); // вернулись из Настроек — подпись может смениться
        // показываем причину прошлого падения, если она была
        try {
            String crash = getSharedPreferences("bridge", MODE_PRIVATE)
                    .getString("last_crash", null);
            if (crash != null) {
                appendLog(getString(R.string.log_last_crash, crash));
                getSharedPreferences("bridge", MODE_PRIVATE).edit().remove("last_crash").apply();
            }
        } catch (Throwable ignored) {
        }
        if (logView != null) logView.setText("");
        appendLog("tg @FvovFt");
        for (String line : BridgeService.snapshotLog()) appendLog(line);
        refreshLocalStatus();
    }

    @Override
    protected void onStop() {
        super.onStop();
        BridgeService.setUi(null);
    }

    /** Подпись кнопки запуска моста: показываем выбранный в Настройках мост. */
    private void updateBridgeButton() {
        TextView label = findViewById(R.id.btn_open_notify_text);
        if (label != null) label.setText(getString(R.string.open_bridge_fmt, bridgeName(this)));
    }

    /** Появление главного экрана: блоки всплывают по очереди сверху вниз. */
    private void animateEntrance() {
        try {
            ViewGroup root = findViewById(R.id.main_root);
            if (root == null) return;
            long delay = 0;
            for (int i = 0; i < root.getChildCount(); i++) {
                animateIn(root.getChildAt(i), delay);
                delay += 45;
            }
        } catch (Throwable ignored) {
        }
    }

    /** Мягкое появление вью: чуть снизу + проявление. */
    private static void animateIn(View v, long delay) {
        if (v == null) return;
        try {
            v.setAlpha(0f);
            v.setTranslationY(14 * v.getResources().getDisplayMetrics().density);
            v.animate().alpha(1f).translationY(0f)
                    .setDuration(200)
                    .setStartDelay(delay)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.4f))
                    .start();
        } catch (Throwable ignored) {
        }
    }

    private void startBridge() {
        try {
            // открытие приложения отменяет «Остановить и выйти» — мост снова работает
            getSharedPreferences("bridge", MODE_PRIVATE)
                    .edit().putBoolean("stopped_by_user", false).apply();
            Intent i = new Intent(this, BridgeService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Exception e) {
            appendLog(getString(R.string.err_start_service, e.getMessage()));
        }
    }

    /** Кнопка «Остановить и выйти»: полная остановка. Гасим мост, его автозапуск,
     * журнал и убиваем весь процесс — раньше процесс оставался жить (кэшировался),
     * и в журнале появлялись сообщения уже после «выхода»: незавершённый запрос
     * к ИИ и таймеры продолжали работать, а статический буфер лога переживал выход. */
    @SuppressLint("ApplySharedPref")
    private void stopAndExit() {
        try {
            // commit, а не apply: процесс сейчас умрёт, apply мог бы не успеть записать
            getSharedPreferences("bridge", MODE_PRIVATE)
                    .edit().putBoolean("stopped_by_user", true).commit();
            stopService(new Intent(this, BridgeService.class));
        } catch (Throwable ignored) {
        }
        // журнал живёт в памяти процесса — чистим, чтобы консоль после
        // выхода была новой, без сообщений прошлой сессии
        BridgeService.clearLog();
        if (logView != null) logView.setText("");
        finishAndRemoveTask(); // убрать и из «недавних»
        // полный выход: убиваем процесс целиком. Держим паузу, чтобы успели
        // выполниться stopService/onDestroy и снялось уведомление из шторки
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                Process.killProcess(Process.myPid());
                System.exit(0);
            } catch (Throwable ignored) {
            }
        }, 300);
    }

    @SuppressLint("BatteryLife")
    private void askPermissionsOnce() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        if (Build.VERSION.SDK_INT >= 23) {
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
    }

    // ----- статус на главном экране: проверяем всё сами и показываем -----

    /** Мгновенная проверка Bluetooth и выбранного моста — не ждём ответа сервиса. */
    private void refreshLocalStatus() {
        if (statusView == null) return; // запасной экран — статус показывать некуда
        if (!isBluetoothEnabled()) {
            applyStatus(getString(R.string.status_bt_off));
        } else if (!isBridgeInstalled()) {
            applyStatus(getString(R.string.status_bridge_not_installed_fmt, bridgeName(this)));
        } else {
            applyStatus(translate(BridgeService.currentStatus()));
        }
    }

    private boolean isBluetoothEnabled() {
        try {
            BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
            BluetoothAdapter a = bm == null ? null : bm.getAdapter();
            return a != null && a.isEnabled();
        } catch (Throwable e) {
            return true; // не смогли проверить — не пугаем ложной тревогой
        }
    }

    private boolean isBridgeInstalled() {
        try {
            PackageManager pm = getPackageManager();
            for (String pkg : bridgePkgs(this)) {
                try {
                    pm.getPackageInfo(pkg, 0);
                    return true;
                } catch (Exception ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** Человекопонятный статус вместо технического ответа сервиса. */
    private String translate(String s) {
        if (s == null || s.isEmpty()) return getString(R.string.status_searching);
        String name = bridgeName(this);
        if (s.startsWith(getString(R.string.status_service_no_answer))
                || s.startsWith(getString(R.string.status_no_service))
                || s.startsWith(getString(R.string.status_bridge_not_installed_fmt, name))) {
            return getString(R.string.status_not_running_fmt, name);
        }
        return s;
    }

    /** Текст статуса + цвет точки: зелёный — подключено, красный — проблема. */
    private void applyStatus(String s) {
        if (statusView == null || dotView == null) return; // запасной экран
        statusView.setText(s);
        // сравнение с теми же ресурсами, которыми сервис формирует статус
        boolean ok = s.startsWith(getString(R.string.status_connected));
        boolean error = s.startsWith(getString(R.string.status_bt_off))
                || s.startsWith(getString(R.string.status_no_service))
                || s.startsWith(getString(R.string.status_service_no_answer))
                || s.startsWith(getString(R.string.status_not_connected))
                || s.contains(bridgeName(this));
        if (ok) {
            dotView.setBackgroundResource(R.drawable.bg_dot_ok);
        } else if (error) {
            dotView.setBackgroundResource(R.drawable.bg_dot_error);
        } else {
            dotView.setBackgroundResource(R.drawable.bg_dot);
        }
    }

    /** Ручной запуск выбранного моста по кнопке на главном экране. */
    private void openBridgeManually() {
        try {
            PackageManager pm = getPackageManager();
            Intent i = null;
            for (String pkg : bridgePkgs(this)) {
                i = pm.getLaunchIntentForPackage(pkg);
                if (i != null) break;
            }
            if (i == null) {
                appendLog(getString(R.string.log_bridge_not_installed, bridgeName(this)));
                return;
            }
            appendLog(getString(R.string.log_opening_bridge, bridgeName(this)));
            startActivity(i);
        } catch (Throwable e) {
            appendLog(getString(R.string.err_open_bridge));
        }
    }

    @Override
    public void onLog(String line) {
        runOnUiThread(() -> appendLog(line));
    }

    @Override
    public void onStatus(final String status) {
        runOnUiThread(() -> {
            // если Bluetooth выключен или Mi Fitness не установлен — локальная
            // проверка важнее ответа сервиса
            if (!isBluetoothEnabled()) {
                applyStatus(getString(R.string.status_bt_off));
            } else if (!isBridgeInstalled()) {
                applyStatus(getString(R.string.status_bridge_not_installed_fmt, bridgeName(this)));
            } else {
                applyStatus(translate(status));
            }
        });
    }


    private void setLogExpanded(boolean expanded) {
        if (logScroll == null) return;
        logExpanded = expanded;
        logScroll.setVisibility(expanded ? View.VISIBLE : View.GONE);
        if (logToggle != null) {
            logToggle.setText(getString(expanded ? R.string.hide_log : R.string.show_log));
        }
    }

    private void appendLog(String line) {
        if (logView == null || logScroll == null) return; // запасной экран
        logView.append(line + "\n");
        logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
    }
}
