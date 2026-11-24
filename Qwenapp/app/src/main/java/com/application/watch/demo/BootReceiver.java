package com.application.watch.demo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Поднимает мост после перезагрузки телефона. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        // если мост остановлен кнопкой «Остановить и выйти» — не поднимаем его
        // после перезагрузки, пока приложение не откроют снова
        if (context.getSharedPreferences("bridge", Context.MODE_PRIVATE)
                .getBoolean("stopped_by_user", false)) return;
        try {
            Intent svc = new Intent(context, BridgeService.class);
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(svc);
            else context.startService(svc);
        } catch (Exception ignored) {
            // Android 14+ может не пустить сервис из бута — тогда он поднимется
            // при открытии приложения или следующем запуске
        }
    }
}
