# AGENTS.md — afina-module-email

Модуль Gmail для AFINA Core. Работает через Google OAuth, отдельный от ядра.
Владеет инструментами чтения/сводки/удаления почты.

## Что важно

- `manifest.json`: id `dev.afina.email`, version `0.6.1`, `minServerVersion`
  `0.7.12`, entryPoint `dev.afina.modules.email.EntryPoint`.
- Инструменты: `email.list`, `email.summary`, `email.cleanup`, `email.read`,
  `email.mark_read`, `email.delete`, `email.untrash`. `email.cleanup` — единственный
  путь чистки: строит список и показывает подтверждение с кнопками; голосом
  читается только короткая фраза.
- «Новые письма»: модуль хранит в `ModuleHost.storage` отметку последней
  проверки и id показанных писем. Gmail-флаг `UNREAD` при этом не меняется:
  письма остаются непрочитанными в Gmail. `email.mark_read` — только по явной
  просьбе пользователя.
- Триггеры: `email.summary` («почта», «сводка почты», «проверь почту», «что
  нового в почте», «новые письма») и `email.list` («письма», «последние
  письма»). Фразы только в манифесте.
- OAuth: `EmailModule` использует `ModuleHost.oauth` (`OAuthService`). Client ID
  и Client Secret задаются в настройках модуля, а не в коде. Redirect URI по
  умолчанию — loopback `http://127.0.0.1:8091/v1/oauth/callback/dev.afina.email`
  (RFC 8252), поэтому Google-клиент создаётся типа **Desktop app**, а публичный
  HTTPS-адрес не нужен. В настройках модуля есть ссылки на создание клиента,
  включение Gmail API и Test users. Токены хранятся ядром в зашифрованном виде;
  в Git их быть не должно.
- Без авторизации инструменты возвращают «Недостаточно прав» — это ожидаемо.
  OAuth-подключение выполняется из панели: «Возможности → Интеграции → Почта».
- Не добавляй почтовые фразы, таблицы или сервисы в ядро.

## Документация

1. `README.md` этого репозитория.
2. `afina-core/docs/MODULE_CONTRACT.md` — полный контракт разработки модулей;
   раздел 8 — правила инструментов для агента, состояния и чек-лист. Этот модуль
   стоит читать как пример: `text`/`displayText`/`modelText`, подтверждение по
   proposal id, локальная отметка «показано» без изменения Gmail `UNREAD`.
3. `afina-core/docs/INTEGRATIONS.md` — каталог, OAuth, установка, подпись.
4. `afina-core/docs/CORE_INDEPENDENCE.md` — границы модулей.
5. `afina-core/source/android/app/src/main/java/dev/afina/core/integrations/OAuthService.kt`
   — контракт OAuth.

## Сборка

```powershell
cd C:\Projects\AI_Jarvis\afina-core
cd source\android; .\gradlew.bat --no-daemon :app:assembleDebug; cd ..\..
.\source\android\gradlew.bat --no-daemon -p scripts/module-build `
  -PmoduleDir=..\afina-module-email `
  -PcoreSdk=source\android\app\build\intermediates\compile_app_classes_jar\debug\bundleDebugClassesToCompileJar\classes.jar `
  -PbuildToolsVersion=37.0.0 moduleDex
```

DEX: `build/dex/classes.dex`.

## Подпись и релиз

```powershell
cd C:\Projects\AI_Jarvis\afina-core
$env:AFINA_MODULE_KEY_PASSWORD=(Get-Content ..\secrets\afina-module-signing-2026.password.txt -Raw).Trim()
python scripts/package_module.py ..\afina-module-email --key ..\secrets\afina-module-signing-2026.pem
```

1. Подними `version` в `manifest.json`; `minServerVersion` — только при
   использовании нового SDK.
2. Собери DEX, подпиши, проверь `build/release/manifest.json`.
3. Коммит, тег `v<version>`, пуш `main` и тега.
4. GitHub Release: `manifest.json`, `manifest.sig`, `module.zip`.
5. Обнови `afina-core/modules/registry.json` и запушь `main`.

## Проверка

- Установи модуль через каталог панели или
  `POST /v1/integrations/catalog/dev.afina.email/install`.
- До OAuth: `почта` → route `email.summary`, ответ «Недостаточно прав».
- После OAuth: подключи Gmail в «Возможности → Интеграции», проверь
  `email.summary` и `email.list`; «последние письма» должно идти в `email.list`
  (роутер выбирает самую длинную фразу).
- Секреты и токены не выводить в логи и не коммитить.
