package com.application.watch.demo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.provider.Settings;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Постоянный мост часы ↔ ИИ. Живёт в foreground-сервисе, чтобы работать
 * при погашенном экране и закрытом приложении. Если интернета нет —
 * запрос копится в очередь и отправляется, когда сеть вернётся.
 */
public class BridgeService extends Service {

    // Base URL, модель и ключ не зашиты в APK — настраиваются на странице
    // настроек и хранятся в SharedPreferences ("bridge" → "base_url" /
    // "model" / "api_key"). Здесь только заводские значения по умолчанию.
    static final String DEFAULT_API_URL = "https://api.groq.com/openai/v1/chat/completions";
    static final String DEFAULT_MODEL = "qwen/qwen3.8-27b";
    private static final String SYSTEM_PROMPT =
            "Отвечай на русском языке (или на языке вопроса). На обычный вопрос отвечай кратко, "
            + "в одно-два предложения, без вступлений — только суть. Если прислали математический "
            + "пример, уравнение или задачу — сначала строка «Ответ:» и результат, а потом "
            + "решение как в школе: по действиям, каждое действие с новой строки, с нумерацией "
            + "1), 2), 3) и промежуточными вычислениями. Если задание творческое или объёмное "
            + "(сочинение, изложение, рассказ, эссе и подобное) — пиши полноценно и не ограничивай "
            + "себя по объёму, как требует задание. Пиши только обычным текстом: без markdown, "
            + "без звёздочек, решёток, подчёркиваний, кавычек-тильда, стрелок, эмодзи.";

    private static final String CHANNEL_ID = "bridge";
    private static final int NOTIF_ID = 1;
    private static final int MAX_NET_RETRIES = 5;
    private static final long QUEUE_POLL_MS = 10000L;
    private static final int OUTBOX_LIMIT = 10;

    // Канал уведомлений о проблемах подключения (Bluetooth / Notify For Xiaomi)
    private static final String ALERT_CHANNEL_ID = "alerts";
    private static final int ALERT_BT_ID = 2;
    private static final int ALERT_NOTIFY_ID = 3;
    /** Пакеты, которыми работает мост к часам (основной — Notify For Xiaomi). */
    private static final String[] NOTIFY_PKGS = {"com.mc.xiaomi1", "com.mc.xiaomi1.huawei"};
    /** Чтобы уведомления не заваливали шторку — не чаще раза в 10 минут. */
    private static final long ALERT_COOLDOWN_MS = 10 * 60 * 1000L;
    private static final Map<String, Long> alertTimes = new HashMap<>();

    public interface UiListener {
        void onLog(String line);

        void onStatus(String status);
    }

    /** Слушатель для ChatActivity: хранилище чатов изменилось (ответ ИИ, синхронизация). */
    public interface ChatsListener {
        void onChatsChanged();
    }

    private static final ArrayDeque<String> logBuffer = new ArrayDeque<>();
    private static volatile UiListener ui;
    private static volatile ChatsListener chatsListener;
    private static volatile String lastStatus = "";
    /** Экземпляр сервиса — нужен ChatActivity, чтобы отправить сообщение в ИИ. */
    private static volatile BridgeService sInstance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private String currentNode = null;
    private final Set<String> inFlight = new HashSet<>();
    private final ArrayDeque<Pending> queue = new ArrayDeque<>();
    private final List<String[]> outbox = new ArrayList<>();
    private boolean netCallbackRegistered = false;
    private boolean queuePolling = false;
    private ConnectivityManager.NetworkCallback netCallback;
    private int emptyPolls = 0;
    private Runnable relisten;
    /** Сколько ждём «оживления» пустого id, прежде чем перезапускать сервис Notify. */
    private static final long PLACEHOLDER_TIMEOUT_MS = 60000L;
    /** Максимум перезапусков соединения за жизнь сервиса. */
    private static final int MAX_REBINDS = 5;
    private long placeholderSince = 0L;
    private int rebindTries = 0;
    /** Доказательство живой связи: пришло сообщение с часов или ушёл ответ. */
    private volatile boolean everWorked = false;

    private static final class Pending {
        final String text;
        final JSONArray history; // предыдущие сообщения чата: [{role, text}, ...]
        final String chatId; // чат, в который попадёт вопрос и ответ ("" — старые часы)
        int retries = 0;

        Pending(String text, JSONArray history, String chatId) {
            this.text = text;
            this.history = history != null ? history : new JSONArray();
            this.chatId = chatId == null ? "" : chatId;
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
        sInstance = this;
        CrashGuard.install(this);
        createChannel();
        createAlertChannel();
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
        main.postDelayed(watchdog, 8000);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // после «Остановить и выйти» не даём системе поднять сервис снова
        if (getSharedPreferences("bridge", MODE_PRIVATE)
                .getBoolean("stopped_by_user", false)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        // снять уведомление из шторки — сервис остановлен
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(Service.STOP_FOREGROUND_REMOVE);
            else stopForeground(true);
        } catch (Exception ignored) {
        }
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
        if (sInstance == this) sInstance = null;
        super.onDestroy();
    }

    /** Слушатель изменений чатов для интерфейса (ChatActivity). */
    public static void setChatsListener(ChatsListener l) {
        chatsListener = l;
    }

    private void notifyChatsChanged() {
        ChatsListener l = chatsListener;
        if (l != null) main.post(l::onChatsChanged);
    }

    /**
     * Сообщение с экрана чата на телефоне: сохранить в хранилище (уже сделано
     * отправителем), отправить в ИИ с контекстом и уведомить часы.
     */
    public static void sendChatQuery(Context ctx, String text, String chatId) {
        BridgeService s = sInstance;
        if (s == null) return;
        JSONArray history = PhoneChats.history(ctx, chatId);
        // на часы ничего не высылаем: чаты с телефона появляются там только
        // по кнопке обновления (sync-request)
        s.handleQuery(text, history, chatId);
    }

    /** Часы запросили синхронизацию: выгружаем все чаты по одному с паузами. */
    private void sendAllChatsToWatch() {
        JSONArray chats = PhoneChats.load(this);
        long delay = 300;
        for (int i = 0; i < chats.length(); i++) {
            final JSONObject c = chats.optJSONObject(i);
            if (c == null) continue;
            main.postDelayed(() -> {
                if (currentNode != null) sendChatUpdate(c);
            }, delay);
            delay += 400;
        }
        log("Часы запросили синхронизацию — отправляю чаты: " + chats.length());
    }

    /** Обновление одного чата на часы: последние 10 сообщений, текст подрезан. */
    private void sendChatUpdate(JSONObject chat) {
        try {
            JSONObject slim = new JSONObject();
            slim.put("id", chat.optString("id"));
            slim.put("title", chat.optString("title", ""));
            JSONArray msgs = chat.optJSONArray("messages");
            JSONArray out = new JSONArray();
            int from = Math.max(0, (msgs == null ? 0 : msgs.length()) - 10);
            for (int i = from; msgs != null && i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                JSONObject c = new JSONObject();
                c.put("role", m.optString("role", "user"));
                String t = m.optString("text", "");
                c.put("text", t.length() > 2000 ? t.substring(0, 2000) : t);
                out.put(c);
            }
            slim.put("messages", out);
            if (currentNode == null) return; // синхронизируются при подключении через sync-request
            JSONObject payload = new JSONObject();
            payload.put("type", "chat-update");
            payload.put("chat", slim);
            Wearable.getMessageApi(this).sendMessage(currentNode,
                    payload.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable e) {
            log("Не удалось отправить обновление чата: " + e);
        }
    }

    // ----- подключение к часам -----

    private final Runnable pollNodes = new Runnable() {
        @Override
        public void run() {
            // Throwable, а не Exception: без запущенного Notify For Xiaomi / Mi Fitness
            // SDK может бросить что угодно прямо в этот поток — падать нельзя
            try {
                Wearable.getNodeApi(BridgeService.this).getConnectedNodes()
                        .addOnSuccessListener(nodes -> main.post(() -> onNodes(nodes)))
                        .addOnFailureListener(e -> main.post(() -> {
                            setStatus("Нет связи с сервисом часов");
                            diagnoseWatchLink();
                            pollLater();
                        }));
            } catch (Throwable e) {
                setStatus("Сервис часов не отвечает");
                diagnoseWatchLink();
                pollLater();
            }
        }
    };

    /**
     * Сторож: если задача опроса зависла (сервис Notify упал/перезапустился
     * посреди binder-вызова) или поток-исполнитель умер — принудительно
     * запускаем новый опрос, чтобы статус всегда оживал сам.
     */
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            try {
                main.removeCallbacks(pollNodes);
                main.post(pollNodes);
            } catch (Throwable ignored) {
            }
            main.postDelayed(this, 8000);
        }
    };

    private void pollLater() {
        main.removeCallbacks(pollNodes);
        main.postDelayed(pollNodes, 3000);
    }

    // ----- диагностика подключения: вместо падения — уведомление -----

    /** Часы найти не удалось — разбираемся, что именно не так, и сообщаем уведомлением. */
    private void diagnoseWatchLink() {
        if (!isBluetoothEnabled()) {
            setStatus("Bluetooth выключен — включите его, чтобы подключить часы");
            showAlert(ALERT_BT_ID, "Bluetooth выключен",
                    "Включите Bluetooth — без него часы не подключатся",
                    pendingFor(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
            return;
        }
        if (!isNotifyInstalled()) {
            setStatus("Notify For Xiaomi не установлен");
            showAlert(ALERT_NOTIFY_ID, "Notify For Xiaomi не найден",
                    "Установите Notify For Xiaomi — он связывает телефон с часами. "
                            + "Или подключите часы в Mi Fitness",
                    pendingFor(new Intent(this, MainActivity.class)));
            return;
        }
        setStatus("Часы не подключены. Откройте Notify For Xiaomi и подключите часы");
        showAlert(ALERT_NOTIFY_ID, "Часы не подключены",
                "Откройте Notify For Xiaomi и подключите часы. "
                        + "Если не помогает — проверьте, что Bluetooth включён",
                pendingFor(openNotifyIntent()));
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

    private boolean isNotifyInstalled() {
        try {
            PackageManager pm = getPackageManager();
            for (String pkg : NOTIFY_PKGS) {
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

    private PendingIntent pendingFor(Intent intent) {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        try {
            return PendingIntent.getActivity(this, 0, intent, flags);
        } catch (Throwable e) {
            return null;
        }
    }

    private Intent openNotifyIntent() {
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage(NOTIFY_PKGS[0]);
            if (i != null) return i;
        } catch (Throwable ignored) {
        }
        return new Intent(this, MainActivity.class);
    }

    private void createAlertChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(ALERT_CHANNEL_ID,
                        "Проблемы подключения", NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription("Сообщает, если часы не подключены");
                nm.createNotificationChannel(ch);
            }
        }
    }

    private void showAlert(int notifId, String title, String text, PendingIntent pi) {
        // пока пользователь смотрит на экран приложения, причина и так видна
        // в статусе на главном экране — уведомление не нужно
        if (ui != null) {
            log("Проблема: " + title);
            return;
        }
        // уведомление не чаще раза в ALERT_COOLDOWN_MS на каждый тип проблемы
        String key = String.valueOf(notifId);
        long now = System.currentTimeMillis();
        synchronized (alertTimes) {
            Long last = alertTimes.get(key);
            if (last != null && now - last < ALERT_COOLDOWN_MS) return;
            alertTimes.put(key, now);
        }
        try {
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, ALERT_CHANNEL_ID)
                    : new Notification.Builder(this);
            b.setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setAutoCancel(true);
            if (pi != null) b.setContentIntent(pi);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(notifId, b.build());
            log("Проблема: " + title);
        } catch (Throwable e) {
            // нет разрешения на уведомления или ещё что-то — в шторку не попадёт,
            // но статус и лог покажут причину на главном экране
            log("Не удалось показать уведомление: " + e);
        }
    }

    private void onNodes(List<Node> nodes) {
        String id = (nodes == null || nodes.isEmpty() || nodes.get(0).id == null)
                ? null : nodes.get(0).id;
        if (id == null) {
            if (currentNode != null) {
                log("Часы отключились");
                currentNode = null;
            }
            cancelRelisten();
            // даём пару секунд на соединение, прежде чем пугать уведомлением
            emptyPolls++;
            if (emptyPolls >= 2) diagnoseWatchLink();
            else setStatus("Часы не подключены. Жду...");
            pollLater();
            return;
        }
        emptyPolls = 0;
        boolean sameNode = id.equals(currentNode);
        currentNode = id;
        if (!sameNode) {
            // id может быть пустым — это нормальный режим этой версии Notify
            setStatus("Часы подключены");
            log("Подключено устройство: " + (id.trim().isEmpty() ? "часы" : id));
            startListening();
            // Notify мог только что подняться и ещё не соединиться с часами —
            // переподписываемся через 30 секунд, когда он точно готов
            scheduleRelisten();
        }
        // пустой id после холодного старта Notify может означать, что его сервис
        // не соединился с часами. Перезапускаем соединение — но только пока связь
        // не доказана работающими сообщениями
        if (id.trim().isEmpty() && !everWorked) {
            long now = System.currentTimeMillis();
            if (placeholderSince == 0) {
                placeholderSince = now;
            } else if (now - placeholderSince >= PLACEHOLDER_TIMEOUT_MS) {
                placeholderSince = now;
                if (rebindTries < MAX_REBINDS) {
                    rebindTries++;
                    log("Проверяю канал с часами (" + rebindTries + "/" + MAX_REBINDS
                            + ") — перезапускаю соединение с Notify");
                    rebindClient();
                }
            }
        } else if (!id.trim().isEmpty()) {
            placeholderSince = 0;
        }
        pollLater();
    }

    /**
     * Полный перезапуск соединения с сервисом Notify: отвязываемся, сбрасываем
     * внутренний клиент SDK — при следующем обращении сервис Notify пересоздастся
     * с чистого листа и соединяется с часами.
     */
    private void rebindClient() {
        try {
            com.xiaomi.xms.wearable.d client = com.xiaomi.xms.wearable.d.b;
            if (client != null) {
                try {
                    client.c.unbindService(client.i);
                } catch (Throwable ignored) {
                }
            }
            com.xiaomi.xms.wearable.d.b = null;
            // свежий сервис не помнит нашу подписку — восстанавливаем её
            main.post(() -> {
                if (currentNode != null) startListening();
                main.removeCallbacks(pollNodes);
                main.post(pollNodes);
            });
        } catch (Throwable e) {
            log("Не удалось перезапустить соединение: " + e);
        }
    }

    /** Повторная подписка на сообщения через 30 секунд после подключения. */
    private void scheduleRelisten() {
        cancelRelisten();
        relisten = () -> {
            relisten = null;
            if (currentNode == null) return;
            log("Переподписываюсь на сообщения (30 сек после подключения)");
            startListening();
        };
        main.postDelayed(relisten, 30000);
    }

    private void cancelRelisten() {
        if (relisten != null) {
            main.removeCallbacks(relisten);
            relisten = null;
        }
    }

    private void startListening() {
        try {
            final String node = currentNode;
            OnMessageReceivedListener listener = (nodeId, message) ->
                    main.post(() -> onWatchMessage(new String(message, StandardCharsets.UTF_8)));
            // сначала ДОЖИДАЕМСЯ завершения снятия старой подписки и только потом
            // регистрируем заново: если послать remove и add одновременно, они
            // приходят в обратном порядке ("you have registered"), и слушатель
            // удаляется без повторной регистрации — сообщения перестают доходить
            Wearable.getMessageApi(this).removeListener(node)
                    .addOnSuccessListener(aVoid -> main.post(() -> registerListener(node, listener)))
                    .addOnFailureListener(e -> main.post(() -> registerListener(node, listener)));
        } catch (Throwable e) {
            // сервис часов мог умереть прямо между вызовами
            log("Ошибка подписки на часы: " + e);
            currentNode = null;
        }
    }

    private void registerListener(String node, OnMessageReceivedListener listener) {
        if (node == null || !node.equals(currentNode)) return; // часы отключились/сменились
        try {
            Wearable.getMessageApi(this).addListener(node, listener)
                    .addOnSuccessListener(aVoid -> main.post(() -> {
                        log("Слушаю сообщения с часов");
                        drainOutbox();
                        requestSyncFromWatch();
                    }))
                    .addOnFailureListener(e -> main.post(() -> {
                        String msg = String.valueOf(e.getMessage());
                        if (msg.contains("registered")) {
                            // слушатель и так стоит — это не ошибка
                            log("Слушатель уже зарегистрирован — продолжаю");
                            drainOutbox();
                            requestSyncFromWatch();
                            return;
                        }
                        log("Не удалось подписаться: " + e.getMessage());
                        currentNode = null;
                    }));
        } catch (Throwable e) {
            log("Ошибка подписки на часы: " + e);
            currentNode = null;
        }
    }

    private void onWatchMessage(String raw) {
        everWorked = true; // сообщение дошло — канал с часами точно живой
        log("Часы → " + raw);
        try {
            JSONObject obj = new JSONObject(raw);
            // канал может обернуть объект в поле data — достаём вложенный JSON
            if (!obj.has("type") && obj.opt("data") != null) {
                Object inner = obj.opt("data");
                obj = inner instanceof JSONObject ? (JSONObject) inner : new JSONObject(String.valueOf(inner));
            }
            // часы прислали обновление чата (вопрос с клавиатуры, ответ) — мержим
            if ("chat-update".equals(obj.optString("type"))) {
                JSONObject chat = obj.optJSONObject("chat");
                if (chat != null) {
                    PhoneChats.mergeChat(this, chat, this::notifyChatsChanged);
                }
                return;
            }
            // часы проснулись и просят выгрузить им состояние чатов с телефона
            if ("sync-request".equals(obj.optString("type"))) {
                sendAllChatsToWatch();
                return;
            }
            // чат удалён на часах — убираем и у себя, чтобы sync не вернул его
            if ("chat-delete".equals(obj.optString("type"))) {
                PhoneChats.deleteChat(this, obj.optString("id"), this::notifyChatsChanged);
                return;
            }
            if (!"query".equals(obj.optString("type"))) return;
            String text = obj.optString("text", "");
            if (text.isEmpty()) return;
            handleQuery(text, obj.optJSONArray("history"), obj.optString("chatId", ""));
        } catch (Exception e) {
            log("Бад формат: " + raw);
        }
    }

    // ----- обработка запроса (всё в main-потоке) -----

    private void handleQuery(String text, JSONArray history, String chatId) {
        for (Pending p : queue) {
            if (p.text.equals(text)) return; // уже ждёт интернета
        }
        if (!inFlight.add(text)) return; // уже в работе (часы могли продублировать)
        process(new Pending(text, history, chatId));
    }

    private void process(Pending p) {
        if (apiKey().isEmpty()) {
            log("API-ключ не введён — открой приложение и введи ключ в настройках");
            sendToWatch("error", "Нет API-ключа. Открой приложение на телефоне и введи его в настройках");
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
            body.put("model", model());
            body.put("max_tokens", 2000);
            body.put("temperature", 0.3);
            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", SYSTEM_PROMPT));
            // контекст чата: прошлые сообщения пользователя и нейросети.
            // каждое подрезаем, максимум 20 штук, чтобы запрос не разбухал
            final int MAX_CTX = 20;
            final int MAX_CTX_LEN = 2000;
            int from = Math.max(0, p.history.length() - MAX_CTX);
            for (int i = from; i < p.history.length(); i++) {
                JSONObject m = p.history.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", "user");
                if (!role.equals("user") && !role.equals("assistant")) continue;
                String content = m.optString("text", "");
                if (content.isEmpty()) continue;
                if (content.length() > MAX_CTX_LEN) content = content.substring(0, MAX_CTX_LEN);
                messages.put(new JSONObject().put("role", role).put("content", content));
            }
            messages.put(new JSONObject().put("role", "user").put("content", p.text));
            body.put("messages", messages);

            HttpURLConnection conn = (HttpURLConnection) new URL(apiUrl()).openConnection();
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
                    sendToWatch("error", httpHint(code));
                    inFlight.remove(p.text);
                });
                return;
            }

            String answer = clean(new JSONObject(resp)
                    .getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content"));
            log("ИИ ← " + answer);
            main.post(() -> {
                sendAnswer(p.chatId, answer);
                inFlight.remove(p.text);
                // ответ попадает в хранилище телефона; на часы идёт только
                // сам ответ — часы дописывают его в свой чат, если запрос
                // был с часов, иначе чат появляется там по кнопке обновления
                if (!p.chatId.isEmpty()) {
                    PhoneChats.appendMessage(this, p.chatId, "assistant", answer);
                    notifyChatsChanged();
                }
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

    /** Подсказка на часы в зависимости от кода ответа сервиса ИИ. */
    private static String httpHint(int code) {
        switch (code) {
            case 401:
                return "Неверный API-ключ. Открой приложение на телефоне и проверь его в настройках";
            case 429:
                return "Сервис ИИ перегружен. Подожди немного и попробуй снова";
            case 402:
                return "Закончился лимит сервиса ИИ. Проверь аккаунт на телефоне";
            default:
                // 403 Forbidden у Groq — это гео-блокировка (не работает без VPN),
                // и прочие ошибки сервера — все лечатся включением VPN
                return "Ошибка сервиса ИИ. Включи VPN на телефоне и попробуй снова";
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

    /** Ключ читаем при каждом запросе — сохранённый в настройках действует сразу. */
    private String apiKey() {
        return getSharedPreferences("bridge", MODE_PRIVATE).getString("api_key", "");
    }

    /** Адрес API читаем при каждом запросе; пустое значение — заводской по умолчанию. */
    private String apiUrl() {
        String url = getSharedPreferences("bridge", MODE_PRIVATE).getString("base_url", "");
        return url.isEmpty() ? DEFAULT_API_URL : url;
    }

    /** Модель читаем при каждом запросе; пустое значение — заводская по умолчанию. */
    private String model() {
        String model = getSharedPreferences("bridge", MODE_PRIVATE).getString("model", "");
        return model.isEmpty() ? DEFAULT_MODEL : model;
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
                    .addOnSuccessListener(aVoid -> main.post(() -> {
                        everWorked = true; // ответ ушёл — канал с часами живой
                        log("Отправлено на часы: " + type);
                    }))
                    .addOnFailureListener(e -> {
                        log("Не отправлено на часы: " + e.getMessage());
                        stash(type, text);
                    });
        } catch (Throwable e) {
            stash(type, text);
        }
    }

    /** Ответ ИИ на часы: с chatId, чтобы часы положили его в свой чат. */
    private void sendAnswer(String chatId, String text) {
        if (currentNode == null) {
            stash("answer", text);
            return;
        }
        try {
            JSONObject reply = new JSONObject();
            reply.put("type", "answer");
            reply.put("text", text);
            if (chatId != null && !chatId.isEmpty()) reply.put("chatId", chatId);
            byte[] bytes = reply.toString().getBytes(StandardCharsets.UTF_8);
            Wearable.getMessageApi(this).sendMessage(currentNode, bytes)
                    .addOnSuccessListener(aVoid -> main.post(() -> {
                        everWorked = true;
                        log("Отправлено на часы: answer");
                    }))
                    .addOnFailureListener(e -> stash("answer", text));
        } catch (Throwable e) {
            stash("answer", text);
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

    /** Попросить часы выгрузить чаты: телефон подтянет их состояние. */
    private void requestSyncFromWatch() {
        if (currentNode == null) return;
        try {
            JSONObject req = new JSONObject();
            req.put("type", "sync-request");
            Wearable.getMessageApi(this).sendMessage(currentNode,
                    req.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable e) {
            log("Не удалось запросить синхронизацию: " + e);
        }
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
        s = s.replace("\r", "");
        // пробелы схлопываем, но переносы строк сохраняем — решение по действиям многострочное
        s = s.replaceAll("[ \\t]+", " ");
        s = s.replaceAll(" ?\n ?", "\n");
        s = s.trim();
        if (s.length() > 4000) s = s.substring(0, 4000);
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
