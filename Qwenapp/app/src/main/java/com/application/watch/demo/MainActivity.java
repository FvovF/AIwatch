package com.application.watch.demo;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.ScrollView;
import android.widget.TextView;

import com.xiaomi.xms.wearable.Wearable;
import com.xiaomi.xms.wearable.message.OnMessageReceivedListener;
import com.xiaomi.xms.wearable.node.Node;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {

    // !!! Ключ зашит в APK. Для публичной сборки выноси на свой прокси-сервер.
    private static final String API_URL = "https://openrouter.ai/api/v1/chat/completions";
    private static final String API_KEY = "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";
    private static final String MODEL = "nvidia/nemotron-3.5-super-vl:free";
    private static final String SYSTEM_PROMPT =
            "Отвечай на русском языке (или на языке вопроса). Ответ должен быть максимально кратким: "
            + "одно или два предложения, не больше 200 символов. Пиши только обычным текстом: "
            + "без markdown, без звёздочек, решёток, подчёркиваний, кавычек-тильда, стрелок, списков, "
            + "эмодзи и переносов строк. Никаких вступлений, только суть.";

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView statusView;
    private TextView logView;
    private ScrollView logScroll;
    private String currentNode = null;
    private final SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private final Runnable pollNodes = new Runnable() {
        @Override
        public void run() {
            if (currentNode != null) return;
            try {
                Wearable.getNodeApi(MainActivity.this).getConnectedNodes()
                        .addOnSuccessListener(nodes -> main.post(() -> onNodes(nodes)))
                        .addOnFailureListener(e -> main.post(() -> {
                            setStatus("Нет связи с часами. Открой Mi Fitness и подключи устройство");
                            pollLater();
                        }));
            } catch (Exception e) {
                setStatus("Mi Fitness не найден на этом телефоне");
                pollLater();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        statusView = findViewById(R.id.status);
        logView = findViewById(R.id.log);
        logScroll = findViewById(R.id.log_scroll);
        log("Приложение запущено, жду часы...");
        main.post(pollNodes);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        main.removeCallbacksAndMessages(null);
        if (currentNode != null) {
            try {
                Wearable.getMessageApi(this).removeListener(currentNode);
            } catch (Exception ignored) {
            }
        }
    }

    private void pollLater() {
        main.postDelayed(pollNodes, 3000);
    }

    private void onNodes(List<Node> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            setStatus("Часы не подключены. Жду...");
            pollLater();
            return;
        }
        String id = nodes.get(0).id;
        if (id.equals(currentNode)) return;
        currentNode = id;
        setStatus("Часы подключены: " + id);
        log("Подключено устройство: " + id);
        startListening();
    }

    private void startListening() {
        OnMessageReceivedListener listener = (nodeId, message) ->
                main.post(() -> onWatchMessage(new String(message, StandardCharsets.UTF_8)));
        Wearable.getMessageApi(this).addListener(currentNode, listener)
                .addOnSuccessListener(aVoid -> main.post(() -> log("Слушаю сообщения с часов")))
                .addOnFailureListener(e -> main.post(() -> {
                    log("Не удалось подписаться: " + e.getMessage());
                    currentNode = null;
                    pollLater();
                }));
    }

    private void onWatchMessage(String raw) {
        log("Часы → " + raw);
        try {
            JSONObject obj = new JSONObject(raw);
            // канал может обернуть объект в поле data — достаём вложенный JSON
            if (!obj.has("type") && obj.opt("data") != null) {
                Object inner = obj.opt("data");
                obj = inner instanceof JSONObject ? (JSONObject) inner : new JSONObject(String.valueOf(inner));
            }
            if (!"query".equals(obj.optString("type"))) return;
            String text = obj.optString("text", "");
            if (text.isEmpty()) return;
            new Thread(() -> askAI(text)).start();
        } catch (Exception e) {
            log("Бад формат: " + raw);
        }
    }

    private void askAI(String question) {
        try {
            JSONObject body = new JSONObject();
            body.put("model", MODEL);
            body.put("max_tokens", 200);
            body.put("temperature", 0.3);
            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", SYSTEM_PROMPT));
            messages.put(new JSONObject().put("role", "user").put("content", question));
            body.put("messages", messages);

            HttpURLConnection conn = (HttpURLConnection) new URL(API_URL).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + API_KEY);
            conn.setDoOutput(true);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }

            InputStream is = conn.getResponseCode() < 400
                    ? conn.getInputStream() : conn.getErrorStream();
            String resp = readAll(is);
            if (conn.getResponseCode() >= 400) {
                log("OpenRouter HTTP " + conn.getResponseCode() + ": " + resp);
                sendToWatch("error", "Ошибка сервиса ИИ");
                return;
            }

            String answer = new JSONObject(resp)
                    .getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content");
            answer = clean(answer);
            log("ИИ ← " + answer);
            sendToWatch("answer", answer);
        } catch (Exception e) {
            log("Ошибка запроса к ИИ: " + e);
            sendToWatch("error", "Нет ответа от ИИ");
        }
    }

    private static String clean(String s) {
        s = s.replaceAll("[*_`#>|~]", "");
        s = s.replaceAll("\\s+", " ").trim();
        if (s.length() > 400) s = s.substring(0, 400);
        return s;
    }

    private void sendToWatch(String type, String text) {
        if (currentNode == null) return;
        try {
            JSONObject reply = new JSONObject();
            reply.put("type", type);
            reply.put("text", text);
            byte[] bytes = reply.toString().getBytes(StandardCharsets.UTF_8);
            Wearable.getMessageApi(this).sendMessage(currentNode, bytes)
                    .addOnSuccessListener(aVoid -> main.post(() -> log("Отправлено на часы: " + type)))
                    .addOnFailureListener(e -> main.post(() -> log("Не отправлено на часы: " + e.getMessage())));
        } catch (Exception ignored) {
        }
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }

    private void setStatus(String s) {
        main.post(() -> statusView.setText(s));
    }

    private void log(String s) {
        main.post(() -> {
            logView.append("[" + time.format(new Date()) + "] " + s + "\n");
            logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }
}
