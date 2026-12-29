# AIWatch

**ИИ-ассистент для часов VelaOS (Mi Band 10 / 11): часы печатают — телефон думает.**

[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
![VelaOS](https://img.shields.io/badge/watch-VelaOS%20quick%20app-ff6b3d)
![Android](https://img.shields.io/badge/phone-Android%205.0%2B-3ddc84)

![AIWatch — карточка обновления](docs/card.png)

AIWatch — это пара приложений: **quick app для часов** на VelaOS и **Android-приложение-мост**.
На часах нет интернета, поэтому весь интеллект живёт в телефоне: часы дают клавиатуру,
список чатов и экран переписки, телефон держит связь с моделью по OpenAI-совместимому API
(по умолчанию — Google Gemini) и синхронизирует историю чатов в обе стороны.

*English: AIWatch is an AI assistant for Xiaomi VelaOS smart bands (Mi Band 10/11) with an
Android bridge app — a VelaOS quick app with a QWERTY keyboard and chat UI on the watch,
plus a phone app that talks to an OpenAI-compatible LLM API and syncs chats over the
Xiaomi Wearable SDK (Mi Fitness / Notify for Xiaomi).*

## Возможности

**На часах**

- Клавиатура: лента QWERTY / ЙЦУКЕН (листается вбок), квадратные клавиши, нижний ряд
  `en/ru · пробел · стереть`, переключатель `123 / abc` и панель цифр и знаков (9 рядов по 3).
- Долгое нажатие на «стереть» — очистить всё поле; пустая отправка открывает текущий чат.
- Окно ввода на 3 строки с переносами по реальной ширине шрифта часов.
- Список чатов: до 10 чатов, кнопка обновления (запросить чаты с телефона), «+» — новый чат,
  долгое нажатие — удалить.
- Экран чата: сообщения с переносами и автопрокруткой, статус «Печатает…» и промежуточные
  статусы модели, повтор запроса при потере связи.

**На телефоне**

- Настройки нейросети: Base URL, модель, API-ключ, Thinking level (по умолчанию / low / medium / high),
  системный промт, проверка подключения.
- Настройки приложения: язык (русский / English), выбор моста — **Mi Fitness** или **Notify for Xiaomi**.
- Экран чата: пузыри сообщений, до 5 фото в сообщении (камера или галерея), ошибки красной строкой.
- Названия чатов придумывает ИИ (2–5 слов), в списке показывается только название.
- Журнал диагностики на главном экране.

## Как это работает

```mermaid
flowchart LR
    subgraph WATCH["Часы · VelaOS quick app"]
        KB["Клавиатура · список чатов · экран чата"]
        ST[("storage: chats")]
    end
    subgraph PHONE["Телефон · BridgeService"]
        BR["Мост Xiaomi Wearable SDK"]
        PC[("chats.json · tombstones")]
        SEC["SecretStore: ключ API"]
    end
    API["LLM API · OpenAI-совместимый"]
    KB <-->|"interconnect · JSON"| BR
    BR <-->|"HTTPS"| API
```

1. Пользователь печатает вопрос на часах и жмёт отправку.
2. Часы шлют телефону `query` (текст, последние 10 сообщений истории, `chatId`).
3. Телефон вызывает выбранный API и присылает `status` / `answer` / `error`.
4. Ответ дописывается в чат на обоих устройствах; чаты синхронизируются (`chat-update`,
   `chat-delete`, `chat-title`, `sync-request`).

Пара связывается по совпадению package id (`com.application.watch.demo`) — часы и телефон
это два приложения с одним package. Подробности протокола и особенности VelaOS —
в [docs/DEVNOTES.md](docs/DEVNOTES.md).

## Структура репозитория

| Путь | Что это |
|---|---|
| `NOW VERSION/QwenMFBoost/` | Quick app часов (VelaOS): `src/app.ux` — состояние, синхронизация, переносы текста; `src/pages/chats` — список чатов; `src/pages/index` — клавиатура и отправка; `src/pages/detail` — экран чата |
| `NOW VERSION/QwenappMF/` | Android-приложение-мост (Java, без appcompat): `BridgeService`, `MainActivity`, `ChatActivity`, `SettingsActivity`, `PhoneChats`, `ChatImages`, `SecretStore` … |
| `NOW VERSION/QwenappMF/sdk-patch/d.java` | Исходник переписанного класса Xiaomi Wearable SDK (см. «Мосты» в DEVNOTES) |
| `OLD VERSIONS/` | Архив старых версий (Notify-ветка) |
| `docs/` | Картинки и [заметки по разработке](docs/DEVNOTES.md) |

## Сборка

### Часы (VelaOS quick app)

Нужны Node.js и `aiot-toolkit` (ставится через `npm install`). Для release-сборки нужен ключ
подписи в `NOW VERSION/QwenMFBoost/sign/release/` — в репозиторий он не входит (AIoT IDE
создаёт его сама при первой сборке).

```bash
cd "NOW VERSION/QwenMFBoost"
npm install
npx aiot build     # debug   → dist/com.application.watch.demo.debug.<version>.rpk
npx aiot release   # release → dist/com.application.watch.demo.release.<version>.rpk
```

### Телефон (Android)

Нужны JDK 17 и Android SDK (compileSdk 34, buildTools 34.0.0).

```bash
cd "NOW VERSION/QwenappMF"
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew assembleRelease
# → app/build/outputs/apk/release/app-release.apk
```

Release-подпись задаётся локально в `NOW VERSION/QwenappMF/keystore.properties` (файл в
`.gitignore`, в репозиторий не входит):

```properties
storeFile=../release.jks
storePassword=…
keyAlias=…
keyPassword=…
```

Без `keystore.properties` собирается неподписанный release; debug-сборка использует
стандартный debug-ключ Android.

> `versionName` синхронизирована между платформами (сейчас 3.2.3), `versionCode` у каждой
> свой (часы — 119, Android — 54) и растёт при каждой установке поверх.

## Установка и настройка

1. **Часы:** установить `.rpk` через AIoT IDE или Vela-приложение.
2. **Телефон:** установить APK. При установке Google Play Защита может предупреждать о
   самоподписанном приложении — это нормально, «Всё равно установить».
3. В настройках телефона указать Base URL, модель и API-ключ (по умолчанию — Gemini через
   OpenAI-совместимый эндпоинт), при желании — Thinking level и системный промт.
4. Выбрать мост — **Mi Fitness** или **Notify for Xiaomi** — тот, в котором подключён браслет.
5. На MIUI разрешить автозапуск и снять ограничения батареи, иначе сервис-мост может уснуть.
   Журнал на главном экране телефона подскажет, что происходит.

## Приватность

- API-ключ хранится только на телефоне: `SecretStore` (Android Keystore, AES-GCM на Android 6+;
  на Android 5.x — отдельный файл настроек), исключён из резервных копий.
- Чаты хранятся локально: `filesDir/chats.json` на телефоне и `@system.storage` на часах.
- Часы не имеют доступа в интернет — все запросы идут через телефон на указанный вами Base URL.
  Никакой телеметрии и сторонних серверов.

## Лицензия

[MIT](LICENSE) — делайте что хотите, ссылка на автора приветствуется.

**Сторонние компоненты.** В `NOW VERSION/QwenappMF/app/libs/` лежит `xms-wearable-lib_1.4_release.aar` —
проприетарная библиотека Xiaomi Wearable SDK с патчем (см. `sdk-patch/d.java`), необходимая
для связи с Mi Fitness / Notify for Xiaomi. Она принадлежит Xiaomi и **не** покрывается
лицензией MIT; если используете проект в своих целях, учитывайте это.

---

Подробные заметки по разработке: [docs/DEVNOTES.md](docs/DEVNOTES.md) · Telegram: [@FvovFt](https://t.me/FvovFt)
