package com.application.watch.demo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Экран чата с ИИ на телефоне: печать текста, отправка, история прошлых
 * сообщений и выбор чата долгим нажатием на значок чатов в шапке.
 * Кнопкой 📎 к сообщению прилагается фото (камера или галерея); на часы
 * оно не уходит — там останется текст «Фото».
 * Ошибки запроса показываются красной строкой под сообщениями и не пишутся в чат.
 * Оформление — MD3: кремовый фон, пузыри пользователя в терракотовом
 * контейнере, ответы слева на сером контейнере.
 */
public class ChatActivity extends Activity
        implements BridgeService.ChatsListener, BridgeService.ErrorListener {

    private static final int RC_CAMERA = 11;
    private static final int RC_GALLERY = 12;

    private LinearLayout msgBox;
    private ScrollView msgScroll;
    private EditText input;
    private TextView titleView;
    private View previewRow;
    private ImageView previewImg;
    private String chatId = ""; // пусто — новый чат, создаётся при первой отправке
    private String pendingSendText; // текст, ждущий подтверждения удаления старого чата
    private List<String> pendingSendImgs; // фото, ждущие того же подтверждения
    private final List<String> pendingImgs = new ArrayList<>(); // фото к отправке (одно и больше)
    private String camTempPath; // файл, переданный камере под снимок
    private final List<String> transientErrors = new ArrayList<>(); // ошибки запроса
    private boolean lengthWarned; // уже предупредили о лимите длины

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            setContentView(R.layout.activity_chat);
            msgBox = findViewById(R.id.msg_box);
            msgScroll = findViewById(R.id.msg_scroll);
            input = findViewById(R.id.input);
            titleView = findViewById(R.id.chat_title);
            previewRow = findViewById(R.id.preview_row);
            previewImg = findViewById(R.id.preview_img);

            findViewById(R.id.btn_back).setOnClickListener(v -> finish());

            // значок чатов: короткое и долгое нажатие открывают список чатов
            View chats = findViewById(R.id.btn_chats);
            chats.setOnClickListener(v -> showChatPicker());
            chats.setOnLongClickListener(v -> {
                showChatPicker();
                return true;
            });

            findViewById(R.id.btn_send).setOnClickListener(v -> send());
            findViewById(R.id.btn_attach).setOnClickListener(v -> pickImageSource());
            findViewById(R.id.btn_preview_remove).setOnClickListener(v -> setPreview(null));

            // не больше лимита хранилища — иначе длинный текст тихо обрезался бы
            input.setFilters(new InputFilter[]{
                    new InputFilter.LengthFilter(PhoneChats.MAX_TEXT)});

            // кнопка отправки активна, только если есть что отправить
            input.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int a, int b, int c) {
                }

                @Override
                public void onTextChanged(CharSequence s, int a, int b, int c) {
                }

                @Override
                public void afterTextChanged(Editable s) {
                    updateSendEnabled();
                    int len = s.toString().length();
                    if (len >= PhoneChats.MAX_TEXT && !lengthWarned) {
                        lengthWarned = true;
                        Toast.makeText(ChatActivity.this,
                                "Максимум " + PhoneChats.MAX_TEXT + " символов",
                                Toast.LENGTH_SHORT).show();
                    } else if (len < PhoneChats.MAX_TEXT) {
                        lengthWarned = false;
                    }
                }
            });
            updateSendEnabled();

            openChat(getIntent().getStringExtra("chatId"));
        } catch (Throwable e) {
            Toast.makeText(this, "Не удалось открыть чат: " + e, Toast.LENGTH_LONG).show();
            finish();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        BridgeService.setChatsListener(this);
        BridgeService.setErrorListener(this);
    }

    @Override
    protected void onStop() {
        super.onStop();
        BridgeService.setChatsListener(null);
        BridgeService.setErrorListener(null);
    }

    @Override
    protected void onDestroy() {
        // снимок камеры, так и не сделанный — подчищаем
        if (camTempPath != null) {
            try {
                new File(camTempPath).delete();
            } catch (Throwable ignored) {
            }
            camTempPath = null;
        }
        super.onDestroy();
    }

    /** Пришёл ответ/обновление чатов — перерисовываем открытый чат. */
    @Override
    public void onChatsChanged() {
        runOnUiThread(this::renderMessages);
    }

    /** Ошибка запроса от моста: показать красной строкой в открытом чате. */
    @Override
    public void onError(String chatId, String message) {
        runOnUiThread(() -> {
            // ошибки чужих чатов не показываем (пустой chatId — показать всегда)
            if (chatId != null && !chatId.isEmpty() && !chatId.equals(this.chatId)) return;
            if (message == null || transientErrors.contains(message)) return;
            if (transientErrors.size() >= 3) transientErrors.remove(0);
            transientErrors.add(message);
            renderMessages();
        });
    }

    private void updateSendEnabled() {
        findViewById(R.id.btn_send).setEnabled(
                input.getText().toString().trim().length() > 0 || !pendingImgs.isEmpty());
    }

    /** Открыть чат по id (пустой id — новый чат). */
    private void openChat(String id) {
        chatId = id == null ? "" : id;
        if (!chatId.isEmpty()) {
            JSONObject chat = PhoneChats.find(PhoneChats.load(this), chatId);
            if (chat == null) chatId = ""; // чат исчез — начинаем новый
        }
        // выбранное фото принадлежало прежнему чату — не даём случайно
        // прицепить его к другому
        setPreview(null);
        renderMessages();
    }

    /** Список чатов: «Новый чат» + существующие (свежие сверху) + «Удалить чат…». */
    private void showChatPicker() {
        try {
            JSONArray chats = PhoneChats.load(this);
            // в хранилище старые в начале — показываем наоборот, как на часах
            JSONArray ordered = new JSONArray();
            for (int i = chats.length() - 1; i >= 0; i--) ordered.put(chats.opt(i));
            String[] titles = new String[ordered.length() + 2];
            String[] ids = new String[ordered.length() + 2];
            titles[0] = "Новый чат";
            ids[0] = "";
            for (int i = 0; i < ordered.length(); i++) {
                JSONObject c = ordered.optJSONObject(i);
                titles[i + 1] = c == null ? "Чат" : c.optString("title", "Чат");
                ids[i + 1] = c == null ? "" : c.optString("id");
            }
            titles[ordered.length() + 1] = "Удалить чат…";
            ids[ordered.length() + 1] = null;
            new AlertDialog.Builder(this)
                    .setTitle("Чаты")
                    .setItems(titles, (d, which) -> {
                        if (ids[which] == null) showChatDeleter();
                        else openChat(ids[which]);
                    })
                    .setNegativeButton("Отмена", null)
                    .show();
        } catch (Throwable e) {
            Toast.makeText(this, "Не удалось открыть список: " + e, Toast.LENGTH_LONG).show();
        }
    }

    /** Выбор чата для удаления (на часах удалится по chat-delete). */
    private void showChatDeleter() {
        try {
            JSONArray chats = PhoneChats.load(this);
            if (chats.length() == 0) {
                Toast.makeText(this, "Чатов нет", Toast.LENGTH_SHORT).show();
                return;
            }
            JSONArray ordered = new JSONArray();
            for (int i = chats.length() - 1; i >= 0; i--) ordered.put(chats.opt(i));
            String[] titles = new String[ordered.length()];
            String[] ids = new String[ordered.length()];
            for (int i = 0; i < ordered.length(); i++) {
                JSONObject c = ordered.optJSONObject(i);
                titles[i] = c == null ? "Чат" : c.optString("title", "Чат");
                ids[i] = c == null ? "" : c.optString("id");
            }
            new AlertDialog.Builder(this)
                    .setTitle("Удалить какой чат?")
                    .setItems(titles, (d, which) -> confirmDelete(ids[which], titles[which]))
                    .setNegativeButton("Отмена", null)
                    .show();
        } catch (Throwable e) {
            Toast.makeText(this, "Не удалось открыть список: " + e, Toast.LENGTH_LONG).show();
        }
    }

    private void confirmDelete(String id, String name) {
        if (id == null || id.isEmpty()) return;
        new AlertDialog.Builder(this)
                .setTitle("Удалить")
                .setMessage("Удалить чат \"" + name + "\"? На часах он пропадёт после синхронизации.")
                .setPositiveButton("Удалить", (d, w) -> {
                    PhoneChats.deleteChat(this, id, null);
                    BridgeService.sendChatDeleted(id);
                    if (id.equals(chatId)) chatId = "";
                    renderMessages();
                    // фото удалённого чата больше не нужны
                    new Thread(() -> PhoneChats.cleanupImages(this), "img-cleanup").start();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    // ----- фото: выбор, превью, отправка -----

    /** 📎: источник фото — камера или галерея. */
    private void pickImageSource() {
        try {
            new AlertDialog.Builder(this)
                    .setTitle("Фото")
                    .setItems(new String[]{"Сделать фото", "Из галереи"}, (d, which) -> {
                        if (which == 0) openCamera();
                        else openGallery();
                    })
                    .show();
        } catch (Throwable e) {
            Toast.makeText(this, "Не удалось открыть выбор фото: " + e, Toast.LENGTH_LONG).show();
        }
    }

    /** Камера снимает сразу в файл через CameraFilesProvider (EXTRA_OUTPUT). */
    private void openCamera() {
        try {
            Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            if (i.resolveActivity(getPackageManager()) == null) {
                Toast.makeText(this, "Камера не найдена", Toast.LENGTH_SHORT).show();
                return;
            }
            File f = new File(CameraFilesProvider.cameraDir(this),
                    "shot_" + System.currentTimeMillis() + ".jpg");
            camTempPath = f.getAbsolutePath();
            Uri uri = Uri.parse("content://" + CameraFilesProvider.AUTHORITY + "/" + f.getName());
            i.putExtra(MediaStore.EXTRA_OUTPUT, uri);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            // на части прошивок камере нужна явная выдача прав на файл
            for (ResolveInfo ri : getPackageManager().queryIntentActivities(i, 0)) {
                try {
                    grantUriPermission(ri.activityInfo.packageName, uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Throwable ignored) {
                }
            }
            startActivityForResult(i, RC_CAMERA);
        } catch (Throwable e) {
            camTempPath = null;
            Toast.makeText(this, "Не удалось запустить камеру: " + e, Toast.LENGTH_LONG).show();
        }
    }

    private void openGallery() {
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            i.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(Intent.createChooser(i, "Выбрать фото"), RC_GALLERY);
        } catch (Throwable e) {
            Toast.makeText(this, "Не удалось открыть галерею: " + e, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        try {
            if (requestCode == RC_CAMERA) {
                String path = camTempPath;
                camTempPath = null;
                if (resultCode != RESULT_OK || path == null) {
                    if (path != null) new File(path).delete(); // снимок не сделан
                    return;
                }
                String saved = ChatImages.normalize(this, path);
                new File(path).delete(); // оригинал камеры не нужен — есть сжатая копия
                if (saved == null && data != null) {
                    // часть камер игнорирует EXTRA_OUTPUT и отдаёт миниатюру
                    // в data — сохраняем хотя бы её
                    Bitmap thumb = null;
                    if (data.getExtras() != null) {
                        try {
                            thumb = data.getExtras().getParcelable("data");
                        } catch (Throwable ignored) {
                        }
                    }
                    saved = ChatImages.saveBitmap(this, thumb);
                }
                onPhotoReady(saved);
            } else if (requestCode == RC_GALLERY) {
                if (resultCode != RESULT_OK || data == null) return;
                // мультивыбор: все выбранные из ClipData; одиночный — getData()
                if (data.getClipData() != null) {
                    android.content.ClipData clip = data.getClipData();
                    int failed = 0;
                    for (int k = 0; k < clip.getItemCount(); k++) {
                        Uri uri = clip.getItemAt(k).getUri();
                        if (uri == null || !pickGalleryImage(uri)) failed++;
                    }
                    if (failed > 0) Toast.makeText(this,
                            "Не удалось прочитать фото: " + failed, Toast.LENGTH_SHORT).show();
                } else if (data.getData() != null) {
                    pickGalleryImage(data.getData());
                }
            }
        } catch (Throwable e) {
            Toast.makeText(this, "Ошибка фото: " + e, Toast.LENGTH_LONG).show();
        }
    }

    /** Одно фото из галереи: скопировать, сжать, добавить к отправляемым. */
    private boolean pickGalleryImage(Uri uri) {
        try {
            String tmp = ChatImages.copyToTemp(this, uri);
            if (tmp == null) return false;
            String saved = ChatImages.normalize(this, tmp);
            new File(tmp).delete();
            onPhotoReady(saved);
            return saved != null;
        } catch (Throwable e) {
            return false;
        }
    }

    /** Фото приведено к компактному JPEG — прикрепить (только одно: новое
     * заменяет прежнее), показать превью. */
    private void onPhotoReady(String savedPath) {
        if (savedPath == null) {
            Toast.makeText(this, "Не удалось обработать фото", Toast.LENGTH_SHORT).show();
            return;
        }
        pendingImgs.clear();
        pendingImgs.add(savedPath);
        refreshPreview();
    }

    /** Превью отправляемых фото: последнее крупно, рядом счётчик. */
    private void refreshPreview() {
        if (pendingImgs.isEmpty()) {
            previewRow.setVisibility(View.GONE);
        } else {
            previewImg.setImageBitmap(ChatImages.decodeSampled(
                    pendingImgs.get(pendingImgs.size() - 1), ChatImages.THUMB_DIM));
            TextView caption = findViewById(R.id.preview_text);
            caption.setText(pendingImgs.size() == 1
                    ? "Фото прикреплено" : "Фото: " + pendingImgs.size());
            previewRow.setVisibility(View.VISIBLE);
        }
        updateSendEnabled();
    }

    /** Убрать превью и все прикреплённые фото (крестик в превью). */
    private void setPreview(String path) {
        pendingImgs.clear();
        if (path != null) pendingImgs.add(path);
        refreshPreview();
    }

    // ----- отправка -----

    /** Отправка: при переполнении 10 чатов сначала спросить про удаление старейшего. */
    private void send() {
        String text = input.getText().toString().trim();
        if (text.isEmpty() && pendingImgs.isEmpty()) return;
        try {
            if (chatId.isEmpty() && PhoneChats.load(this).length() >= PhoneChats.MAX_CHATS) {
                JSONArray chats = PhoneChats.load(this);
                JSONObject oldest = chats.optJSONObject(0);
                String name = oldest == null ? "Чат" : oldest.optString("title", "Чат");
                String oldestId = oldest == null ? "" : oldest.optString("id");
                pendingSendText = text;
                pendingSendImgs = new ArrayList<>(pendingImgs);
                new AlertDialog.Builder(this)
                        .setTitle("Лимит чатов")
                        .setMessage("Удалится чат \"" + name + "\". Продолжить?")
                        .setPositiveButton("Удалить", (d, w) -> {
                            PhoneChats.deleteChat(this, oldestId, null);
                            BridgeService.sendChatDeleted(oldestId);
                            doSend(pendingSendText, pendingSendImgs);
                            pendingSendText = null;
                            pendingSendImgs = null;
                        })
                        .setNegativeButton("Отмена", (d, w) -> {
                            pendingSendText = null;
                            pendingSendImgs = null;
                        })
                        .show();
                return;
            }
            doSend(text, new ArrayList<>(pendingImgs));
        } catch (Throwable e) {
            Toast.makeText(this, "Не удалось отправить: " + e, Toast.LENGTH_LONG).show();
        }
    }

    /** Создать чат при необходимости и отправить сообщение (с фото или без). */
    private void doSend(String text, List<String> imgs) {
        input.setText("");
        setPreview(null);
        hideKeyboard(); // отправили — клавиатура сворачивается, ответ видно сразу
        transientErrors.clear(); // новая отправка — старые ошибки неактуальны
        try {
            if (chatId.isEmpty()) {
                String seed = (text.isEmpty() ? "Фото" : text).replace('\n', ' ');
                JSONObject chat = PhoneChats.create(this, seed);
                chatId = chat.optString("id");
            }
            // текст фото-сообщения одинаков на телефоне и часах («Фото» + подпись),
            // чтобы мерж при синхронизации не плодил дублей
            String stored = imgs != null && !imgs.isEmpty()
                    ? "Фото" + (text.isEmpty() ? "" : "\n" + text)
                    : text;
            // ts путешествует с сообщением: дедуп на часах отличит его при синке
            long ts = System.currentTimeMillis();
            PhoneChats.appendMessage(this, chatId, "user", stored,
                    imgs == null || imgs.isEmpty() ? null : new JSONArray(imgs), ts);
            renderMessages();
            BridgeService.sendChatQuery(this, stored, chatId, imgs, ts);
        } catch (Throwable e) {
            Toast.makeText(this, "Не удалось отправить: " + e, Toast.LENGTH_LONG).show();
        }
    }

    /** Свернуть экранную клавиатуру и снять фокус с поля ввода. */
    private void hideKeyboard() {
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
            input.clearFocus();
        } catch (Throwable ignored) {
        }
    }

    // ----- лента сообщений -----

    /** Перерисовать сообщения открытого чата пузырями. */
    private void renderMessages() {
        try {
            msgBox.removeAllViews();
            JSONObject chat = chatId.isEmpty() ? null
                    : PhoneChats.find(PhoneChats.load(this), chatId);
            titleView.setText(chat == null ? "Новый чат" : chat.optString("title", "Чат"));
            JSONArray msgs = chat == null ? null : chat.optJSONArray("messages");
            for (int i = 0; msgs != null && i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                boolean user = "user".equals(m.optString("role"));
                String text = m.optString("text", "");
                JSONArray imgs = m.optJSONArray("imgs");
                if (imgs != null && imgs.length() > 0) {
                    // несколько фото — одним пузырём, подпись общая под ними
                    List<String> paths = new ArrayList<>();
                    for (int k = 0; k < imgs.length(); k++) {
                        String p = imgs.optString(k, "");
                        if (!p.isEmpty()) paths.add(p);
                    }
                    if (paths.isEmpty()) addBubble(text, user);
                    else addImagesBubble(paths, text, user);
                } else {
                    String img = m.optString("img", "");
                    if (img.isEmpty()) {
                        addBubble(text, user);
                    } else {
                        addImagesBubble(java.util.Collections.singletonList(img), text, user);
                    }
                }
            }
            // временные ошибки запроса — под сообщениями, в чат не пишутся
            for (int i = 0; i < transientErrors.size() && i < 3; i++) {
                addErrorRow(transientErrors.get(i));
            }
            msgScroll.post(() -> msgScroll.fullScroll(ScrollView.FOCUS_DOWN));
        } catch (Throwable ignored) {
        }
    }

    /** Красная строка ошибки под сообщениями (не сохраняется). */
    private void addErrorRow(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13.5f);
        tv.setTextColor(getColor(R.color.error));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(8);
        msgBox.addView(tv, p);
    }

    /** Один пузырь сообщения: пользовательские справа, ответы ИИ слева. */
    private void addBubble(String text, boolean user) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = dp(6);
        row.setLayoutParams(rowParams);

        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(15.5f);
        tv.setTextColor(getColor(user ? R.color.on_primary_container : R.color.on_surface));
        tv.setBackgroundResource(user ? R.drawable.bg_bubble_user : R.drawable.bg_bubble_ai);
        tv.setPadding(dp(14), dp(9), dp(14), dp(9));
        tv.setTextIsSelectable(true);

        View spacer = new View(this);
        LinearLayout.LayoutParams tvParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.78f);
        LinearLayout.LayoutParams spacerParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.22f);
        // пузырь пользователя прижат вправо: спейсер перед текстом
        if (user) {
            row.addView(spacer, spacerParams);
            row.addView(tv, tvParams);
        } else {
            row.addView(tv, tvParams);
            row.addView(spacer, spacerParams);
        }
        msgBox.addView(row);
    }

    /** Пузырь с фото: одна или несколько картинок столбиком + подпись,
     * по тапу — просмотр во весь экран. Все фото одного сообщения — в одном пузыре. */
    private void addImagesBubble(List<String> imgPaths, String text, boolean user) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = dp(6);
        row.setLayoutParams(rowParams);

        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.VERTICAL);
        bubble.setBackgroundResource(user ? R.drawable.bg_bubble_user : R.drawable.bg_bubble_ai);
        bubble.setPadding(dp(4), dp(4), dp(4), dp(4));

        // ширина фото — до 60% экрана, высота — до 300dp на каждое, пропорции сохраняем
        int maxW = Math.round(getResources().getDisplayMetrics().widthPixels * 0.6f);
        int maxH = dp(300);
        for (String imgPath : imgPaths) {
            Bitmap b = ChatImages.decodeSampled(imgPath, ChatImages.THUMB_DIM);
            if (b == null) continue;
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(b);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            float k = Math.min(1f, Math.min((float) maxW / b.getWidth(),
                    (float) maxH / b.getHeight()));
            LinearLayout.LayoutParams ivParams = new LinearLayout.LayoutParams(
                    Math.max(1, Math.round(b.getWidth() * k)),
                    Math.max(1, Math.round(b.getHeight() * k)));
            ivParams.setMargins(dp(4), dp(4), dp(4), dp(2));
            iv.setOnClickListener(v -> showImage(imgPath));
            bubble.addView(iv, ivParams);
        }
        if (text != null && !text.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText(text);
            tv.setTextSize(15.5f);
            tv.setTextColor(getColor(user ? R.color.on_primary_container : R.color.on_surface));
            tv.setTextIsSelectable(true);
            LinearLayout.LayoutParams tvParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            tvParams.setMargins(dp(10), dp(2), dp(10), dp(4));
            bubble.addView(tv, tvParams);
        }

        View spacer = new View(this);
        LinearLayout.LayoutParams bubbleParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.78f);
        LinearLayout.LayoutParams spacerParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.22f);
        // пузырь пользователя прижат вправо: спейсер перед пузырём
        if (user) {
            row.addView(spacer, spacerParams);
            row.addView(bubble, bubbleParams);
        } else {
            row.addView(bubble, bubbleParams);
            row.addView(spacer, spacerParams);
        }
        msgBox.addView(row);
    }

    /** Просмотр фото во весь экран (со скроллом для вертикальных снимков). */
    private void showImage(String imgPath) {
        try {
            Bitmap b = ChatImages.decodeSampled(imgPath, ChatImages.VIEW_DIM);
            if (b == null) {
                Toast.makeText(this, "Файл фото недоступен", Toast.LENGTH_SHORT).show();
                return;
            }
            ScrollView sc = new ScrollView(this);
            sc.setBackgroundColor(0xEE000000);
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(b);
            iv.setAdjustViewBounds(true);
            sc.addView(iv, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            android.app.Dialog d = new android.app.Dialog(this,
                    android.R.style.Theme_Black_NoTitleBar_Fullscreen);
            sc.setOnClickListener(v -> d.dismiss());
            iv.setOnClickListener(v -> d.dismiss());
            d.setContentView(sc);
            d.show();
        } catch (Throwable e) {
            Toast.makeText(this, "Не удалось открыть фото: " + e, Toast.LENGTH_LONG).show();
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
