# Pulse – мессенджер для своих

Полный исходный код мессенджера Pulse: приложения для iPhone и Android и сервер. Сообщения, фото, видео и файлы шифруются на телефоне, сервер их прочитать не может.

[![Версия](https://img.shields.io/github/v/release/pulse-bt/pulse?label=версия&color=5865b8)](https://github.com/pulse-bt/pulse/releases)
[![Сборка](https://github.com/pulse-bt/pulse/actions/workflows/build.yml/badge.svg)](https://github.com/pulse-bt/pulse/actions/workflows/build.yml)
[![Проверка](https://github.com/pulse-bt/pulse/actions/workflows/test.yml/badge.svg)](https://github.com/pulse-bt/pulse/actions/workflows/test.yml)

## Скачать

Последняя версия работает на

* [Android 8.0 и новее](https://github.com/pulse-bt/pulse/releases/latest) (`Pulse-Android.apk`)
* iPhone с iOS 16 и новее: через [Pulse Store](https://github.com/pulse-bt/pulse-store), он подпишет и поставит Pulse твоим сертификатом. Файл отдельно: [`Pulse-unsigned.ipa`](https://github.com/pulse-bt/pulse/releases/latest)

## Из чего состоит

* [`ios`](ios): приложение для iPhone, SwiftUI
* [`android`](android): приложение для Android, Kotlin и Jetpack Compose
* [`server`](server): сервер, Node.js, PostgreSQL и Docker Compose
* [`test`](test): проверка приложений с ботом на отдельном тестовом сервере

## Сборка

* **iPhone**: `cd ios && xcodegen generate`, дальше Xcode
* **Android**: `cd android && gradle assembleDebug`
* **Сервер**: `cd server && docker compose up -d --build`

Готовые файлы собирает [GitHub Actions](https://github.com/pulse-bt/pulse/actions) при каждом изменении приложений.

## Лицензия

MIT, текст [здесь](LICENSE).
