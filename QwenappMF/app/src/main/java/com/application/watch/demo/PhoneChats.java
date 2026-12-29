package com.application.watch.demo;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Хранилище чатов на телефоне — файл chats.json в каталоге приложения.
 * Формат совпадает с часами: [{id, title, messages:[{role, text}]}].
 * Телефон и часы обмениваются обновлениями отдельных чатов и мержат их
 * у себя: чтение всегда из локальной копии, так что без связи история
 * тоже доступна.
 */
public final class PhoneChats {

    public interface Listener {
        void onChatsChanged();
    }

    static final int MAX_CHATS = 10;
    static final int MAX_MESSAGES = 100; // на сообщение в истории телефона
    static final int MAX_TEXT = 2000; // длина одного сообщения в хранилище

    /**
     * Чаты, удалённые на этом устройстве: синк и мерж их не должны возвращать.
     * Живут в SharedPreferences — иначе после перезапуска сервиса удалённый
     * на телефоне чат воскрес бы из хранилища часов.
     */
    static java.util.Set<String> deletedIds(Context ctx) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        try {
            String raw = ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE)
                    .getString("deleted_ids", "");
            if (!raw.isEmpty()) {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) out.add(arr.optString(i));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void rememberDeleted(Context ctx, String id) {
        try {
            java.util.Set<String> ids = deletedIds(ctx);
            ids.add(id);
            while (ids.size() > 500) ids.remove(ids.iterator().next());
            ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit()
                    .putString("deleted_ids", new JSONArray(ids).toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    private PhoneChats() {
    }

    /** Удалить чат и запомнить, чтобы sync его не вернул (и часы его убрали). */
    public static synchronized void deleteChat(Context ctx, String id, Listener notify) {
        if (id == null || id.isEmpty()) return;
        rememberDeleted(ctx, id);
        // ключ попытки придумать название этому чату больше не нужен
        try {
            ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE)
                    .edit().remove("titled_" + id).apply();
        } catch (Throwable ignored) {
        }
        JSONArray chats = load(ctx);
        boolean removed = false;
        for (int i = 0; i < chats.length(); i++) {
            JSONObject c = chats.optJSONObject(i);
            if (c != null && id.equals(c.optString("id"))) {
                deleteChatImages(c);
                chats.remove(i);
                removed = true;
                break;
            }
        }
        if (removed) {
            save(ctx, chats);
            if (notify != null) notify.onChatsChanged();
        }
    }

    /** Все чаты; при любой ошибке — пустой список, интерфейс не должен падать. */
    public static synchronized JSONArray load(Context ctx) {
        AtomicFile atomic = new AtomicFile(new File(ctx.getFilesDir(), "chats.json"));
        FileInputStream in = null;
        try {
            in = atomic.openRead();
            // read() не гарантирует полное чтение за раз — короткое чтение
            // оставило бы мусор в конце и обнулило все чаты
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int off = 0;
            int n;
            while ((n = in.read(chunk)) > 0) {
                bytes.write(chunk, 0, n);
                if (n <= 0) break;
                off += n;
            }
            in.close();
            in = null;
            if (off <= 0) return new JSONArray();
            return new JSONArray(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            if (in != null) {
                try { in.close(); } catch (Exception ignored) { }
            }
            return new JSONArray();
        }
    }

    /** Атомарная запись: повреждённый JSON не заменяет рабочую копию. */
    public static synchronized void save(Context ctx, JSONArray chats) {
        AtomicFile atomic = new AtomicFile(new File(ctx.getFilesDir(), "chats.json"));
        FileOutputStream out = null;
        try {
            out = atomic.startWrite();
            out.write(chats.toString().getBytes(StandardCharsets.UTF_8));
            atomic.finishWrite(out);
        } catch (Exception ignored) {
            if (out != null) atomic.failWrite(out);
        }
    }

    /** Найти чат по id, null если нет. */
    public static JSONObject find(JSONArray chats, String id) {
        for (int i = 0; i < chats.length(); i++) {
            JSONObject c = chats.optJSONObject(i);
            if (c != null && id.equals(c.optString("id"))) return c;
        }
        return null;
    }

    /** Переименовать чат (название придумал ИИ). false — чата нет. */
    public static synchronized boolean renameChat(Context ctx, String chatId, String title, Listener notify) {
        JSONArray chats = load(ctx);
        JSONObject chat = find(chats, chatId);
        if (chat == null) return false;
        try {
            chat.put("title", title);
            save(ctx, chats);
            if (notify != null) notify.onChatsChanged();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Новый чат: при переполнении самый старый уходит. Возвращает созданный. */
    public static synchronized JSONObject create(Context ctx, String firstText) {
        JSONArray chats = load(ctx);
        if (chats.length() >= MAX_CHATS) {
            JSONObject oldest = chats.optJSONObject(0);
            if (oldest != null) {
                rememberDeleted(ctx, oldest.optString("id"));
                deleteChatImages(oldest);
            }
            chats.remove(0);
        }
        JSONObject chat = new JSONObject();
        String id = String.valueOf(System.currentTimeMillis());
        String title = firstText.length() > 24 ? firstText.substring(0, 24) + "..." : firstText;
        try {
            chat.put("id", id);
            chat.put("title", title);
            chat.put("messages", new JSONArray());
        } catch (Exception ignored) {
        }
        chats.put(chat);
        save(ctx, chats);
        return chat;
    }

    public static synchronized void appendMessage(Context ctx, String chatId, String role, String text) {
        appendMessage(ctx, chatId, role, text, (String) null, 0);
    }

    public static synchronized void appendMessage(Context ctx, String chatId, String role, String text, String img) {
        appendMessage(ctx, chatId, role, text, img, 0);
    }

    /**
     * Добавить сообщение в чат (чат создаётся при необходимости).
     * img — путь к файлу фото в filesDir/images или null; на часы это поле
     * не уходит (sendChatUpdate его отрезает), там остаётся только текст.
     * ts — время создания (мс), путешествует с сообщением через синк и повторы;
     * 0 — проставить сейчас. Дубль — то же role+text+фото+ts: одинаковые
     * сообщения с разными ts (два подряд «Да») больше не склеиваются.
     */
    public static synchronized void appendMessage(Context ctx, String chatId, String role, String text,
                                     String img, long ts) {
        appendMessage(ctx, chatId, role, text,
                img == null || img.isEmpty() ? null : new JSONArray().put(img), ts);
    }

    /** То же с несколькими фото: img — массив путей; «img» остаётся первым для совместимости. */
    public static synchronized void appendMessage(Context ctx, String chatId, String role, String text,
                                     JSONArray imgs, long ts) {
        if (text == null || text.isEmpty()) return;
        if (text.length() > MAX_TEXT) text = text.substring(0, MAX_TEXT);
        JSONArray chats = load(ctx);
        JSONObject chat = find(chats, chatId);
        if (chat == null) return;
        try {
            JSONArray msgs = chat.optJSONArray("messages");
            if (msgs == null) {
                msgs = new JSONArray();
                chat.put("messages", msgs);
            }
            if (ts <= 0) ts = System.currentTimeMillis();
            // защита от дублей: строгое совпадение, включая ts (фото — по первому пути)
            String imgKey = imgs != null && imgs.length() > 0 ? imgs.optString(0, "") : "";
            if (msgs.length() > 0) {
                JSONObject last = msgs.optJSONObject(msgs.length() - 1);
                if (last != null && role.equals(last.optString("role"))
                        && text.equals(last.optString("text"))
                        && imgKey.equals(last.optString("img", ""))
                        && ts == last.optLong("ts", 0)) return;
            }
            JSONObject m = new JSONObject();
            m.put("role", role);
            m.put("text", text);
            m.put("ts", ts);
            if (imgs != null && imgs.length() > 0) {
                m.put("img", imgs.optString(0, ""));
                if (imgs.length() > 1) m.put("imgs", imgs);
            }
            msgs.put(m);
            while (msgs.length() > MAX_MESSAGES) {
                // вытесненное сообщение с фото уносит и его файлы — иначе
                // файлы копятся до перезапуска сервиса
                JSONObject dropped = msgs.optJSONObject(0);
                if (dropped != null) deleteMessageImages(dropped);
                msgs.remove(0);
            }
            save(ctx, chats);
        } catch (Exception ignored) {
        }
    }

    /**
     * Вмержить чат из обновления (с часов или после ответа): существующие
     * сообщения сохраняются, новые добавляются в конец, дубли не плодятся.
     */
    public static synchronized void mergeChat(Context ctx, JSONObject incoming, Listener notify) {
        try {
            String id = incoming.optString("id", "");
            if (id.isEmpty()) return;
            if (deletedIds(ctx).contains(id)) return; // удалён — не воскрешаем
            JSONArray chats = load(ctx);
            JSONObject target = find(chats, id);
            boolean changed = false;
            if (target == null) {
                if (chats.length() >= MAX_CHATS) {
                    JSONObject oldest = chats.optJSONObject(0);
                    if (oldest != null) {
                        rememberDeleted(ctx, oldest.optString("id"));
                        deleteChatImages(oldest);
                    }
                    chats.remove(0);
                }
                target = new JSONObject();
                target.put("id", id);
                target.put("title", incoming.optString("title", L10n.str(ctx, R.string.chat_default)));
                target.put("messages", new JSONArray());
                chats.put(target);
                changed = true;
            }
            String incomingTitle = incoming.optString("title", "");
            String currentTitle = target.optString("title", "");
            JSONArray existingMessages = target.optJSONArray("messages");
            String firstText = existingMessages != null && existingMessages.length() > 0
                    ? existingMessages.optJSONObject(0) == null ? ""
                    : existingMessages.optJSONObject(0).optString("text", "") : "";
            if (!incomingTitle.isEmpty() && (currentTitle.isEmpty() || isAutoTitle(currentTitle, firstText))) {
                if (!incomingTitle.equals(currentTitle)) {
                    target.put("title", incomingTitle);
                    changed = true;
                }
            }
            JSONArray msgs = existingMessages;
            if (msgs == null) {
                msgs = new JSONArray();
                target.put("messages", msgs);
            }
            JSONArray inc = incoming.optJSONArray("messages");
            for (int i = 0; inc != null && i < inc.length(); i++) {
                JSONObject m = inc.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", "user");
                String text = m.optString("text", "");
                if (text.isEmpty()) continue;
                long ts = m.optLong("ts", 0);
                // совпадение по role+text; ts учитываем, когда он есть с обеих
                // сторон: сообщения с разными ts — разные, без ts — совпадают
                // с любым (совместимость со старыми данными)
                boolean known = false;
                for (int j = 0; j < msgs.length(); j++) {
                    JSONObject k = msgs.optJSONObject(j);
                    if (k == null) continue;
                    long kts = k.optLong("ts", 0);
                    if (role.equals(k.optString("role"))
                            && text.equals(k.optString("text"))
                            && (ts == 0 || kts == 0 || ts == kts)) {
                        known = true;
                        break;
                    }
                }
                if (!known) {
                    JSONObject copy = new JSONObject();
                    copy.put("role", role);
                    copy.put("text", text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text);
                    if (ts > 0) copy.put("ts", ts);
                    if (m.has("img") && !m.optString("img", "").isEmpty()) copy.put("img", m.optString("img"));
                    if (m.has("imgs")) copy.put("imgs", m.optJSONArray("imgs"));
                    msgs.put(copy);
                    changed = true;
                }
            }
            if (sortMessagesByTimestamp(msgs)) changed = true;
            while (msgs.length() > MAX_MESSAGES) {
                JSONObject dropped = msgs.optJSONObject(0);
                if (dropped != null) deleteMessageImages(dropped);
                msgs.remove(0);
            }
            if (changed) {
                save(ctx, chats);
                if (notify != null) notify.onChatsChanged();
            }
        } catch (Exception ignored) {
        }
    }

    /** История чата для запроса к API: последние 10 сообщений. */
    public static JSONArray history(Context ctx, String chatId) {
        JSONArray out = new JSONArray();
        try {
            JSONObject chat = find(load(ctx), chatId);
            JSONArray msgs = chat == null ? null : chat.optJSONArray("messages");
            int from = Math.max(0, (msgs == null ? 0 : msgs.length()) - 10);
            for (int i = from; msgs != null && i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                JSONObject h = new JSONObject();
                h.put("role", m.optString("role", "user"));
                h.put("text", m.optString("text", ""));
                long ts = m.optLong("ts", 0);
                if (ts > 0) h.put("ts", ts);
                String img = m.optString("img", "");
                if (!img.isEmpty()) h.put("img", img);
                JSONArray imgs = m.optJSONArray("imgs");
                if (imgs != null && imgs.length() > 0) h.put("imgs", imgs);
                out.put(h);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static boolean isAutoTitle(String title, String first) {
        if (title == null || title.isEmpty() || first == null || first.isEmpty()) return false;
        String flat = first.replace('\n', ' ');
        return title.equals(first) || title.equals(flat)
                || (title.endsWith("...") && title.length() > 3
                && (first.startsWith(title.substring(0, title.length() - 3))
                || flat.startsWith(title.substring(0, title.length() - 3))));
    }

    private static void deleteChatImages(JSONObject chat) {
        if (chat == null) return;
        JSONArray msgs = chat.optJSONArray("messages");
        for (int i = 0; msgs != null && i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m != null) deleteMessageImages(m);
        }
    }

    private static boolean sortMessagesByTimestamp(JSONArray msgs) throws org.json.JSONException {
        if (msgs == null || msgs.length() < 2) return false;
        List<JSONObject> ordered = new ArrayList<>();
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject item = msgs.optJSONObject(i);
            if (item != null) ordered.add(item);
        }
        List<JSONObject> before = new ArrayList<>(ordered);
        List<JSONObject> timestamped = new ArrayList<>();
        for (JSONObject item : before) {
            if (item.optLong("ts", 0) > 0) timestamped.add(item);
        }
        Collections.sort(timestamped, new Comparator<JSONObject>() {
            @Override public int compare(JSONObject a, JSONObject b) {
                int byTime = Long.compare(a.optLong("ts", 0), b.optLong("ts", 0));
                if (byTime != 0) return byTime;
                return Integer.compare(before.indexOf(a), before.indexOf(b));
            }
        });
        int nextTimestamp = 0;
        List<JSONObject> result = new ArrayList<>(before.size());
        for (JSONObject item : before) {
            result.add(item.optLong("ts", 0) > 0 ? timestamped.get(nextTimestamp++) : item);
        }
        boolean changed = !before.equals(result);
        if (changed) {
            for (int i = 0; i < result.size(); i++) msgs.put(i, result.get(i));
        }
        return changed;
    }

    /**
     * Удалить фото-файлы, на которые больше не ссылается ни одно сообщение
     * (после удаления чатов и обрезки истории). Вызывается при старте моста.
     */
    public static synchronized void cleanupImages(Context ctx) {
        try {
            java.util.Set<String> used = new java.util.HashSet<>();
            JSONArray chats = load(ctx);
            for (int i = 0; i < chats.length(); i++) {
                JSONObject c = chats.optJSONObject(i);
                JSONArray msgs = c == null ? null : c.optJSONArray("messages");
                for (int j = 0; msgs != null && j < msgs.length(); j++) {
                    JSONObject m = msgs.optJSONObject(j);
                    if (m == null) continue;
                    String img = m.optString("img", "");
                    if (!img.isEmpty()) used.add(new File(img).getName());
                    JSONArray imgs = m.optJSONArray("imgs");
                    for (int k = 0; imgs != null && k < imgs.length(); k++) {
                        String p = imgs.optString(k, "");
                        if (!p.isEmpty()) used.add(new File(p).getName());
                    }
                }
            }
            File[] files = ChatImages.imagesDir(ctx).listFiles();
            for (int i = 0; files != null && i < files.length; i++) {
                if (!used.contains(files[i].getName())) files[i].delete();
            }
        } catch (Throwable ignored) {
        }
    }

    /** Удалить фото-файлы вытесненного/удалённого сообщения (одно или несколько). */
    private static void deleteMessageImages(JSONObject m) {
        String img = m.optString("img", "");
        if (!img.isEmpty()) new File(img).delete();
        JSONArray imgs = m.optJSONArray("imgs");
        for (int i = 0; imgs != null && i < imgs.length(); i++) {
            String p = imgs.optString(i, "");
            if (!p.isEmpty()) new File(p).delete();
        }
    }
}
