package com.application.watch.demo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Looper;
import android.os.Process;

/**
 * Страховка от падений. Приложение переживает любой сбой:
 * - сбой в служебном потоке — просто игнорируем, процесс живёт;
 * - сбой в главном потоке — показываем уведомление с причиной и
 *   запускаем цикл сообщений Android заново (Looper.loop), после чего
 *   экран и сервис продолжают работать как ни в чём не бывало.
 * Падение целиком (тихо, без системного диалога) — только если сбои
 * пошли серией, чтобы не крутиться в бесконечном цикле.
 */
public final class CrashGuard {

    private static final String ALERT_CHANNEL_ID = "alerts";
    private static final String SILENT_CHANNEL_ID = "silent";
    private static final int CRASH_NOTIF_ID = 4;
    /** Столько сбоев за жизнь процесса переживаем, потом тихо завершаемся. */
    private static final int MAX_SURVIVED_CRASHES = 50;
    /** Уведомление о сбое не чаще раза в 10 минут. */
    private static final long NOTIF_COOLDOWN_MS = 10 * 60 * 1000L;

    private static boolean installed = false;
    private static int survived = 0;
    private static long lastNotifAt = 0L;

    private CrashGuard() {
    }

    public static void install(Context context) {
        if (installed) return;
        installed = true;
        final Context app = context.getApplicationContext();
        final Thread mainThread = Looper.getMainLooper().getThread();
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            String reason = describe(e);
            try {
                app.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit()
                        .putString("last_crash", reason)
                        .apply();
            } catch (Throwable ignored) {
            }
            if (thread == mainThread) {
                survived++;
                if (survived > MAX_SURVIVED_CRASHES) {
                    // серия сбоев — тихо завершаемся, чтобы не крутиться в цикле
                    Process.killProcess(Process.myPid());
                    System.exit(10);
                    return;
                }
                showCrashNotification(app, reason);
                // главный поток восстанавливаем: заново входим в цикл сообщений.
                // Этот вызов не возвращает — поток продолжает обслуживать экран и сервис
                Looper.loop();
                return;
            }
            // служебный поток — просто игнорируем, приложение живёт
        });
    }

    private static void showCrashNotification(Context app, String reason) {
        try {
            if (survived > 1) return; // уведомляем только об первом сбое за запуск
            long now = System.currentTimeMillis();
            if (now - lastNotifAt < NOTIF_COOLDOWN_MS) return;
            lastNotifAt = now;
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                // беззвучный канал — сбой и так переживается автоматически
                NotificationChannel ch = new NotificationChannel(SILENT_CHANNEL_ID,
                        L10n.str(app, R.string.ch_silent), NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(ch);
            }
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = null;
            try {
                pi = PendingIntent.getActivity(app, 0, new Intent(app, MainActivity.class), flags);
            } catch (Throwable ignored) {
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(app, SILENT_CHANNEL_ID)
                    : new Notification.Builder(app);
            b.setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle(L10n.str(app, R.string.crash_title))
                    .setContentText(L10n.str(app, R.string.crash_text))
                    .setStyle(new Notification.BigTextStyle().bigText(
                            L10n.fmt(app, R.string.crash_big, reason)))
                    .setAutoCancel(true);
            if (pi != null) b.setContentIntent(pi);
            nm.notify(CRASH_NOTIF_ID, b.build());
        } catch (Throwable ignored) {
        }
    }

    private static String describe(Throwable e) {
        StringBuilder sb = new StringBuilder();
        sb.append(e.getClass().getSimpleName());
        if (e.getMessage() != null) sb.append(": ").append(e.getMessage());
        StackTraceElement[] st = e.getStackTrace();
        int shown = 0;
        for (StackTraceElement f : st) {
            sb.append("\n  ").append(f);
            if (++shown >= 6) break;
        }
        return sb.toString();
    }
}
