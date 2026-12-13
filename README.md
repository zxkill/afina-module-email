# Почта для Афины

Модуль Gmail для Афины. Для подключения нужны только два значения: Google OAuth
Client ID и Client Secret. Redirect URI и публичный адрес не требуются — вход
возвращается в Афину на самом телефоне.

Установка доступна через «Возможности → Каталог модулей» в Афине Core 0.7.1 и
новее. GitHub Release содержит `module.zip` с DEX-кодом и подписанным манифестом.
Исходный `manifest.json` содержит метаданные сборки.

## Подключение

1. Откройте
   [Google Cloud Console → Credentials](https://console.cloud.google.com/apis/credentials).
2. **Create credentials → OAuth client ID → Application type: Desktop app**.
3. В [APIs & Services → Library](https://console.cloud.google.com/apis/library/gmail.googleapis.com)
   включите **Gmail API** для того же проекта.
4. Скопируйте Client ID и Client Secret.
5. В Афине: **Возможности → Интеграции → Почта** → вставьте оба значения →
   **Сохранить настройки** → **Подключить аккаунт** → разрешите доступ в браузере.
6. В **Google Auth Platform → Audience → Test users** добавьте свой Gmail, если
   приложение в статусе Testing.

Публичный HTTPS, туннель и проброс портов не нужны: браузер возвращает код на
`http://127.0.0.1:8091/v1/oauth/callback/dev.afina.email`, который слушает сама
Афина (loopback-редирект по RFC 8252). Client Secret хранится в ядре
зашифрованно, токены — тоже.

[Как собрать модуль](https://github.com/zxkill/afina-core/blob/main/docs/INTEGRATIONS.md)

[Полный контракт разработки модулей](https://github.com/zxkill/afina-core/blob/main/docs/MODULE_CONTRACT.md)

## Что нового

В версии 0.2.4 настройки объясняют, где взять Client ID и Secret, и больше не
просят Redirect URI. `email.list` возвращает до 20 сообщений; пустой ящик даёт
`messages: []`. При ошибке Gmail модуль возвращает отказ. Удаление и возврат
писем не повторяются автоматически.
