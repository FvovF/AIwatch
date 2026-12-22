package com.application.watch.demo;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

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
 * Оформление использует нейтральные поверхности и синий акцент; вопросы
 * пользователя справа, ответы ассистента слева.
 */
public class ChatActivity extends Activity
        implements BridgeService.ChatsListener, BridgeService.ErrorListener {

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(L10n.wrap(base));
    }

    private static final int RC_CAMERA = 11;
    private static final int RC_GALLERY = 12;
    private static final int MAX_PENDING_IMAGES = 5;

    private Dialog chatSheet; // открытая шторка списка чатов

    private LinearLayout msgBox;
    private ScrollView msgScroll;
    private EditText input;
    private TextView titleView;
    private View previewRow;
    private ImageView previewImg;
    private View bottomGlow;
    private boolean feedEmpty;
    private String chatId = ""; // пусто — новый чат, создаётся при первой отправке
    private String pendingSendText; // текст, ждущий подтверждения удаления старого чата
    private List<String> pendingSendImgs; // фото, ждущие того же подтверждения
    private final List<String> pendingImgs = new ArrayList<>(); // фото к отправке (одно и больше)
    private String camTempPath; // файл, переданный камере под снимок
    private final List<String> transientErrors = new ArrayList<>(); // ошибки запроса
    private boolean lengthWarned; // уже предупредили о лимите длины
    private int lastShownRows; // сколько строк ленты уже показано — анимируем только новые
    private boolean launchNext; // следующая отрисовка — только что отправленное сообщение
    private ObjectAnimator[] typingAnims; // пульс точек «ИИ печатает»

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            setContentView(R.layout.activity_chat);
            UiStyle.apply(this, 840);
            msgBox = findViewById(R.id.msg_box);
            msgScroll = findViewById(R.id.msg_scroll);
            input = findViewById(R.id.input);
            titleView = findViewById(R.id.chat_title);
            previewRow = findViewById(R.id.preview_row);
            previewImg = findViewById(R.id.preview_img);
            bottomGlow = findViewById(R.id.bottom_glow);

            findViewById(R.id.btn_back).setOnClickListener(v -> finish());

            // значок чатов: короткое и долгое нажатие открывают список чатов
            View chats = findViewById(R.id.btn_chats);
            chats.setOnClickListener(v -> showChatPicker());
            chats.setOnLongClickListener(v -> {
                showChatPicker();
                return true;
            });

            // нажатие: кнопка сжимается и распрямляется, потом отправка
            findViewById(R.id.btn_send).setOnClickListener(v -> {
                v.animate().scaleX(0.85f).scaleY(0.85f).setDuration(70)
                        .withEndAction(() -> v.animate()
                                .scaleX(1f).scaleY(1f).setDuration(130).start())
                        .start();
                send();
            });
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
                    updateGlow();
                    int len = s.toString().length();
                    if (len >= PhoneChats.MAX_TEXT && !lengthWarned) {
                        lengthWarned = true;
                        Toast.makeText(ChatActivity.this,
                                getResources().getQuantityString(R.plurals.max_len,
                                        PhoneChats.MAX_TEXT, PhoneChats.MAX_TEXT),
                                Toast.LENGTH_SHORT).show();
                    } else if (len < PhoneChats.MAX_TEXT) {
                        lengthWarned = false;
                    }
                }
            });
            updateSendEnabled();

            openChat(getIntent().getStringExtra("chatId"));
        } catch (Throwable e) {
            Toast.makeText(this, getString(R.string.err_open_chat, e), Toast.LENGTH_LONG).show();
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
        // шторка списка чатов привязана к окну — закрываем, чтобы не течь
        if (chatSheet != null) {
            try {
                chatSheet.dismiss();
            } catch (Throwable ignored) {
            }
            chatSheet = null;
        }
        stopTypingAnim(); // пульс точек не должен переживать экран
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
        View btn = findViewById(R.id.btn_send);
        boolean enabled =
                input.getText().toString().trim().length() > 0 || !pendingImgs.isEmpty();
        if (enabled && !btn.isEnabled()) {
            // появилась отправка — кнопка слегка «подпрыгивает»
            btn.animate().scaleX(1.18f).scaleY(1.18f).setDuration(90)
                    .withEndAction(() -> btn.animate()
                            .scaleX(1f).scaleY(1f).setDuration(110).start())
                    .start();
        }
        btn.setEnabled(enabled);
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
        lastShownRows = 0; // открыли другой чат — лента отыгрывает появление заново
        renderMessages();
    }

    /** Список чатов: «Новый чат» + существующие (свежие сверху) + «Удалить чат…». */
    private void showChatPicker() {
        showChatSheet(false);
    }

    /** Список чатов. В режиме удаления по тапу запрашивает подтверждение. */
    private void showChatSheet(final boolean deleteMode) {
        try {
            if (chatSheet != null) {
                chatSheet.dismiss(); // шторка не должна наслаиваться сама на себя
                chatSheet = null;
            }
            JSONArray chats = PhoneChats.load(this);
            if (deleteMode && chats.length() == 0) {
                Toast.makeText(this, getString(R.string.no_chats), Toast.LENGTH_SHORT).show();
                return;
            }
            // в хранилище старые в начале — показываем наоборот, как на часах
            JSONArray ordered = new JSONArray();
            for (int i = chats.length() - 1; i >= 0; i--) ordered.put(chats.opt(i));

            Dialog d = new Dialog(this);
            chatSheet = d;
            d.setContentView(R.layout.chat_sheet);
            Window w = d.getWindow();
            if (w != null) {
                w.setBackgroundDrawableResource(android.R.color.transparent);
                w.setGravity(Gravity.BOTTOM);
                w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                        Math.round(getResources().getDisplayMetrics().heightPixels * 0.75f));
                w.setWindowAnimations(R.style.SheetAnim); // плавный выезд снизу
            }
            ((TextView) d.findViewById(R.id.sheet_title))
                    .setText(deleteMode ? getString(R.string.delete_which_chat)
                            : getString(R.string.chats));
            d.findViewById(R.id.sheet_close).setOnClickListener(v -> d.dismiss());
            d.findViewById(R.id.row_new_chat)
                    .setVisibility(deleteMode ? View.GONE : View.VISIBLE);
            d.findViewById(R.id.row_new_chat).setSelected(chatId.isEmpty());
            d.findViewById(R.id.new_chat_selected)
                    .setVisibility(chatId.isEmpty() ? View.VISIBLE : View.GONE);
            // «Новый чат»: пустой id начинает новый чат
            d.findViewById(R.id.row_new_chat).setOnClickListener(v -> {
                d.dismiss();
                openChat("");
            });
            d.findViewById(R.id.sheet_section)
                    .setVisibility(deleteMode ? View.GONE : View.VISIBLE);
            d.findViewById(R.id.row_delete)
                    .setVisibility(deleteMode ? View.GONE : View.VISIBLE);
            d.findViewById(R.id.row_delete).setOnClickListener(v -> {
                d.dismiss();
                showChatSheet(true);
            });

            LinearLayout list = d.findViewById(R.id.sheet_list);
            for (int i = 0; i < ordered.length(); i++) {
                JSONObject c = ordered.optJSONObject(i);
                final String id = c == null ? "" : c.optString("id");
                final String title = c == null ? getString(R.string.chat_default)
                        : c.optString("title", getString(R.string.chat_default));
                boolean selected = !id.isEmpty() && id.equals(chatId);
                TextView tv = new TextView(this);
                tv.setText(title);
                tv.setTextSize(16);
                tv.setMaxLines(2);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                tv.setMinHeight(dp(56));
                tv.setGravity(Gravity.CENTER_VERTICAL);
                tv.setFocusable(true);
                tv.setSelected(selected);
                tv.setTextColor(ContextCompat.getColor(this,
                        selected ? R.color.on_primary_container : R.color.on_surface));
                tv.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
                if (selected) {
                    tv.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_check, 0);
                    tv.setCompoundDrawablePadding(dp(12));
                    tv.setContentDescription(getString(R.string.current_chat_description, title));
                }
                tv.setPadding(dp(16), dp(14), dp(16), dp(14));
                tv.setBackgroundResource(R.drawable.bg_chat_row);
                tv.setOnClickListener(v -> {
                    d.dismiss();
                    if (deleteMode) confirmDelete(id, title);
                    else openChat(id);
                });
                LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
                rowParams.topMargin = dp(8);
                list.addView(tv, rowParams);
            }
            d.show();
        } catch (Throwable e) {
            Toast.makeText(this, getString(R.string.err_open_list, e), Toast.LENGTH_LONG).show();
        }
    }

    private void confirmDelete(String id, String name) {
        if (id == null || id.isEmpty()) return;
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.delete))
                .setMessage(getString(R.string.delete_confirm, name))
                .setPositiveButton(getString(R.string.delete), (d, w) -> {
                    PhoneChats.deleteChat(this, id, null);
                    BridgeService.sendChatDeleted(id);
                    if (id.equals(chatId)) chatId = "";
                    renderMessages();
                    // фото удалённого чата больше не нужны
                    new Thread(() -> PhoneChats.cleanupImages(this), "img-cleanup").start();
                })
                .setNegativeButton(getString(R.string.cancel), null)
                .show();
    }

    // ----- фото: выбор, превью, отправка -----

    /** 📎: источник фото — камера или галерея. */
    private void pickImageSource() {
        try {
            new AlertDialog.Builder(this)
                    .setTitle(getString(R.string.photo))
                    .setItems(new String[]{getString(R.string.take_photo),
                            getString(R.string.from_gallery)}, (d, which) -> {
                        if (which == 0) openCamera();
                        else openGallery();
                    })
                    .show();
        } catch (Throwable e) {
            Toast.makeText(this, getString(R.string.err_pick_photo, e), Toast.LENGTH_LONG).show();
        }
    }

    /** Камера снимает сразу в файл через CameraFilesProvider (EXTRA_OUTPUT). */
    private void openCamera() {
        if (!canAddImages()) return;
        try {
            Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            if (i.resolveActivity(getPackageManager()) == null) {
                Toast.makeText(this, getString(R.string.camera_not_found), Toast.LENGTH_SHORT).show();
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
            Toast.makeText(this, getString(R.string.err_start_camera, e), Toast.LENGTH_LONG).show();
        }
    }

    private void openGallery() {
        if (!canAddImages()) return;
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(Intent.createChooser(i, getString(R.string.pick_photo)), RC_GALLERY);
        } catch (Throwable e) {
            Toast.makeText(this, getString(R.string.err_open_gallery, e), Toast.LENGTH_LONG).show();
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
                    int available = MAX_PENDING_IMAGES - pendingImgs.size();
                    int count = Math.min(clip.getItemCount(), available);
                    for (int k = 0; k < count; k++) {
                        Uri uri = clip.getItemAt(k).getUri();
                        if (uri == null || !pickGalleryImage(uri)) failed++;
                    }
                    if (failed > 0) Toast.makeText(this,
                            getString(R.string.err_read_photos, failed), Toast.LENGTH_SHORT).show();
                    if (clip.getItemCount() > available) showImageLimit();
                } else if (data.getData() != null) {
                    pickGalleryImage(data.getData());
                }
            }
        } catch (Throwable e) {
            Toast.makeText(this, getString(R.string.err_photo, e), Toast.LENGTH_LONG).show();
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

    /** Фото приведено к компактному JPEG — добавить к отправляемым (до пяти). */
    private void onPhotoReady(String savedPath) {
        if (savedPath == null) {
            Toast.makeText(this, getString(R.string.err_process_photo), Toast.LENGTH_SHORT).show();
            return;
        }
        if (pendingImgs.size() >= MAX_PENDING_IMAGES) {
            new File(savedPath).delete();
            showImageLimit();
            return;
        }
        pendingImgs.add(savedPath);
        refreshPreview();
    }

    private boolean canAddImages() {
        if (pendingImgs.size() < MAX_PENDING_IMAGES) return true;
        showImageLimit();
        return false;
    }

    private void showImageLimit() {
        Toast.makeText(this, getResources().getQuantityString(R.plurals.max_photos,
                        MAX_PENDING_IMAGES, MAX_PENDING_IMAGES),
                Toast.LENGTH_SHORT).show();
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
                    ? getString(R.string.photo_attached)
                    : getString(R.string.photos_count, pendingImgs.size()));
            previewRow.setVisibility(View.VISIBLE);
            animateIn(previewRow, 0, 14, 200); // превью плавно въезжает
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
                String name = oldest == null ? getString(R.string.chat_default)
                        : oldest.optString("title", getString(R.string.chat_default));
                String oldestId = oldest == null ? "" : oldest.optString("id");
                pendingSendText = text;
                pendingSendImgs = new ArrayList<>(pendingImgs);
                new AlertDialog.Builder(this)
                        .setTitle(getString(R.string.chats_limit))
                        .setMessage(getString(R.string.chats_limit_msg, name))
                        .setPositiveButton(getString(R.string.delete), (d, w) -> {
                            PhoneChats.deleteChat(this, oldestId, null);
                            BridgeService.sendChatDeleted(oldestId);
                            doSend(pendingSendText, pendingSendImgs);
                            pendingSendText = null;
                            pendingSendImgs = null;
                        })
                        .setNegativeButton(getString(R.string.cancel), (d, w) -> {
                            pendingSendText = null;
                            pendingSendImgs = null;
                        })
                        .show();
                return;
            }
            doSend(text, new ArrayList<>(pendingImgs));
        } catch (Throwable e) {
            Toast.makeText(this, getString(R.string.err_send, e), Toast.LENGTH_LONG).show();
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
            launchNext = true; // сообщение отправлено — пусть «вылетит» из поля ввода
            renderMessages();
            BridgeService.sendChatQuery(this, stored, chatId, imgs, ts);
        } catch (Throwable e) {
            Toast.makeText(this, getString(R.string.err_send, e), Toast.LENGTH_LONG).show();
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
            stopTypingAnim(); // точки прошлой отрисовки больше не нужны
            JSONObject chat = chatId.isEmpty() ? null
                    : PhoneChats.find(PhoneChats.load(this), chatId);
            titleView.setText(chat == null ? getString(R.string.new_chat)
                    : chat.optString("title", getString(R.string.chat_default)));
            JSONArray msgs = chat == null ? null : chat.optJSONArray("messages");
            // Свечение показываем, пока в пустом чате нет ошибок.
            feedEmpty = (msgs == null || msgs.length() == 0) && transientErrors.isEmpty();
            if (msgs == null || msgs.length() == 0) {
                addEmptyState();
            }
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
            // ответ ещё не пришёл — под сообщениями пульсируют три точки
            if (transientErrors.isEmpty() && isAwaitingReply(msgs)) {
                addTypingIndicator();
            }
            // новые строки ленты мягко всплывают, старые не дёргаются
            int total = msgBox.getChildCount();
            int from = Math.min(lastShownRows, total);
            int dy = launchNext ? dp(26) : dp(14); // отправленное летит из поля ввода
            long dur = launchNext ? 260 : 200;
            for (int i = from; i < total; i++) {
                animateIn(msgBox.getChildAt(i), Math.min(i - from, 6) * 45L, dy, dur);
            }
            launchNext = false;
            lastShownRows = total;
            updateGlow();
            // при добавлении прокручиваем плавно, при открытии чата — сразу
            final boolean smooth = from > 0;
            msgScroll.post(() -> {
                if (smooth) msgScroll.smoothScrollTo(0, msgBox.getHeight());
                else msgScroll.fullScroll(ScrollView.FOCUS_DOWN);
            });
        } catch (Throwable ignored) {
        }
    }

    /** Красная строка ошибки под сообщениями (не сохраняется). */
    private void addErrorRow(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13.5f);
        tv.setTextColor(ContextCompat.getColor(this, R.color.error));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(8);
        msgBox.addView(tv, p);
    }

    /** Ответ ещё не пришёл: последнее сообщение — пользовательское, свежее
     * (не старше двух минут) и ошибок нет. */
    private boolean isAwaitingReply(JSONArray msgs) {
        try {
            if (msgs == null || msgs.length() == 0) return false;
            JSONObject last = msgs.optJSONObject(msgs.length() - 1);
            if (last == null || !"user".equals(last.optString("role"))) return false;
            long ts = last.optLong("ts");
            return ts > 0 && System.currentTimeMillis() - ts < 120_000L;
        } catch (Throwable e) {
            return false;
        }
    }

    /** «ИИ печатает»: белая карточка с тремя пульсирующими точками слева. */
    private void addTypingIndicator() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = dp(6);
        row.setLayoutParams(rowParams);

        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.HORIZONTAL);
        bubble.setBackgroundResource(R.drawable.bg_bubble_ai);
        bubble.setPadding(dp(14), dp(10), dp(14), dp(10));

        typingAnims = new ObjectAnimator[3];
        for (int i = 0; i < 3; i++) {
            View dot = new View(this);
            LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dp(7), dp(7));
            dotParams.setMargins(dp(3), 0, dp(3), 0);
            dot.setBackgroundResource(R.drawable.bg_typing_dot);
            bubble.addView(dot, dotParams);
            // каждая точка дышит со своим сдвигом — волна слева направо
            ObjectAnimator a = ObjectAnimator.ofFloat(dot, "alpha", 0.25f, 1f);
            a.setDuration(420);
            a.setRepeatCount(ValueAnimator.INFINITE);
            a.setRepeatMode(ValueAnimator.REVERSE);
            a.setStartDelay(i * 150L);
            a.start();
            typingAnims[i] = a;
        }

        row.addView(bubble, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 0.85f));
        msgBox.addView(row);
    }

    /** Остановить пульс точек (вьюхи уходят — аниматоры не должны течь). */
    private void stopTypingAnim() {
        if (typingAnims != null) {
            for (ObjectAnimator a : typingAnims) {
                try {
                    a.cancel();
                } catch (Throwable ignored) {
                }
            }
            typingAnims = null;
        }
    }

    private void updateGlow() {
        if (bottomGlow == null || input == null) return;
        boolean empty = feedEmpty && input.getText().toString().trim().isEmpty();
        bottomGlow.setVisibility(empty ? View.VISIBLE : View.GONE);
    }

    /** Пустой чат объясняет, что вопрос можно отправить и с телефона, и с часов. */
    private void addEmptyState() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView hello = new TextView(this);
        hello.setText(getString(R.string.hello_empty));
        hello.setTextSize(23);
        hello.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        hello.setTextColor(ContextCompat.getColor(this, R.color.on_surface));
        LinearLayout.LayoutParams helloParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        helloParams.topMargin = dp(112);
        helloParams.gravity = Gravity.CENTER_HORIZONTAL;
        box.addView(hello, helloParams);

        TextView hint = new TextView(this);
        hint.setText(getString(R.string.empty_chat_hint));
        hint.setTextSize(14);
        hint.setTextColor(ContextCompat.getColor(this, R.color.on_surface_variant));
        hint.setGravity(Gravity.CENTER);
        hint.setMaxWidth(dp(280));
        LinearLayout.LayoutParams hintParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        hintParams.topMargin = dp(8);
        hintParams.gravity = Gravity.CENTER_HORIZONTAL;
        box.addView(hint, hintParams);

        msgBox.addView(box, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    /** Сообщение пользователя — компактный акцентный пузырь справа, ответ — текст слева. */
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
        tv.setTextSize(16);
        tv.setLineSpacing(dp(4), 1f);
        tv.setTextColor(ContextCompat.getColor(this, user ? R.color.on_primary_container : R.color.on_surface));
        if (user) {
            tv.setBackgroundResource(R.drawable.bg_bubble_user);
            tv.setPadding(dp(14), dp(9), dp(14), dp(9));
        } else {
            tv.setPadding(0, dp(4), 0, dp(4));
        }
        tv.setTextIsSelectable(true);

        if (user) {
            // пузырь пользователя прижат вправо: спейсер перед текстом
            View spacer = new View(this);
            LinearLayout.LayoutParams tvParams = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.78f);
            LinearLayout.LayoutParams spacerParams = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.22f);
            row.addView(spacer, spacerParams);
            row.addView(tv, tvParams);
        } else {
            // ответ ИИ — на всю ширину, без пузыря
            row.addView(tv, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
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
            tv.setTextSize(16);
            tv.setLineSpacing(dp(4), 1f);
            tv.setTextColor(ContextCompat.getColor(this, user ? R.color.on_primary_container : R.color.on_surface));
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
                Toast.makeText(this, getString(R.string.photo_unavailable), Toast.LENGTH_SHORT).show();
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
            Toast.makeText(this, getString(R.string.err_show_photo, e), Toast.LENGTH_LONG).show();
        }
    }

    /** Мягкое появление вью: снизу на dyDp + проявление за duration. */
    private void animateIn(View v, long delay, int dyDp, long duration) {
        if (v == null) return;
        try {
            v.setAlpha(0f);
            v.setTranslationY(dp(dyDp));
            v.animate().alpha(1f).translationY(0f)
                    .setDuration(duration)
                    .setStartDelay(delay)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.4f))
                    .start();
        } catch (Throwable ignored) {
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
