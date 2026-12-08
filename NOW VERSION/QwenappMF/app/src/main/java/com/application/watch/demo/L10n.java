package com.application.watch.demo;

import android.content.Context;
import android.content.res.Configuration;
import android.os.Build;

import java.util.Locale;

/**
 * Язык интерфейса: выбирается в настройках ("lang" в prefs "bridge" —
 * "ru" по умолчанию или "en") и применяется через подмену locale в
 * конфигурации контекста. Активити получают перевёрнутый контекст в
 * attachBaseContext, сервис и уведомления берут строки через str()/fmt().
 */
public final class L10n {

    private L10n() {
    }

    /** Выбранный язык ("ru"/"en"); без настройки — русский по умолчанию. */
    public static String lang(Context c) {
        return c.getSharedPreferences("bridge", Context.MODE_PRIVATE)
                .getString("lang", "ru");
    }

    /** Контекст с locale выбранного языка — getString выдаст нужный язык. */
    public static Context wrap(Context c) {
        Locale loc = "en".equals(lang(c)) ? new Locale("en") : new Locale("ru");
        Configuration cfg = new Configuration(c.getResources().getConfiguration());
        if (Build.VERSION.SDK_INT >= 17) cfg.setLocale(loc);
        else cfg.locale = loc;
        return c.createConfigurationContext(cfg);
    }

    /** Строка ресурса на выбранном языке (для сервисов и статических мест). */
    public static String str(Context c, int id) {
        return wrap(c).getString(id);
    }

    /** Форматированная строка ресурса на выбранном языке. */
    public static String fmt(Context c, int id, Object... args) {
        return wrap(c).getString(id, args);
    }
}
