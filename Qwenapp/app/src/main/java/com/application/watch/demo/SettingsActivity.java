package com.application.watch.demo;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Страница настроек: адрес API (Base URL), модель и ключ нейросети.
 * Поля при открытии заполнены сохранёнными значениями, а если их ещё нет —
 * тем, что зашито в коде. Всё хранится в SharedPreferences ("bridge"),
 * BridgeService читает значения при каждом запросе, поэтому изменение
 * действует сразу, без перезапуска сервиса.
 */
public class SettingsActivity extends Activity {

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
            urlView.setText(prefs.getString("base_url", BridgeService.DEFAULT_API_URL));
            modelView.setText(prefs.getString("model", BridgeService.DEFAULT_MODEL));
            keyView.setText(prefs.getString("api_key", ""));
            findViewById(R.id.save_settings).setOnClickListener(v -> {
                String url = urlView.getText().toString().trim();
                if (url.isEmpty()) url = BridgeService.DEFAULT_API_URL; // пустое поле — вернуть заводской адрес
                String model = modelView.getText().toString().trim();
                if (model.isEmpty()) model = BridgeService.DEFAULT_MODEL;
                prefs.edit()
                        .putString("base_url", url)
                        .putString("model", model)
                        .putString("api_key", keyView.getText().toString().trim())
                        .apply();
                Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show();
                finish();
            });
            findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        } catch (Throwable e) {
            showFallbackUi(e);
        }
    }

    /** Минимальный экран вместо упавшего интерфейса — никогда не бывает пустым. */
    private void showFallbackUi(Throwable e) {
        try {
            TextView tv = new TextView(this);
            tv.setTextSize(14);
            tv.setPadding(48, 96, 48, 48);
            tv.setText("Настройки не смогли открыться, но сервис моста продолжает работать.\n\n"
                    + "Причина: " + e);
            setContentView(tv);
        } catch (Throwable ignored) {
        }
    }
}
