package com.application.watch.demo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Страница настроек: адрес API (Base URL), модель, ключ нейросети и выбор
 * моста к часам (Mi Fitness или Notify For Xiaomi — "bridge_app").
 * Поля при открытии заполнены сохранёнными значениями, а если их ещё нет —
 * тем, что зашито в коде. Всё хранится в SharedPreferences ("bridge"),
 * BridgeService читает значения при каждом запросе, поэтому изменение
 * действует сразу, без перезапуска сервиса.
 * Кнопка «Проверить подключение» отправляет тестовый запрос с теми значениями,
 * что сейчас в полях, и показывает код ответа — чтобы не ждать первой отправки
 * с часов, чтобы узнать, что ключ неверный.
 */
public class SettingsActivity extends Activity {

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(L10n.wrap(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            CrashGuard.install(this);
            setContentView(R.layout.activity_settings);
            SharedPreferences prefs = getSharedPreferences("bridge", MODE_PRIVATE);
            EditText urlView = findViewById(R.id.base_url);
            EditText modelView = findViewById(R.id.model);
            EditText keyView = findViewById(R.id.api_key);
            EditText promptView = findViewById(R.id.system_prompt);
            urlView.setText(prefs.getString("base_url", BridgeService.DEFAULT_API_URL));
            modelView.setText(prefs.getString("model", BridgeService.DEFAULT_MODEL));
            keyView.setText(SecretStore.getApiKey(this));
            String savedPrompt = prefs.getString("system_prompt", "");
            promptView.setText(BridgeService.isBuiltInSystemPrompt(savedPrompt)
                    ? BridgeService.defaultSystemPrompt(this) : savedPrompt);
            final Button thinkingBtn = findViewById(R.id.btn_thinking);
            updateThinkingLabel(thinkingBtn);
            thinkingBtn.setOnClickListener(v -> new AlertDialog.Builder(this)
                    .setTitle(R.string.thinking_title)
                    .setSingleChoiceItems(thinkingNames(), BridgeService.thinkingLevelIndex(this),
                            (d, which) -> {
                                prefs.edit().putString("thinking_level",
                                        BridgeService.THINKING_LEVELS[which]).apply();
                                updateThinkingLabel(thinkingBtn);
                                d.dismiss();
                            })
                    .setNegativeButton(R.string.cancel, null)
                    .show());
            final Button bridgeBtn = findViewById(R.id.btn_bridge);
            updateBridgeLabel(bridgeBtn);
            final Button langBtn = findViewById(R.id.btn_lang);
            updateLangLabel(langBtn);
            langBtn.setOnClickListener(v -> {
                String[] names = {getString(R.string.lang_ru), getString(R.string.lang_en)};
                String[] values = {"ru", "en"};
                int current = "en".equals(prefs.getString("lang", "ru")) ? 1 : 0;
                new AlertDialog.Builder(this)
                        .setTitle(getString(R.string.lang_label))
                        .setSingleChoiceItems(names, current, (d, which) -> {
                            prefs.edit().putString("lang", values[which]).apply();
                            updateLangLabel(langBtn);
                            d.dismiss();
                            recreate(); // применить язык к текущему экрану сразу
                        })
                        .setNegativeButton(getString(R.string.cancel), null)
                        .show();
            });
            bridgeBtn.setOnClickListener(v -> {
                final String[] names = {"Mi Fitness", "Notify For Xiaomi"};
                final String[] values = {"mf", "notify"};
                int current = "notify".equals(prefs.getString("bridge_app", "notify")) ? 1 : 0;
                new AlertDialog.Builder(this)
                        .setTitle(getString(R.string.bridge_title))
                        .setSingleChoiceItems(names, current, (d, which) -> {
                            prefs.edit().putString("bridge_app", values[which]).apply();
                            updateBridgeLabel(bridgeBtn);
                            Toast.makeText(this, getString(R.string.bridge_switched, names[which]),
                                    Toast.LENGTH_SHORT).show();
                            BridgeService.onBridgeSettingChanged(this);
                            d.dismiss();
                        })
                        .setNegativeButton(getString(R.string.cancel), null)
                        .show();
            });
            findViewById(R.id.btn_test).setOnClickListener(v -> testConnection());
            findViewById(R.id.save_settings).setOnClickListener(v -> {
                String url = urlView.getText().toString().trim();
                if (url.isEmpty()) url = BridgeService.DEFAULT_API_URL; // пустое поле — вернуть заводской адрес
                String model = modelView.getText().toString().trim();
                if (model.isEmpty()) model = BridgeService.DEFAULT_MODEL;
                prefs.edit()
                        .putString("base_url", url)
                        .putString("model", model)
                        .apply();
                SecretStore.setApiKey(this, keyView.getText().toString());
                String prompt = promptView.getText().toString().trim();
                SharedPreferences.Editor editor = prefs.edit();
                if (BridgeService.isBuiltInSystemPrompt(prompt)) {
                    editor.remove("system_prompt");
                } else {
                    editor.putString("system_prompt", prompt);
                }
                editor.apply();
                Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show();
                finish();
            });
            findViewById(R.id.btn_back).setOnClickListener(v -> finish()); // стрелка в шапке
            findViewById(R.id.btn_back_bottom).setOnClickListener(v -> finish());
            UiStyle.apply(this, 640);
            animateEntrance();
        } catch (Throwable e) {
            showFallbackUi(e);
        }
    }

    /** Появление экрана: блоки всплывают по очереди сверху вниз. */
    private void animateEntrance() {
        try {
            ViewGroup root = findViewById(R.id.settings_root);
            if (root == null) return;
            long delay = 0;
            for (int i = 0; i < root.getChildCount(); i++) {
                animateIn(root.getChildAt(i), delay);
                delay += 40;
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

    /** Тестовый запрос с значениями из полей: адрес + модель + ключ. */
    private void testConnection() {
        try {
            final Button btn = findViewById(R.id.btn_test);
            final String url = urlOr(urlView());
            final String model = modelOr(modelView());
            final String key = textOf(keyView());
            if (key.isEmpty()) {
                Toast.makeText(this, getString(R.string.enter_key_first), Toast.LENGTH_SHORT).show();
                return;
            }
            btn.setEnabled(false);
            btn.setText(getString(R.string.testing));
            new Thread(() -> {
                String result;
                int code = 0;
                try {
                    JSONObject body = new JSONObject();
                    body.put("model", model);
                    body.put("max_tokens", 5);
                    BridgeService.applyThinkingLevel(this, body);
                    JSONArray messages = new JSONArray();
                    messages.put(new JSONObject().put("role", "user").put("content", "ping"));
                    body.put("messages", messages);
                    HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(BridgeService.thinkingLevelIndex(this) == 0 ? 20000 : 120000);
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setRequestProperty("Authorization", "Bearer " + key);
                    conn.setDoOutput(true);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    code = conn.getResponseCode();
                    result = code < 400
                            ? getString(R.string.test_ok, model)
                            : getString(R.string.test_http_err, code, BridgeService.httpHint(this, code));
                } catch (Exception e) {
                    result = getString(R.string.test_no_service, shortMsg(e));
                }
                final String r = result;
                runOnUiThread(() -> {
                    btn.setEnabled(true);
                    btn.setText(getString(R.string.test_connection));
                    Toast.makeText(this, r, Toast.LENGTH_LONG).show();
                });
            }, "settings-test").start();
        } catch (Throwable e) {
            Toast.makeText(this, getString(R.string.test_failed, e), Toast.LENGTH_LONG).show();
        }
    }

    private EditText urlView() {
        return findViewById(R.id.base_url);
    }

    private String[] thinkingNames() {
        return new String[]{getString(R.string.thinking_default),
                getString(R.string.thinking_low), getString(R.string.thinking_medium),
                getString(R.string.thinking_high)};
    }

    private void updateThinkingLabel(Button row) {
        String value = thinkingNames()[BridgeService.thinkingLevelIndex(this)];
        row.setText(getString(R.string.thinking_btn_fmt, value));
    }

    private void updateBridgeLabel(Button row) {
        boolean notify = "notify".equals(getSharedPreferences("bridge", MODE_PRIVATE)
                .getString("bridge_app", "notify"));
        String value = notify ? "Notify For Xiaomi" : "Mi Fitness";
        row.setText(getString(R.string.bridge_btn_fmt, value));
    }

    /** Подпись кнопки языка: показывает текущий выбор. */
    private void updateLangLabel(Button row) {
        String name = "en".equals(L10n.lang(this))
                ? getString(R.string.lang_en) : getString(R.string.lang_ru);
        row.setText(getString(R.string.lang_btn_fmt, name));
    }

    private EditText modelView() {
        return findViewById(R.id.model);
    }

    private EditText keyView() {
        return findViewById(R.id.api_key);
    }

    private static String textOf(EditText v) {
        return v == null ? "" : v.getText().toString().trim();
    }

    private String urlOr(EditText v) {
        String s = textOf(v);
        return s.isEmpty() ? BridgeService.DEFAULT_API_URL : s;
    }

    private String modelOr(EditText v) {
        String s = textOf(v);
        return s.isEmpty() ? BridgeService.DEFAULT_MODEL : s;
    }

    private static String shortMsg(Throwable e) {
        String s = String.valueOf(e.getMessage());
        return s.isEmpty() ? e.getClass().getSimpleName()
                : (s.length() > 120 ? s.substring(0, 120) : s);
    }

    /** Минимальный экран вместо упавшего интерфейса — никогда не бывает пустым. */
    private void showFallbackUi(Throwable e) {
        try {
            TextView tv = new TextView(this);
            tv.setTextSize(14);
            tv.setPadding(48, 96, 48, 48);
            tv.setText(getString(R.string.settings_fallback, e));
            setContentView(tv);
        } catch (Throwable ignored) {
        }
    }
}
