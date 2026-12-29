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
import android.content.SharedPreferences;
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
import com.xiaomi.xms.wearable.auth.Permission;
import com.xiaomi.xms.wearable.message.OnMessageReceivedListener;
import com.xiaomi.xms.wearable.node.Node;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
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
    static final String DEFAULT_API_URL = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
    static final String DEFAULT_MODEL = "gemini-3.5-flash-lite";
    static final String[] THINKING_LEVELS = {"default", "low", "medium", "high"};

    static int thinkingLevelIndex(Context ctx) {
        String level = ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE)
                .getString("thinking_level", "default");
        for (int i = 0; i < THINKING_LEVELS.length; i++) {
            if (THINKING_LEVELS[i].equals(level)) return i;
        }
        return 0;
    }

    /** OpenAI-compatible API, including Gemini: reasoning_effort controls thinking.
     * Default omits the parameter. Explicit levels need room for thought tokens
     * as well as the answer (Gemini maps high to a budget of up to 24576).
     */
    static void applyThinkingLevel(Context ctx, JSONObject body) throws org.json.JSONException {
        int index = thinkingLevelIndex(ctx);
        if (index == 0) return;
        body.put("reasoning_effort", THINKING_LEVELS[index]);
        int[] tokenLimits = {0, 4096, 12288, 32768};
        body.put("max_tokens", Math.max(body.optInt("max_tokens"), tokenLimits[index]));
    }

    private static final String PROMPT_RU =
            "Отвечай на русском языке (или на языке вопроса). Ответы читают на крошечном экране "
            + "часов — отвечай максимально коротко и по делу, без вступлений, воды и повторов "
            + "вопроса. На обычный вопрос — одно короткое предложение, максимум два; списки и "
            + "перечисления — только если спросили. Если прислали математический пример, "
            + "уравнение или задачу — сначала строка «Ответ:» и результат, затем решение как "
            + "в школе: только действия с вычислениями, нумерация 1), 2), 3), без словесных "
            + "пояснений. Если задана задача по физике — коротко, как в тетради: строка "
            + "«Дано:» — по одной величине в строке, строка «Найти:», строка «СИ:» (если "
            + "переводить нечего — «без перевода»), строка «Решение:» — формула, подстановка "
            + "чисел, результат, без словесных пояснений, и строка «Ответ:» с единицами "
            + "измерения. Умножение в вычислениях — звёздочкой *. Корень пиши знаком √: если "
            + "под корнем короткое число или одна переменная — просто √49 или √x; если под "
            + "корнем длинное выражение — знак корня и выражение в скобках, например "
            + "√(x + 1). Другие спецзнаки на экране часов не отображаются — заменяй: "
            + "≈ на ~, ≤ на <=, ≥ на >=, ≠ на <>, × и · на *, ÷ на /, π на «пи», "
            + "° на «град». Если задание творческое или объёмное (сочинение, изложение, "
            + "рассказ, эссе) — пиши полноценно, как требует задание. Пиши только обычным "
            + "текстом: без markdown, звёздочек-выделений, решёток, подчёркиваний, кавычек, "
            + "стрелок, эмодзи.";
    private static final String PROMPT_EN =
            "Answer in English (or in the language of the question). The answers are read on a "
            + "tiny watch screen — keep them as short and to the point as possible: no "
            + "introductions, filler or repeating the question. For a regular question — one "
            + "short sentence, two at most; lists and enumerations only if asked. If given a "
            + "math example, equation or problem — first a line «Answer:» with the result, "
            + "then the solution like at school: only steps with arithmetic, numbered 1), 2), "
            + "3), no verbal explanations. For a physics problem — short, as in a notebook: a "
            + "«Given:» line with one quantity per line, a «Find:» line, a «SI:» line (if "
            + "nothing to convert — «no conversion»), a «Solution:» line — formula, "
            + "substitution of numbers, result, no verbal explanations, and an «Answer:» line "
            + "with units. Use * for multiplication. Write the square root as √: for a short "
            + "number or a single variable under it — simply √49 or √x; for a longer "
            + "expression — the root sign and the expression in brackets, e.g. √(x + 1). "
            + "Other special characters do not render on a watch screen — replace: ≈ with ~, "
            + "≤ with <=, ≥ with >=, ≠ with <>, × and · with *, ÷ with /, π with «pi», "
            + "° with «deg». For a creative or lengthy task (essay, story, composition) — "
            + "write it in full as the task requires. Use plain text only: no markdown, "
            + "asterisks, hashes, underscores, quotes, arrows or emoji.";
    /** Заводской системный промпт по выбранному языку ("lang": ru/en). */
    static String defaultSystemPrompt(Context ctx) {
        return "en".equals(L10n.lang(ctx)) ? PROMPT_EN : PROMPT_RU;
    }

    /** Стандартный промпт мог быть записан в prefs предыдущей версией приложения. */
    static boolean isBuiltInSystemPrompt(String prompt) {
        if (prompt == null) return true;
        String value = prompt.trim();
        return value.isEmpty() || PROMPT_RU.equals(value) || PROMPT_EN.equals(value);
    }

    /** Настраиваемый промпт; пустое значение возвращает заводской вариант. */
    private String systemPrompt() {
        String custom = getSharedPreferences("bridge", MODE_PRIVATE)
                .getString("system_prompt", "");
        return isBuiltInSystemPrompt(custom)
                ? defaultSystemPrompt(this) : custom.trim();
    }

    private static final String CHANNEL_ID = "bridge";
    private static final int NOTIF_ID = 1;
    private static final int MAX_NET_RETRIES = 5;
    private static final long QUEUE_POLL_MS = 10000L;
    private static final int OUTBOX_LIMIT = 10;

    // Канал уведомлений о проблемах подключения (Bluetooth / Mi Fitness)
    private static final String ALERT_CHANNEL_ID = "alerts";
    private static final int ALERT_BT_ID = 2;
    private static final int ALERT_NOTIFY_ID = 3;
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

    /** Строки на выбранном в настройках языке (см. L10n). */
    private String str(int id) {
        return L10n.str(this, id);
    }

    private String fmtStr(int id, Object... args) {
        return L10n.fmt(this, id, args);
    }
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

    /** Слушатель для ChatActivity: ошибка запроса — показать её в открытом чате. */
    public interface ErrorListener {
        void onError(String chatId, String message);
    }

    private static final ArrayDeque<String> logBuffer = new ArrayDeque<>();
    private static volatile UiListener ui;
    private static volatile ChatsListener chatsListener;
    private static volatile ErrorListener errorListener;
    private static volatile String lastStatus = "";
    /** Экземпляр сервиса — нужен ChatActivity, чтобы отправить сообщение в ИИ. */
    private static volatile BridgeService sInstance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private String currentNode = null;
    private final Set<String> inFlight = new HashSet<>();
    private final ArrayDeque<Pending> queue = new ArrayDeque<>();
    private final List<Stashed> outbox = new ArrayList<>();
    private boolean netCallbackRegistered = false;
    private boolean queuePolling = false;
    private ConnectivityManager.NetworkCallback netCallback;
    private int emptyPolls = 0;
    private Runnable relisten;
    private String lastSdkInfo = "";
    /** Сколько ждём «оживления» пустого id, прежде чем перезапускать сервис Mi Fitness. */
    private static final long PLACEHOLDER_TIMEOUT_MS = 60000L;
    /** Максимум перезапусков соединения за жизнь сервиса. */
    private static final int MAX_REBINDS = 5;
    private long placeholderSince = 0L;
    private int rebindTries = 0;
    /** Доказательство живой связи: пришло сообщение с часов или ушёл ответ. */
    private volatile boolean everWorked = false;

    private static final class Pending {
        final String text;
        final JSONArray imgs; // фото в запросе: массив путей или null
        final long ts; // время создания вопроса; повтор с часов несёт тот же ts
        final JSONArray history; // предыдущие сообщения чата: [{role, text}, ...]
        final String chatId; // чат, в который попадёт вопрос и ответ ("" — старые часы)
        int retries = 0;

        Pending(String text, JSONArray imgs, long ts, JSONArray history, String chatId) {
            this.text = text;
            this.imgs = imgs;
            this.ts = ts;
            this.history = history != null ? history : new JSONArray();
            this.chatId = chatId == null ? "" : chatId;
        }

        /** Ключ защиты от дублей: текст + ts + первое фото. Повтор с часов — тот же ts,
         * а два одинаковых сообщения, отправленных в разное время, различаются. */
        String key() {
            return text + "|" + ts + "|"
                    + (imgs == null || imgs.length() == 0 ? "" : imgs.optString(0, ""));
        }

        JSONObject toJson() throws org.json.JSONException {
            JSONObject out = new JSONObject();
            out.put("text", text);
            out.put("ts", ts);
            out.put("chatId", chatId);
            out.put("history", history);
            if (imgs != null) out.put("imgs", imgs);
            out.put("retries", retries);
            return out;
        }

        static Pending fromJson(JSONObject input) {
            Pending p = new Pending(input.optString("text", ""),
                    input.optJSONArray("imgs"), input.optLong("ts", 0),
                    input.optJSONArray("history"), input.optString("chatId", ""));
            p.retries = Math.max(0, input.optInt("retries", 0));
            return p;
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

    /** Полная очистка журнала: после «Остановить и выйти» консоль должна быть новой,
     * а не показывать сообщения прошлой сессии со старыми метками времени. */
    public static void clearLog() {
        synchronized (logBuffer) {
            logBuffer.clear();
        }
        lastStatus = "";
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
        log(str(R.string.log_started));
        log(str(R.string.log_tip_autostart));
        // фото-файлы, оставшиеся от удалённых чатов и обрезанной истории
        new Thread(() -> PhoneChats.cleanupImages(this), "img-cleanup").start();
        restoreQueue();
        restoreOutbox();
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
        // отвязать клиент SDK от Mi Fitness: после остановки не должен
        // оставаться «полуживой» клиент, привязанный к мёртвому контексту
        try {
            com.xiaomi.xms.wearable.d client = com.xiaomi.xms.wearable.d.b;
            if (client != null) {
                try {
                    client.c.unbindService(client.i);
                } catch (Throwable ignored) {
                }
            }
            com.xiaomi.xms.wearable.d.b = null;
        } catch (Throwable ignored) {
        }
        if (sInstance == this) sInstance = null;
        super.onDestroy();
    }

    /** Слушатель изменений чатов для интерфейса (ChatActivity). */
    public static void setChatsListener(ChatsListener l) {
        chatsListener = l;
    }

    /** Слушатель ошибок запроса для интерфейса (ChatActivity). */
    public static void setErrorListener(ErrorListener l) {
        errorListener = l;
    }

    /** Смена моста в настройках: SDK перепривязывается к выбранному приложению. */
    public static void onBridgeSettingChanged(Context ctx) {
        BridgeService s = sInstance;
        if (s == null) return;
        s.main.post(() -> {
            s.currentNode = null;
            s.rebindClient();
        });
    }

    /** Ошибка запроса — показать в чате телефона (в хранилище не пишется). */
    private void notifyPhoneError(String chatId, String message) {
        ErrorListener l = errorListener;
        if (l != null) main.post(() -> l.onError(chatId, message));
    }

    private void notifyChatsChanged() {
        ChatsListener l = chatsListener;
        if (l != null) main.post(l::onChatsChanged);
    }

    /** Фото прилагаются к запросу: imgs — массив путей (одно или больше) или null. */
    public static void sendChatQuery(Context ctx, String text, String chatId, List<String> imgs, long ts) {
        BridgeService s = sInstance;
        if (s == null) return;
        JSONArray history = PhoneChats.history(ctx, chatId);
        // на часы ничего не высылаем: чаты с телефона появляются там только
        // по кнопке обновления (sync-request)
        s.handleQuery(text, imgs == null || imgs.isEmpty() ? null : new JSONArray(imgs),
                ts, history, chatId);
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
        // удаления, случившиеся пока часы были закрыты: аддитивный синк сам
        // лишний чат не уберёт — шлём tombstones тем же потоком
        for (final String id : PhoneChats.deletedIds(this)) {
            main.postDelayed(() -> sendChatDeleted(id), delay);
            delay += 400;
        }
        log(fmtStr(R.string.log_watch_requested_sync, chats.length()));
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
                // ts едет и в синке: без него дедуп одинаковых сообщений
                // («Да», «Да») на часах работает вполсилы
                long ts = m.optLong("ts", 0);
                if (ts > 0) c.put("ts", ts);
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
            log(fmtStr(R.string.log_chat_update_failed, e));
        }
    }

    // ----- подключение к часам -----

    private final Runnable pollNodes = new Runnable() {
        @Override
        public void run() {
            // диагностика выбора моста: в журнал только при изменении
            try {
                com.xiaomi.xms.wearable.d sdk = com.xiaomi.xms.wearable.d.b;
                String info = sdk == null ? str(R.string.log_sdk_none)
                        : fmtStr(R.string.log_sdk_info, sdk.chosenPkg, sdk.bindOk);
                if (!info.equals(lastSdkInfo)) {
                    lastSdkInfo = info;
                    log(info);
                }
            } catch (Throwable ignored) {
            }
            // Throwable, а не Exception: без запущенного Mi Fitness
            // SDK может бросить что угодно прямо в этот поток — падать нельзя
            try {
                Wearable.getNodeApi(BridgeService.this).getConnectedNodes()
                        .addOnSuccessListener(nodes -> main.post(() -> onNodes(nodes)))
                        .addOnFailureListener(e -> main.post(() -> {
                            setStatus(str(R.string.status_no_service));
                            log(fmtStr(R.string.log_nodes_denied, e));
                            diagnoseWatchLink();
                            pollLater();
                        }));
            } catch (Throwable e) {
                // исключение опроса — в журнал: по нему видна точная причина
                log(fmtStr(R.string.log_poll_error, e));
                setStatus(str(R.string.status_service_no_answer));
                diagnoseWatchLink();
                pollLater();
            }
        }
    };

    /**
     * Сторож: если задача опроса зависла (сервис Mi Fitness упал/перезапустился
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
            setStatus(str(R.string.status_bt_off));
            showAlert(ALERT_BT_ID, str(R.string.alert_bt_title),
                    str(R.string.alert_bt_text),
                    pendingFor(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
            return;
        }
        if (!isBridgeInstalled()) {
            String name = bridgeName(this);
            setStatus(fmtStr(R.string.status_bridge_not_installed_fmt, name));
            showAlert(ALERT_NOTIFY_ID, fmtStr(R.string.alert_not_found_title, name),
                    fmtStr(R.string.alert_install_text, name),
                    pendingFor(new Intent(this, MainActivity.class)));
            return;
        }
        String name = bridgeName(this);
        setStatus(fmtStr(R.string.status_not_connected_open_fmt, name));
        showAlert(ALERT_NOTIFY_ID, str(R.string.status_not_connected),
                fmtStr(R.string.alert_not_connected_text, name),
                pendingFor(openBridgeIntent()));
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

    private PendingIntent pendingFor(Intent intent) {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        try {
            return PendingIntent.getActivity(this, 0, intent, flags);
        } catch (Throwable e) {
            return null;
        }
    }

    private Intent openBridgeIntent() {
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage(bridgePkgs(this)[0]);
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
                        str(R.string.ch_alerts), NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription(str(R.string.ch_alerts_desc));
                nm.createNotificationChannel(ch);
            }
        }
    }

    private void showAlert(int notifId, String title, String text, PendingIntent pi) {
        // пока пользователь смотрит на экран приложения, причина и так видна
        // в статусе на главном экране — уведомление не нужно
        if (ui != null) {
            log(fmtStr(R.string.log_problem, title));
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
            log(fmtStr(R.string.log_problem, title));
        } catch (Throwable e) {
            // нет разрешения на уведомления или ещё что-то — в шторку не попадёт,
            // но статус и лог покажут причину на главном экране
            log(fmtStr(R.string.log_show_notif_failed, e));
        }
    }

    private void onNodes(List<Node> nodes) {
        String id = (nodes == null || nodes.isEmpty() || nodes.get(0).id == null)
                ? null : nodes.get(0).id;
        if (id == null) {
            if (currentNode != null) {
                log(str(R.string.log_watch_disconnected));
                currentNode = null;
            }
            cancelRelisten();
            // даём пару секунд на соединение, прежде чем пугать уведомлением
            emptyPolls++;
            if (emptyPolls >= 2) diagnoseWatchLink();
            else setStatus(str(R.string.status_not_connected_wait));
            pollLater();
            return;
        }
        emptyPolls = 0;
        boolean sameNode = id.equals(currentNode);
        currentNode = id;
        if (!sameNode) {
            // id может быть пустым — это нормальный режим этой версии Mi Fitness
            setStatus(str(R.string.status_connected));
            log(fmtStr(R.string.log_connected_device,
                    id.trim().isEmpty() ? str(R.string.watch_word) : id));
            startListening();
            // Mi Fitness мог только что подняться и ещё не соединиться с часами —
            // переподписываемся через 30 секунд, когда он точно готов
            scheduleRelisten();
        }
        // пустой id после холодного старта Mi Fitness может означать, что его сервис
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
                    log(fmtStr(R.string.log_channel_check, rebindTries, MAX_REBINDS));
                    rebindClient();
                }
            }
        } else if (!id.trim().isEmpty()) {
            placeholderSince = 0;
        }
        pollLater();
    }

    /**
     * Полный перезапуск соединения с сервисом Mi Fitness: отвязываемся, сбрасываем
     * внутренний клиент SDK — при следующем обращении сервис Mi Fitness пересоздастся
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
            log(fmtStr(R.string.log_rebind_failed, e));
        }
    }

    /** Повторная подписка на сообщения через 30 секунд после подключения. */
    private void scheduleRelisten() {
        cancelRelisten();
        relisten = () -> {
            relisten = null;
            if (currentNode == null) return;
            log(str(R.string.log_relisten));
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
            log(fmtStr(R.string.log_subscribe_error, e));
            currentNode = null;
        }
    }

    private void registerListener(String node, OnMessageReceivedListener listener) {
        if (node == null || !node.equals(currentNode)) return; // часы отключились/сменились
        // Notify авторизацию не поддерживает: его Task зависает навсегда,
        // поэтому подписываемся сразу. Mi Fitness требует явного разрешения
        // (DEVICE_MANAGER) — запрашиваем, но не ждём дольше 2 секунд
        String chosen = "";
        try {
            com.xiaomi.xms.wearable.d sdk = com.xiaomi.xms.wearable.d.b;
            chosen = sdk == null ? "" : sdk.chosenPkg;
        } catch (Throwable ignored) {
        }
        if (chosen.startsWith("com.mc.")) {
            log(str(R.string.log_notify_no_auth));
            registerListenerAfterAuth(node, listener);
            return;
        }
        try {
            final boolean[] settled = {false};
            Wearable.getAuthApi(this).requestPermission(node, Permission.DEVICE_MANAGER)
                    .addOnSuccessListener(perms -> main.post(() -> {
                        if (settled[0]) return;
                        settled[0] = true;
                        boolean granted = perms != null && perms.length > 0;
                        log(granted ? str(R.string.log_perm_granted)
                                : str(R.string.log_perm_denied));
                        registerListenerAfterAuth(node, listener);
                    }))
                    .addOnFailureListener(e -> main.post(() -> {
                        if (settled[0]) return;
                        settled[0] = true;
                        log(str(R.string.log_perm_unsupported));
                        registerListenerAfterAuth(node, listener);
                    }));
            main.postDelayed(() -> {
                if (settled[0]) return;
                settled[0] = true;
                log(str(R.string.log_perm_stuck));
                registerListenerAfterAuth(node, listener);
            }, 2000);
        } catch (Throwable e) {
            log(fmtStr(R.string.log_auth_error, e));
            registerListenerAfterAuth(node, listener);
        }
    }

    private void registerListenerAfterAuth(String node, OnMessageReceivedListener listener) {
        if (node == null || !node.equals(currentNode)) return; // часы отключились/сменились
        try {
            Wearable.getMessageApi(this).addListener(node, listener)
                    .addOnSuccessListener(aVoid -> main.post(() -> {
                        log(str(R.string.log_listening));
                        drainOutbox();
                        sendDeletionsToWatch();
                        requestSyncFromWatch();
                    }))
                    .addOnFailureListener(e -> main.post(() -> {
                        String msg = String.valueOf(e.getMessage());
                        if (msg.contains("registered")) {
                            // слушатель и так стоит — это не ошибка
                            log(str(R.string.log_already_registered));
                            drainOutbox();
                            sendDeletionsToWatch();
                            requestSyncFromWatch();
                            return;
                        }
                        log(fmtStr(R.string.log_subscribe_failed, e.getMessage()));
                        currentNode = null;
                    }));
        } catch (Throwable e) {
            log(fmtStr(R.string.log_subscribe_error, e));
            currentNode = null;
        }
    }

    private void onWatchMessage(String raw) {
        everWorked = true; // сообщение дошло — канал с часами точно живой
        log(fmtStr(R.string.log_watch_msg, shorten(raw)));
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
            handleQuery(text, null, obj.optLong("ts", 0),
                    obj.optJSONArray("history"), obj.optString("chatId", ""));
        } catch (Exception e) {
            log(fmtStr(R.string.log_bad_format, raw));
        }
    }

    // ----- обработка запроса (всё в main-потоке) -----

    private void handleQuery(String text, JSONArray imgs, long ts, JSONArray history, String chatId) {
        Pending p = new Pending(text, imgs, ts, history, chatId);
        for (Pending q : queue) {
            if (q.key().equals(p.key())) return; // уже ждёт интернета
        }
        if (!inFlight.add(p.key())) return; // уже в работе (часы могли продублировать)
        maybeGenerateTitle(p.chatId, p.text);
        process(p);
    }

    /**
     * Название чата придумывает ИИ: крошечный запрос (max_tokens 30) параллельно
     * с основным. Он невидим: в чат не пишется ни на телефоне, ни на часах.
     * Триггер — сообщение в чат, у которого ещё автоназвание (из вопроса):
     * так получают названия и новые, и старые чаты. Одна попытка раз в 10 минут;
     * не получилось — остаётся автоназвание, часы в списке показывают «Чат».
     */
    private void maybeGenerateTitle(String chatId, String firstText) {
        if (chatId == null || chatId.isEmpty()) return;
        SharedPreferences prefs = getSharedPreferences("bridge", MODE_PRIVATE);
        long lastTry = prefs.getLong("titled_" + chatId, 0);
        if (System.currentTimeMillis() - lastTry < 10 * 60 * 1000L) return;
        JSONObject chat = PhoneChats.find(PhoneChats.load(this), chatId);
        if (chat == null) return;
        JSONArray msgs = chat.optJSONArray("messages");
        if (msgs == null || msgs.length() == 0) return;
        JSONObject firstMsg = msgs.optJSONObject(0);
        String first = firstMsg == null ? "" : firstMsg.optString("text", "");
        // фото без подписи смысла для названия не несёт
        if (first.isEmpty() || first.equals("Фото")) return;
        // название уже придумано, если не совпадает с автоназванием из вопроса
        // (телефон ставит его с переводами строк, заменёнными пробелами)
        String title = chat.optString("title", "");
        if (title.isEmpty()) return;
        String flat = first.replace('\n', ' ');
        boolean auto = title.equals(first) || title.equals(flat)
                || (title.endsWith("...")
                    && (first.startsWith(title.substring(0, title.length() - 3))
                        || flat.startsWith(title.substring(0, title.length() - 3))));
        if (!auto) return;
        prefs.edit().putLong("titled_" + chatId, System.currentTimeMillis()).apply();
        // название придумывается по первому сообщению чата — это его тема
        final String seed = flat;
        new Thread(() -> generateTitle(chatId, seed), "ai-title").start();
    }

    private void generateTitle(String chatId, String seed) {
        try {
            JSONObject body = new JSONObject();
            body.put("model", model());
            body.put("max_tokens", 30);
            body.put("temperature", 0.4);
            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system")
                    .put("content", str(R.string.title_system_prompt)));
            messages.put(new JSONObject().put("role", "user").put("content",
                    seed.length() > 300 ? seed.substring(0, 300) : seed));
            body.put("messages", messages);
            HttpURLConnection conn = (HttpURLConnection) new URL(apiUrl()).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + apiKey());
            conn.setDoOutput(true);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            String resp = readAll(code < 400 ? conn.getInputStream() : conn.getErrorStream());
            if (code >= 400) {
                log(fmtStr(R.string.log_title_failed_http, code));
                return;
            }
            String title = clean(new JSONObject(resp)
                    .getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content"));
            title = title.replace("\n", " ").trim();
            if (title.length() > 24) title = title.substring(0, 24).trim();
            if (title.isEmpty()) return;
            final String t = title;
            log(fmtStr(R.string.log_title, t));
            main.post(() -> {
                if (PhoneChats.renameChat(this, chatId, t, this::notifyChatsChanged)) {
                    sendTitleToWatch(chatId, t);
                }
            });
        } catch (Throwable e) {
            log(fmtStr(R.string.log_title_failed, e));
        }
    }

    /** Новое название чата на часы: часы заменяют им автоназвание из вопроса. */
    private void sendTitleToWatch(String chatId, String title) {
        if (currentNode == null) return;
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "chat-title");
            obj.put("chatId", chatId);
            obj.put("title", title);
            Wearable.getMessageApi(this).sendMessage(currentNode,
                    obj.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable e) {
            // название приедет на часы вместе с чатом по кнопке обновления
            log(fmtStr(R.string.log_title_send_failed, e));
        }
    }

    private void process(Pending p) {
        if (apiKey().isEmpty()) {
            log(str(R.string.log_no_api_key));
            sendToWatch("error", str(R.string.w_no_api_key));
            notifyPhoneError(p.chatId, str(R.string.p_no_api_key));
            inFlight.remove(p.key());
            return;
        }
        if (!isInternetAvailable()) {
            if (p.retries >= MAX_NET_RETRIES) {
                log(fmtStr(R.string.log_net_timeout, p.text));
                sendToWatch("error", str(R.string.no_internet_phone));
                notifyPhoneError(p.chatId, str(R.string.no_internet_phone));
                inFlight.remove(p.key());
                return;
            }
            p.retries++;
            queue.add(p);
            persistQueue();
            log(fmtStr(R.string.log_queued, p.retries));
            sendToWatch("status", str(R.string.w_no_internet_later));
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
                // Два запроса с повтором, включая время на размышление модели.
                wl.acquire(300000L);
            }

            // файлы фото могли не сохраниться — тогда запрос уходит как текстовый
            int imgCount = 0;
            for (int i = 0; p.imgs != null && i < p.imgs.length(); i++) {
                if (new File(p.imgs.optString(i, "")).exists()) imgCount++;
            }
            boolean withImg = imgCount > 0;
            if (withImg) {
                log(fmtStr(R.string.log_img_request, imgCount,
                        new File(p.imgs.optString(0, "")).length() / 1024));
            }
            JSONObject body = new JSONObject();
            body.put("model", model());
            body.put("max_tokens", 2000);
            body.put("temperature", 0.3);
            applyThinkingLevel(this, body);
            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", systemPrompt()));
            // контекст чата: прошлые сообщения пользователя и нейросети.
            // каждое подрезаем, максимум 20 штук, чтобы запрос не разбухал
            final int MAX_CTX = 20;
            final int MAX_CTX_LEN = 2000;
            // фото из контекста прикладываем только к последним HISTORY_IMGS
            // сообщениям с фото — остальные идут текстом
            final int HISTORY_IMGS = 2;
            int from = Math.max(0, p.history.length() - MAX_CTX);
            int imgTotal = 0;
            for (int i = from; i < p.history.length(); i++) {
                JSONObject m = p.history.optJSONObject(i);
                if (m != null && messageImgs(m) != null) imgTotal++;
            }
            int imgSeen = 0;
            for (int i = from; i < p.history.length(); i++) {
                JSONObject m = p.history.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", "user");
                if (!role.equals("user") && !role.equals("assistant")) continue;
                String content = m.optString("text", "");
                if (content.isEmpty()) continue;
                // текущее сообщение отправитель уже дописал в историю — не дублируем
                if (i == p.history.length() - 1 && role.equals("user") && content.equals(p.text)) {
                    continue;
                }
                if (content.length() > MAX_CTX_LEN) content = content.substring(0, MAX_CTX_LEN);
                boolean hasImg = messageImgs(m) != null;
                boolean attachImg = hasImg && imgTotal - imgSeen <= HISTORY_IMGS;
                if (hasImg) imgSeen++;
                // к недавним фото прикладываем сами изображения (vision-формат),
                // чтобы можно было задавать вопросы по уже отправленным фото
                if (attachImg && role.equals("user")) {
                    JSONArray parts = imageParts(content, messageImgs(m));
                    if (parts != null) {
                        messages.put(new JSONObject().put("role", role).put("content", parts));
                        continue;
                    }
                }
                messages.put(new JSONObject().put("role", role).put("content", content));
            }
            // само сообщение: с фото — массивом частей (текст + image_url data URI).
            // Несколько фото в одном сообщении некоторые API читают не полностью,
            // но формат стандартный — как у одного фото
            JSONArray parts = withImg ? imageParts(p.text, p.imgs) : null;
            if (parts != null) {
                messages.put(new JSONObject().put("role", "user").put("content", parts));
            } else {
                messages.put(new JSONObject().put("role", "user").put("content", p.text));
            }
            body.put("messages", messages);

            // 429/5xx — разовый повтор через 3 секунды: часть ошибок сервиса
            // случайна, один повтор спасает от ложной ошибки на обоих экранах
            int code = 0;
            String resp = "";
            for (int attempt = 0; ; attempt++) {
                HttpURLConnection conn = (HttpURLConnection) new URL(apiUrl()).openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(thinkingLevelIndex(this) == 0 ? 60000 : 120000);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Authorization", "Bearer " + apiKey());
                conn.setDoOutput(true);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
                code = conn.getResponseCode();
                resp = readAll(code < 400 ? conn.getInputStream() : conn.getErrorStream());
                if ((code == 429 || code >= 500) && attempt == 0) {
                    log(fmtStr(R.string.log_http_retry, code));
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    continue;
                }
                break;
            }
            if (code >= 400) {
                final int fcode = code;
                final String fresp = resp;
                log("HTTP " + fcode + ": " + shorten(fresp));
                main.post(() -> {
                    sendToWatch("error", httpHint(this, fcode));
                    notifyPhoneError(p.chatId, L10n.fmt(this, R.string.test_http_err,
                            fcode, httpHint(this, fcode)));
                    inFlight.remove(p.key());
                });
                return;
            }

            String answer = clean(new JSONObject(resp)
                    .getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content"));
            log(fmtStr(R.string.log_ai_answer, shorten(answer)));
            main.post(() -> {
                // один ts и в хранилище, и в answer на часы: дедуп при синке
                long answerTs = System.currentTimeMillis();
                sendAnswer(p.chatId, answer, answerTs);
                inFlight.remove(p.key());
                // ответ попадает в хранилище телефона; на часы идёт только
                // сам ответ — часы дописывают его в свой чат, если запрос
                // был с часов, иначе чат появляется там по кнопке обновления
                if (!p.chatId.isEmpty()) {
                    PhoneChats.appendMessage(this, p.chatId, "assistant", answer, (String) null, answerTs);
                    notifyChatsChanged();
                }
            });
        } catch (final Exception e) {
            final boolean net = isInternetAvailable();
            log(fmtStr(R.string.log_ai_error, e));
            main.post(() -> {
                if (net) {
                    sendToWatch("error", str(R.string.no_answer));
                    notifyPhoneError(p.chatId, str(R.string.no_answer));
                    inFlight.remove(p.key());
                } else {
                    process(p); // сеть пропала — вернём в очередь
                }
            });
        } finally {
            if (wl != null && wl.isHeld()) wl.release();
        }
    }

    /** Фото сообщения: массив «imgs», иначе одиночное «img», иначе null. */
    private static JSONArray messageImgs(JSONObject m) {
        JSONArray imgs = m.optJSONArray("imgs");
        if (imgs != null && imgs.length() > 0) return imgs;
        String img = m.optString("img", "");
        return img.isEmpty() ? null : new JSONArray().put(img);
    }

    /**
     * Части сообщения с фото (OpenAI-совместимый vision): текст + image_url
     * с base64 data URI на каждое фото — так принимают Gemini и другие
     * OpenAI-совместимые API. null — ни одно фото не удалось прочитать.
     */
    private static JSONArray imageParts(String text, JSONArray imgPaths) {
        try {
            JSONArray parts = new JSONArray();
            // текст идёт первым элементом: JSONArray.put(int, ...) в Android
            // ЗАМЕНЯЕТ элемент по индексу, а не вставляет — так фото не теряются
            parts.put(new JSONObject().put("type", "text").put("text", text));
            long totalBytes = 0;
            for (int i = 0; imgPaths != null && i < imgPaths.length(); i++) {
                String path = imgPaths.optString(i, "");
                File file = new File(path);
                if (!file.isFile() || file.length() <= 0) continue;
                if (totalBytes + file.length() > 8L * 1024L * 1024L) break;
                String b64 = ChatImages.base64(path);
                if (b64 == null) continue;
                totalBytes += file.length();
                parts.put(new JSONObject().put("type", "image_url")
                        .put("image_url", new JSONObject()
                                .put("url", "data:image/jpeg;base64," + b64)));
            }
            if (parts.length() < 2) return null; // ни одно фото не прочиталось
            return parts;
        } catch (Throwable e) {
            return null;
        }
    }

    /** Подсказка в зависимости от кода ответа сервиса ИИ (для часов и настроек). */
    static String httpHint(Context ctx, int code) {
        switch (code) {
            case 401:
                return L10n.str(ctx, R.string.hint_401);
            case 400:
                // чаще всего фото уходит в модель, которая не принимает изображения
                return L10n.str(ctx, R.string.hint_400);
            case 429:
                return L10n.str(ctx, R.string.hint_429);
            case 402:
                return L10n.str(ctx, R.string.hint_402);
            default:
                // 403 Forbidden у Groq — это гео-блокировка (не работает без VPN),
                // и прочие ошибки сервера — все лечатся включением VPN
                return L10n.str(ctx, R.string.hint_default);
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
                log(fmtStr(R.string.log_net_watch_failed, e));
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
            persistQueue();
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

    /** Restore requests that were waiting for the network before a process restart. */
    private void restoreQueue() {
        try {
            String raw = getSharedPreferences("bridge", MODE_PRIVATE)
                    .getString("pending_requests", "");
            if (raw.isEmpty()) return;
            JSONArray saved = new JSONArray(raw);
            for (int i = 0; i < saved.length(); i++) {
                JSONObject item = saved.optJSONObject(i);
                if (item == null) continue;
                Pending p = Pending.fromJson(item);
                if (!p.text.isEmpty() && p.retries < MAX_NET_RETRIES) {
                    String key = p.key();
                    if (inFlight.add(key)) queue.add(p);
                }
            }
            persistQueue();
            if (!queue.isEmpty()) ensureNetworkWatch();
        } catch (Throwable e) {
            getSharedPreferences("bridge", MODE_PRIVATE).edit().remove("pending_requests").apply();
        }
    }

    private void persistQueue() {
        try {
            JSONArray saved = new JSONArray();
            for (Pending p : queue) saved.put(p.toJson());
            getSharedPreferences("bridge", MODE_PRIVATE).edit()
                    .putString("pending_requests", saved.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    private void restoreOutbox() {
        try {
            String raw = getSharedPreferences("bridge", MODE_PRIVATE)
                    .getString("watch_outbox", "");
            if (raw.isEmpty()) return;
            JSONArray saved = new JSONArray(raw);
            for (int i = 0; i < saved.length() && outbox.size() < OUTBOX_LIMIT; i++) {
                JSONObject item = saved.optJSONObject(i);
                if (item == null) continue;
                outbox.add(new Stashed(item.optString("type", "status"),
                        item.optString("text", ""), item.optString("chatId", ""),
                        item.optLong("ts", 0)));
            }
        } catch (Throwable e) {
            getSharedPreferences("bridge", MODE_PRIVATE).edit().remove("watch_outbox").apply();
        }
    }

    private void persistOutbox() {
        try {
            JSONArray saved = new JSONArray();
            for (Stashed m : outbox) {
                saved.put(new JSONObject().put("type", m.type).put("text", m.text)
                        .put("chatId", m.chatId).put("ts", m.ts));
            }
            getSharedPreferences("bridge", MODE_PRIVATE).edit()
                    .putString("watch_outbox", saved.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    /** Ключ читаем при каждом запросе — сохранённый в настройках действует сразу. */
    private String apiKey() {
        return SecretStore.getApiKey(this);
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
                        log(fmtStr(R.string.log_sent_watch, type));
                    }))
                    .addOnFailureListener(e -> {
                        log(fmtStr(R.string.log_send_watch_failed, e.getMessage()));
                        stash(type, text);
                    });
        } catch (Throwable e) {
            stash(type, text);
        }
    }

    /** Ответ ИИ на часы: с chatId и ts (время создания ответа) для дедупа при синке. */
    private void sendAnswer(String chatId, String text, long ts) {
        if (currentNode == null) {
            stashAnswer(chatId, text, ts);
            return;
        }
        try {
            JSONObject reply = new JSONObject();
            reply.put("type", "answer");
            reply.put("text", text);
            reply.put("ts", ts);
            if (chatId != null && !chatId.isEmpty()) reply.put("chatId", chatId);
            byte[] bytes = reply.toString().getBytes(StandardCharsets.UTF_8);
            Wearable.getMessageApi(this).sendMessage(currentNode, bytes)
                    .addOnSuccessListener(aVoid -> main.post(() -> {
                        everWorked = true;
                        log(fmtStr(R.string.log_sent_watch, "answer"));
                    }))
                    .addOnFailureListener(e -> stashAnswer(chatId, text, ts));
        } catch (Throwable e) {
            stashAnswer(chatId, text, ts);
        }
    }

    /** Сообщение, которое не удалось доставить, — отправим при подключении часов. */
    private static final class Stashed {
        final String type;
        final String text;
        final String chatId; // для answer: чат назначения ("" — статус/ошибка)
        final long ts; // для answer: время создания ответа

        Stashed(String type, String text, String chatId, long ts) {
            this.type = type;
            this.text = text;
            this.chatId = chatId;
            this.ts = ts;
        }
    }

    /** Статус/ошибка без привязки к чату. */
    private void stash(String type, String text) {
        main.post(() -> {
            if (outbox.size() >= OUTBOX_LIMIT) outbox.remove(0);
            outbox.add(new Stashed(type, text, "", 0));
            persistOutbox();
            log(str(R.string.log_stashed));
        });
    }

    /** Ответ ИИ: сохраняем с chatId и ts, иначе на часах он попадёт не в свой чат. */
    private void stashAnswer(String chatId, String text, long ts) {
        main.post(() -> {
            if (outbox.size() >= OUTBOX_LIMIT) outbox.remove(0);
            outbox.add(new Stashed("answer", text, chatId == null ? "" : chatId, ts));
            persistOutbox();
            log(str(R.string.log_stashed_answer));
        });
    }

    private void drainOutbox() {
        if (outbox.isEmpty() || currentNode == null) return;
        List<Stashed> copy = new ArrayList<>(outbox);
        outbox.clear();
        persistOutbox();
        for (Stashed m : copy) {
            if ("answer".equals(m.type)) sendAnswer(m.chatId, m.text, m.ts);
            else sendToWatch(m.type, m.text);
        }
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
            log(fmtStr(R.string.log_sync_request_failed, e));
        }
    }

    /** Сообщить часам, что чат удалён на телефоне — часы уберут его и у себя. */
    public static void sendChatDeleted(String id) {
        BridgeService s = sInstance;
        if (s == null || id == null || id.isEmpty() || s.currentNode == null) return;
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "chat-delete");
            obj.put("id", id);
            Wearable.getMessageApi(s).sendMessage(s.currentNode,
                    obj.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable e) {
            // часы не на связи — удаление дойдёт при подключении или по синку
            s.log(L10n.fmt(s, R.string.log_delete_failed, e));
        }
    }

    /** Все известные удаления на часы: при подключении моста, пока часы закрылись. */
    private void sendDeletionsToWatch() {
        for (final String id : PhoneChats.deletedIds(this)) {
            sendChatDeleted(id);
        }
    }

    // ----- уведомление и лог -----

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, str(R.string.ch_bridge),
                        NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle(str(R.string.ch_bridge))
                .setContentText(str(R.string.notif_foreground))
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true);
        return b.build();
    }

    private static String clean(String s) {
        // | * > ~ _ # не вырезаем: нужны в формулах (R1|R2, 2*3, x>0, ~5)
        // и в обычном тексте (hashtag, snake_case). Markdown-мусор — только `
        s = s.replaceAll("[`]", "");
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
