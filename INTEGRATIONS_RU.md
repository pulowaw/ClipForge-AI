# Подключение Twitch, YouTube и TikTok

Эти три пункта нельзя закрыть одним кодом в приложении. Нужны твои аккаунты разработчика, ключи и проверка платформ. Ниже то, что надо сделать самому, и как это встроить. Правила API меняются, поэтому сверяй шаги с актуальной документацией платформ.

## YouTube (загрузка Shorts)
1. Google Cloud Console → создай проект, включи YouTube Data API v3.
2. Экран согласия OAuth → добавь scope `https://www.googleapis.com/auth/youtube.upload`.
3. Credentials → OAuth client ID, тип Android: package `com.clipforge.ai` и SHA-1 ключа подписи APK.
4. Вход: библиотека AppAuth (`net.openid:appauth`) с PKCE, без сервера и без client secret.
5. Загрузка: `videos.insert` (resumable upload) с токеном пользователя.
6. Важно: пока проект не прошёл аудит Google, загруженные видео могут принудительно оставаться приватными.

## Twitch (источник клипов)
1. dev.twitch.tv → Register Your Application, получишь Client ID. Тип клиента `Public`.
2. Вход без сервера: Device Code Grant Flow (подходит для публичных клиентов).
3. `POST https://api.twitch.tv/helix/clips` (scope `clips:edit`) создаёт клип из текущей трансляции.
4. Официального API для скачивания видео клипа нет. Для нарезки используй запись трансляции, которую ты сам скачал, и выбирай её кнопкой в приложении.

## TikTok (публикация)
1. developers.tiktok.com → создай приложение, добавь продукт Content Posting API.
2. Нужны scope `video.publish` или `video.upload` и ревью приложения. До ревью публикация доступна только в приватном режиме.
3. Для обмена кода на токен нужен client secret, поэтому нужна небольшая серверная часть (одна функция). Секрет в APK класть нельзя.

## Куда встраивать в этом проекте
- Вход и токены: новый Kotlin-класс рядом с `MainActivity.kt`, вызывается через `ClipForgeBridge` (как `exportClip`).
- Готовый клип берётся из `Movies/ClipForge` (его создаёт `SubtitleExport`).
- В `index.html` вкладка «Публикация» уже есть; кнопки добавляются по образцу `tcFind`.
