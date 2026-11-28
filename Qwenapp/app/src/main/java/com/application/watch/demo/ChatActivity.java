package com.application.watch.demo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Экран чата с ИИ на телефоне: печать текста, отправка, история прошлых
 * сообщений и выбор чата долгим нажатием на значок чатов в шапке.
 * Оформление — MD3: кремовый фон, пузыри пользователя в терракотовом
 * контейнере, ответы слева на сером контейнере.
 */
public class ChatActivity extends Activity implements BridgeService.ChatsListener {

    private LinearLayout msgBox;
    private ScrollView msgScroll;
    private EditText input;
    private TextView titleView;
    private String chatId = ""; // пусто — новый чат, создаётся при первой отправке
    private String pendingSendText; // текст, ждущий подтверждения удаления старого чата

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            setContentView(R.layout.activity_chat);
            msgBox = findViewById(R.id.msg_box);
            msgScroll = findViewById(R.id.msg_scroll);
            input = findViewById(R.id.input);
            titleView = findViewById(R.id.chat_title);

            findViewById(R.id.btn_back).setOnClickListener(v -> finish());

            // значок чатов: короткое и долгое нажатие открывают список чатов
            View chats = findViewById(R.id.btn_chats);
            chats.setOnClickListener(v -> showChatPicker());
            chats.setOnLongClickListener(v -> {
                showChatPicker();
                return true;
            });

            findViewById(R.id.btn_send).setOnClickListener(v -> send());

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
                    findViewById(R.id.btn_send).setEnabled(s.toString().trim().length() > 0);
                }
            });
            findViewById(R.id.btn_send).setEnabled(false);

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
    }

    @Override
    protected void onStop() {
        super.onStop();
        BridgeService.setChatsListener(null);
    }

    /** Пришёл ответ/обновление чатов — перерисовываем открытый чат. */
    @Override
    public void onChatsChanged() {
        runOnUiThread(this::renderMessages);
    }

    /** Открыть чат по id (пустой id — новый чат). */
    private void openChat(String id) {
        chatId = id == null ? "" : id;
        if (!chatId.isEmpty()) {
            JSONObject chat = PhoneChats.find(PhoneChats.load(this), chatId);
            if (chat == null) chatId = ""; // чат исчез — начинаем новый
        }
        renderMessages();
    }

    /** Список чатов: «Новый чат» + существующие (свежие сверху), долгое нажатие на значок. */
    private void showChatPicker() {
        try {
            JSONArray chats = PhoneChats.load(this);
            // в хранилище старые в начале — показываем наоборот, как на часах
            JSONArray ordered = new JSONArray();
            for (int i = chats.length() - 1; i >= 0; i--) ordered.put(chats.opt(i));
            String[] titles = new String[ordered.length() + 1];
            String[] ids = new String[ordered.length() + 1];
            titles[0] = "Новый чат";
            ids[0] = "";
            for (int i = 0; i < ordered.length(); i++) {
                JSONObject c = ordered.optJSONObject(i);
                titles[i + 1] = c == null ? "Чат" : c.optString("title", "Чат");
                ids[i + 1] = c == null ? "" : c.optString("id");
            }
            new AlertDialog.Builder(this)
                    .setTitle("Чаты")
                    .setItems(titles, (d, which) -> openChat(ids[which]))
                    .setNegativeButton("Отмена", null)
                    .show();
        } catch (Throwable e) {
            Toast.makeText(this, "Не удалось открыть список: " + e, Toast.LENGTH_LONG).show();
        }
    }

    /** Отправка: при переполнении 10 чатов сначала спросить про удаление старейшего. */
    private void send() {
        String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        try {
            if (chatId.isEmpty() && PhoneChats.load(this).length() >= PhoneChats.MAX_CHATS) {
                JSONArray chats = PhoneChats.load(this);
                JSONObject oldest = chats.optJSONObject(0);
                String name = oldest == null ? "Чат" : oldest.optString("title", "Чат");
                String oldestId = oldest == null ? "" : oldest.optString("id");
                pendingSendText = text;
                new AlertDialog.Builder(this)
                        .setTitle("Лимит чатов")
                        .setMessage("Удалится чат \"" + name + "\". Продолжить?")
                        .setPositiveButton("Удалить", (d, w) -> {
                            PhoneChats.deleteChat(this, oldestId, null);
                            doSend(pendingSendText);
                            pendingSendText = null;
                        })
                        .setNegativeButton("Отмена", (d, w) -> pendingSendText = null)
                        .show();
                return;
            }
            doSend(text);
        } catch (Throwable e) {
            Toast.makeText(this, "Не удалось отправить: " + e, Toast.LENGTH_LONG).show();
        }
    }

    /** Создать чат при необходимости и отправить сообщение. */
    private void doSend(String text) {
        input.setText("");
        try {
            if (chatId.isEmpty()) {
                JSONObject chat = PhoneChats.create(this, text);
                chatId = chat.optString("id");
            }
            PhoneChats.appendMessage(this, chatId, "user", text);
            renderMessages();
            BridgeService.sendChatQuery(this, text, chatId);
        } catch (Throwable e) {
            Toast.makeText(this, "Не удалось отправить: " + e, Toast.LENGTH_LONG).show();
        }
    }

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
                addBubble(m.optString("text", ""), user);
            }
            msgScroll.post(() -> msgScroll.fullScroll(ScrollView.FOCUS_DOWN));
        } catch (Throwable ignored) {
        }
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

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
