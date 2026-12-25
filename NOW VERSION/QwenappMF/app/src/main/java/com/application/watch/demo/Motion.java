package com.application.watch.demo;

import android.content.Context;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.Settings;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/** Короткое точечное движение и тактильный отклик (HIG motion.md, playing-haptics.md):
 * анимации краткие и отключаются системной шкалой («убрать анимации»),
 * хаптика — только на дискретные события: выбор и ошибка, не на каждую отправку. */
final class Motion {
    private Motion() {}

    /** Системная шкала аниматоров: 0 — пользователь просил без анимаций. */
    static boolean motionOn(Context c) {
        try {
            return Settings.Global.getFloat(c.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f;
        } catch (Throwable e) {
            return true;
        }
    }

    /** Появление строки ленты: проявление и подъём на 8dp, без каскада задержек. */
    static void popIn(View v) {
        if (v == null || !motionOn(v.getContext())) return;
        float density = v.getResources().getDisplayMetrics().density;
        v.setAlpha(0f);
        v.setTranslationY(8f * density);
        v.animate().alpha(1f).translationY(0f)
                .setDuration(180)
                .setInterpolator(new DecelerateInterpolator(1.5f))
                .start();
    }

    /** Раскрытие журнала: только проявление, без сдвига. */
    static void fadeIn(View v) {
        if (v == null || !motionOn(v.getContext())) return;
        v.setAlpha(0f);
        v.animate().alpha(1f).setDuration(150).start();
    }

    /** Выбор в списке: короткий «тик» — selection-хаптика iOS. */
    static void tick(Context c) {
        play(c, Build.VERSION.SDK_INT >= 30
                ? VibrationEffect.EFFECT_TICK : VibrationEffect.EFFECT_CLICK);
    }

    /** Запрос не удался: двойной щелчок вместо тихой неудачи. */
    static void error(Context c) {
        play(c, VibrationEffect.EFFECT_DOUBLE_CLICK);
    }

    private static void play(Context c, int effect) {
        try {
            Vibrator v = vibrator(c);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= 29) {
                v.vibrate(VibrationEffect.createPredefined(effect));
            } else {
                v.vibrate(30);
            }
        } catch (Throwable ignored) {
        }
    }

    private static Vibrator vibrator(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager m = (VibratorManager)
                        c.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                return m == null ? null : m.getDefaultVibrator();
            }
            return (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
        } catch (Throwable e) {
            return null;
        }
    }
}
