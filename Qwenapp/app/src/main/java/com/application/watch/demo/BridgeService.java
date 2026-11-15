package com.application.watch.demo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Постоянный мост часы ↔ ИИ. Живёт в foreground-сервисе, чтобы работать
 * при погашенном экране и закрытом приложении. Если интернета нет —
 * запрос копится в очередь и отправляется, когда сеть вернётся.
 */
public class BridgeService extends Service {

    // Ключ больше не зашит в APK — вводится на главном экране и хранится
    // в SharedPreferences ("bridge" → "api_key").
    private static final String API_URL = "https://api.groq.com/openai/v1/chat/completions";
    private static final String MODEL = "qwen/qwen3.8-27b";
    private static final String SYSTEM_PROMPT =
            "Отвечай на русском языке (или на языке вопроса). Ответ должен быть максимально кратким: "
            + "одно или два предложения, не больше 200 символов. Пиши только обычным текстом: "
            + "без markdown, без звёздочек, решёток, подчёркиваний, кавычек-тильда, стрелок, списков, "
            + "эмодзи и переносов строк. Никаких вступлений, только суть.";

    private static final String CHANNEL_ID = "bridge";
    private static final int NOTIF_ID = 1;
    private static final int MAX_NET_RETRIES = 5;
    private static final long QUEUE_POLL_MS = 10000L;
    private static final int OUTBOX_LIMIT = 10;

    public interface UiListener {
        void onLog(String line);

        void onStatus(String status);
    }

    private static final ArrayDeque<String> logBuffer = new ArrayDeque<>();
    private static volatile UiListener ui;
    private static volatile String lastStatus = "";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private String currentNode = null;
    private final Set<String> inFlight = new HashSet<>();
    private final ArrayDeque<Pending> queue = new ArrayDeque<>();
    private final List<String[]> outbox = new ArrayList<>();
    private boolean netCallbackRegistered = false;
    private boolean queuePolling = false;
    private ConnectivityManager.NetworkCallback netCallback;

    private static final class Pending {
        final String text;
        int retries = 0;

        Pending(String text) {
            this.text = text;
        }
    }

    public static void setUi(UiListener l) {
        ui = l;
    }

    public static List<String> snapshotLog() {
        synchronized (logBuffer) {
            return new ArrayList<>(logBuffer);
        }
    }

    public static String currentStatus() {
        return lastStatus;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } catch (Exception e) {
                // на некоторых прошивках тип connected_device не даёт подняться без часов
                try {
                    startForeground(NOTIF_ID, n);
                } catch (Exception ignored) {
                    // не поднялись — обязаны остановиться, иначе Android уронит процесс
                    stopSelf();
                    return;
                }
            }
        } else {
            try {
                startForeground(NOTIF_ID, n);
            } catch (Exception ignored) {
                stopSelf();
                return;
            }
        }
        log("Мост запущен, ищу часы...");
        log("Совет: на Xiaomi/MiUI разреши этому приложению Автозапуск и поставь 'Нет ограничений' в экономии батареи");
        main.post(pollNodes);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (netCallbackRegistered) {
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                cm.unregisterNetworkCallback(netCallback);
            } catch (Exception ignored) {
            }
            netCallbackRegistered = false;
        }
        if (currentNode != null) {
            try {
                Wearable.getMessageApi(this).removeListener(currentNode);
            } catch (Exception ignored) {
            }
        }
        super.onDestroy();
    }

    // ----- подключение к часам -----

    private final Runnable pollNodes = new Runnable() {
        @Override
        public void run() {
            try {
                Wearable.getNodeApi(BridgeService.this).getConnectedNodes()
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

    private void pollLater() {
        main.removeCallbacks(pollNodes);
        main.postDelayed(pollNodes, 3000);
    }

    private void onNodes(List<Node> nodes) {
        String id = (nodes == null || nodes.isEmpty()) ? null : nodes.get(0).id;
        if (id == null) {
            if (currentNode != null) {
                log("Часы отключились");
                currentNode = null;
            }
            setStatus("Часы не подключены. Жду...");
            pollLater();
            return;
        }
        if (id.equals(currentNode)) {
            pollLater();
            return;
        }
        currentNode = id;
        setStatus("Часы подключены: " + id);
        log("Подключено устройство: " + id);
        startListening();
        pollLater();
    }

    private void startListening() {
        try {
            Wearable.getMessageApi(this).removeListener(currentNode);
        } catch (Exception ignored) {
        }
        OnMessageReceivedListener listener = (nodeId, message) ->
                main.post(() -> onWatchMessage(new String(message, StandardCharsets.UTF_8)));
        Wearable.getMessageApi(this).addListener(currentNode, listener)
                .addOnSuccessListener(aVoid -> main.post(() -> {
                    log("Слушаю сообщения с часов");
                    drainOutbox();
                }))
                .addOnFailureListener(e -> main.post(() -> {
                    log("Не удалось подписаться: " + e.getMessage());
                    currentNode = null;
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
            handleQuery(text);
        } catch (Exception e) {
            log("Бад формат: " + raw);
        }
    }

    // ----- обработка запроса (всё в main-потоке) -----

    private void handleQuery(String text) {
        for (Pending p : queue) {
            if (p.text.equals(text)) return; // уже ждёт интернета
        }
        if (!inFlight.add(text)) return; // уже в работе (часы могли продублировать)
        process(new Pending(text));
    }

    private void process(Pending p) {
        if (apiKey().isEmpty()) {
            log("API-ключ не введён — открой приложение и введи ключ на главном экране");
            sendToWatch("error", "Нет API-ключа. Открой приложение на телефоне и введи его");
            inFlight.remove(p.text);
            return;
        }
        if (!isInternetAvailable()) {
            if (p.retries >= MAX_NET_RETRIES) {
                log("Интернета нет слишком долго, запрос отменён: " + p.text);
                sendToWatch("error", "На телефоне нет интернета");
                inFlight.remove(p.text);
                return;
            }
            p.retries++;
            queue.add(p);
            log("Нет интернета — запрос в очередь (попытка " + p.retries + ")");
            sendToWatch("status", "Нет интернета на телефоне. Отвечу позже");
            ensureNetworkWatch();
            return;
        }
        new Thread(() -> askAI(p), "ai-request").start();
    }

    private void askAI(Pending p) {
        PowerManager.WakeLock wl = null;
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qwenbridge:ai");
                wl.acquire(120000L);
            }

            JSONObject body = new JSONObject();
            body.put("model", MODEL);
            body.put("max_tokens", 200);
            body.put("temperature", 0.3);
            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", SYSTEM_PROMPT));
            messages.put(new JSONObject().put("role", "user").put("content", p.text));
            body.put("messages", messages);

            HttpURLConnection conn = (HttpURLConnection) new URL(API_URL).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + apiKey());
            conn.setDoOutput(true);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }

            int code = conn.getResponseCode();
            String resp = readAll(code < 400 ? conn.getInputStream() : conn.getErrorStream());
            if (code >= 400) {
                log("Groq HTTP " + code + ": " + shorten(resp));
                main.post(() -> {
                    sendToWatch("error", "Ошибка сервиса ИИ");
                    inFlight.remove(p.text);
                });
                return;
            }

            String answer = clean(new JSONObject(resp)
                    .getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content"));
            log("ИИ ← " + answer);
            main.post(() -> {
                sendToWatch("answer", answer);
                inFlight.remove(p.text);
            });
        } catch (final Exception e) {
            final boolean net = isInternetAvailable();
            log("Ошибка запроса к ИИ: " + e);
            main.post(() -> {
                if (net) {
                    sendToWatch("error", "Нет ответа от ИИ");
                    inFlight.remove(p.text);
                } else {
                    process(p); // сеть пропала — вернём в очередь
                }
            });
        } finally {
            if (wl != null && wl.isHeld()) wl.release();
        }
    }

    // ----- ожидание интернета -----

    private void ensureNetworkWatch() {
        if (Build.VERSION.SDK_INT >= 23 && !netCallbackRegistered) {
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                NetworkRequest req = new NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        .build();
                netCallback = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        main.post(BridgeService.this::tryFlushQueue);
                    }
                };
                cm.registerNetworkCallback(req, netCallback);
                netCallbackRegistered = true;
            } catch (Exception e) {
                log("Не удалось отслеживать сеть: " + e);
            }
        }
        if (!queuePolling) {
            queuePolling = true;
            main.postDelayed(this::pollQueue, QUEUE_POLL_MS);
        }
    }

    private void pollQueue() {
        if (!queue.isEmpty() && isInternetAvailable()) tryFlushQueue();
        if (!queue.isEmpty()) {
            main.postDelayed(this::pollQueue, QUEUE_POLL_MS);
        } else {
            queuePolling = false;
        }
    }

    private void tryFlushQueue() {
        while (!queue.isEmpty()) {
            Pending p = queue.peekFirst();
            if (!isInternetAvailable()) break;
            queue.pollFirst();
            process(p);
        }
    }

    private boolean isInternetAvailable() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        if (Build.VERSION.SDK_INT >= 23) {
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            return c != null
                    && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        }
        android.net.NetworkInfo info = cm.getActiveNetworkInfo();
        return info != null && info.isConnected();
    }

    /** Ключ читаем при каждом запросе — сохранённый на экране действует сразу. */
    private String apiKey() {
        return getSharedPreferences("bridge", MODE_PRIVATE).getString("api_key", "");
    }

    // ----- отправка на часы -----

    private void sendToWatch(String type, String text) {
        if (currentNode == null) {
            stash(type, text);
            return;
        }
        try {
            JSONObject reply = new JSONObject();
            reply.put("type", type);
            reply.put("text", text);
            byte[] bytes = reply.toString().getBytes(StandardCharsets.UTF_8);
            Wearable.getMessageApi(this).sendMessage(currentNode, bytes)
                    .addOnSuccessListener(aVoid -> main.post(() -> log("Отправлено на часы: " + type)))
                    .addOnFailureListener(e -> {
                        log("Не отправлено на часы: " + e.getMessage());
                        stash(type, text);
                    });
        } catch (Exception e) {
            stash(type, text);
        }
    }

    /** Ответ, который не удалось доставить — отправим при подключении часов. */
    private void stash(String type, String text) {
        main.post(() -> {
            if (outbox.size() >= OUTBOX_LIMIT) outbox.remove(0);
            outbox.add(new String[]{type, text});
            log("Часы не на связи — ответ сохранён, отправлю позже");
        });
    }

    private void drainOutbox() {
        if (outbox.isEmpty() || currentNode == null) return;
        List<String[]> copy = new ArrayList<>(outbox);
        outbox.clear();
        for (String[] m : copy) sendToWatch(m[0], m[1]);
    }

    // ----- уведомление и лог -----

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Мост часы ↔ ИИ",
                        NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle("Мост часы ↔ ИИ")
                .setContentText("Работает в фоне")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true);
        return b.build();
    }

    private static String clean(String s) {
        s = s.replaceAll("[*_`#>|~]", "");
        s = s.replaceAll("\\s+", " ").trim();
        if (s.length() > 400) s = s.substring(0, 400);
        return s;
    }

    private static String shorten(String s) {
        if (s == null) return "";
        s = s.replaceAll("\\s+", " ");
        return s.length() > 300 ? s.substring(0, 300) : s;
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
        lastStatus = s;
        UiListener l = ui;
        if (l != null) main.post(() -> l.onStatus(s));
    }

    private synchronized void log(String s) {
        String line = "[" + time.format(new Date()) + "] " + s;
        synchronized (logBuffer) {
            logBuffer.addLast(line);
            while (logBuffer.size() > 300) logBuffer.removeFirst();
        }
        UiListener l = ui;
        if (l != null) main.post(() -> l.onLog(line));
    }
}
