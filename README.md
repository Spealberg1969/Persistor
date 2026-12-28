<p align="center">
  <img src="icon.png" alt="Persistor" width="180"/>
</p>

<h1 align="center">Persistor</h1>
<p align="center"><b>Document Scanner · CCITT G4 PDF · Matrix Log</b></p>

---

**Persistor** — Android-приложение для съёмки и обработки документов, превращающее камеру смартфона в компактный сканер. Основная фишка — **чёрно-белые PDF в формате CCITT Group 4 (Otsu + OpenCV)** весом ~21 КБ на страницу, быстрая архивация без пережатия PDF и визуальный **Matrix-лог** на заблокированном экране.

### 📷 Съёмка документов
- **Режимы:** фото (JPEG) и PDF (одна страница / много страниц).
- **Ч/Б PDF (CCITT G4):** 1200 px по длинной стороне, бинаризация OpenCV-Otsu (fallback — Kotlin-Otsu), кодирование CCITT Group 4, ~21 КБ/стр, время обработки ~1–1,5 сек.
- **Автоопределение документа** (режим «Скан»), перспективная коррекция, обрезка по рамке.
- **Выбор камеры (lens index), фонарик (torch), видимость UI** — сохраняются в DataStore.

### 🖼 Режим фото (JPEG)
- **Шесть форматов:** Android JPEG, MozJPEG, WebP, JPEG XL, HEIF/HEIC и AVIF.
- **Разрешение:** автоматический выбор по размеру текста — «Экран», «Обычный» или «Печать»; доступен и ручной выбор.
- **Обработка:** очистка фона бумаги и подбор качества кодека с учётом лимита размера файла.
- **Дата, время и имя:** можно впечатывать в снимок, настраивая одно из 9 положений и размер шрифта. Доступно только для новых снимков, сделанных камерой.
- **Просмотр:** полноэкранный просмотр с перелистыванием свайпом и удалением снимков.
- **Пакетная обработка:** перекодирование снимков, упаковка в ZIP и проверка CRC.

### 📄 PDF-настройки
- Стиль PDF для съёмки: **Ч/Б документ (CCITT G4)** — единственный (цветной MozJPEG убран из-за тормозов).
- Смещение порога бинаризации (`bwThresholdBias`).
- Все настройки сохраняются в **DataStore** и восстанавливаются при запуске.

### 🗂 Архивация и постобработка
- **PDF копируются в архив без изменений** (без пережатия — файлы уже маленькие).
- **JPEG сжимаются в WEBP** с целевым SSIM (по умолчанию 0.95).
- **ZIP-архив** с проверкой CRC, именем по дате и очисткой исходников после упаковки.
- Логи показывают каждый этап: копирование, сжатие, создание ZIP, проверка, очистка.

### 📋 Логи
- **Логи камеры** и **логи обработки/архивации** — отдельные экраны в настройках.
- Просмотр, **копирование** и **сохранение в .txt** (имя = дата/время), ручная очистка, **автоочистка записей старше 24 часов**.
- В логах: `OpenCV loaded`, backend (OpenCV-Otsu), время этапов (`downscale`, `paperCleanup`, `binarize`, `pack`, `ccittG4`), размеры, ошибки.
- Контрастный текст в светлой, тёмной и **AMOLED** темах.

### 🟢 Matrix-лог на заблокированном экране
- По истечении таймера бездействия экран не гаснет, а показывает **лог постобработки/архивации в реальном времени** — зелёный текст на чёрном фоне в стиле «Матрицы».
- Лог идёт до полного завершения процесса (включая ZIP, CRC, очистку и «Готово»), после чего экран снова блокируется.
- Реализовано через `ProcessingCountdownActivity` с флагами `showWhenLocked`, `turnScreenOn`, `singleInstance` и `WAKE_LOCK` для удержания экрана во время обработки.

### ⚙️ Технические детали
- **Kotlin 2.2.20**, Android SDK 34, JDK 17, OpenCV 5.1.0 (`arm64-v8a`, `armeabi-v7a`, `x86_64`).
- **NDK 27.2**, CMake 3.22.1.
- **MozJPEG** (JNI) — оставлен для постобработки/совместимости; **CCITT G4** — чистый Kotlin-энкодер.
- **Sauvola / Otsu** — рабочий вариант для Ч/Б: Otsu.
- **DataStore** для настроек, **Activity** (`ProcessingCountdownActivity`) + `WAKE_LOCK` для Matrix-лога и удержания экрана во время обработки (без Foreground Service).
- Сборка: `bash ./gradlew assembleDebug --no-daemon`.

### 📦 Версия
- **0.6.3-intl** (`versionCode 21`).
- Международная сборка **intl** (`v0.6.3-intl`) включает русский, украинский, английский, немецкий, французский, испанский, итальянский, португальский и китайский языки. При первом запуске приложение предлагает выбрать язык; его можно изменить в настройках.
- Release APK: `Persistor-0.6.3-intl.apk`; архив исходников: `Persistor-0.6.3-intl.zip`.
- ZIP содержит исходный код и документацию, без локальных ключей подписи и паролей.
- Релиз: `v0.6.3-intl`.

---

**Persistor** is an Android document scanner app that turns your phone camera into a compact, efficient scanner. Its core feature is **black-and-white PDFs using CCITT Group 4 compression (Otsu + OpenCV)** at ~21 KB per page, fast PDF archiving without recompression, and a real-time **Matrix-style log** on the lock screen.

### 📷 Document Capture
- **Modes:** photo (JPEG) and PDF (single page / multi-page).
- **B/W PDF (CCITT G4):** 1200 px on the long edge, OpenCV-Otsu binarization (Kotlin-Otsu fallback), CCITT Group 4 encoding, ~21 KB/page, processing time ~1–1.5 s.
- **Document auto-detection** ("Scan" mode), perspective correction, frame cropping.
- **Camera selection (lens index), torch, UI visibility** — persisted in DataStore.

### 🖼 Photo (JPEG) Mode
- **Six formats:** Android JPEG, MozJPEG, WebP, JPEG XL, HEIF/HEIC, and AVIF.
- **Resolution:** automatically selected based on text size — Screen, Normal, or Print — or set manually.
- **Processing:** paper background cleanup and codec quality selection to meet a file-size limit.
- **Date, time, and name:** optionally stamped onto the image, with 9 position choices and adjustable font size. Available only for new photos taken with the camera.
- **Viewing:** full-screen photo viewer with swipe navigation and deletion.
- **Batch processing:** photo re-encoding, ZIP packaging, and CRC verification.

### 📄 PDF Settings
- PDF style for capture: **B/W document (CCITT G4)** only (color MozJPEG removed from capture due to performance issues).
- Binarization threshold bias (`bwThresholdBias`).
- All settings are stored in **DataStore** and restored on startup.

### 🗂 Archiving & Post-processing
- **PDFs are copied into the archive untouched** (no recompression — they are already small).
- **JPEGs are compressed to WEBP** with a target SSIM (default 0.95).
- **ZIP archive** with CRC verification, date-based naming, and source cleanup after packing.
- Logs show every stage: copying, compression, ZIP creation, verification, cleanup.

### 📋 Logs
- **Camera logs** and **processing/archiving logs** — separate screens in settings.
- View, **copy**, and **save to .txt** (filename = date/time), manual clear, **auto-cleanup of entries older than 24 hours**.
- Logs include: `OpenCV loaded`, backend (OpenCV-Otsu), stage timings (`downscale`, `paperCleanup`, `binarize`, `pack`, `ccittG4`), sizes, errors.
- High-contrast text in light, dark, and **AMOLED** themes.

### 🟢 Matrix Log on Lock Screen
- When the idle timer expires, the screen does not turn off — instead it shows a **real-time processing/archiving log** in green text on black, Matrix-style.
- The log runs until the process fully completes (ZIP, CRC, cleanup, "Done"), then the screen locks again.
- Implemented via `ProcessingCountdownActivity` with `showWhenLocked`, `turnScreenOn`, `singleInstance`, and `WAKE_LOCK` to keep the screen on during processing.

### ⚙️ Technical Details
- **Kotlin 2.2.20**, Android SDK 34, JDK 17, OpenCV 5.1.0 (`arm64-v8a`, `armeabi-v7a`, `x86_64`).
- **NDK 27.2**, CMake 3.22.1.
- **MozJPEG** (JNI) — kept for post-processing/compatibility; **CCITT G4** — pure Kotlin encoder.
- **Sauvola / Otsu** — working B/W option: Otsu.
- **DataStore** for settings, **Activity** (`ProcessingCountdownActivity`) + `WAKE_LOCK` for the Matrix log and keeping the screen on during processing (no Foreground Service).
- Build: `bash ./gradlew assembleDebug --no-daemon`.

### 📦 Version
- **0.6.3-intl** (`versionCode 21`).
- The **intl** build (`v0.6.3-intl`) includes Russian, Ukrainian, English, German, French, Spanish, Italian, Portuguese, and Chinese. Choose a language on first launch or change it in Settings.
- Release APK: `Persistor-0.6.3-intl.apk`; source archive: `Persistor-0.6.3-intl.zip`.
- The ZIP contains source code and documentation, without local signing keys or passwords.
- Release: `v0.6.3-intl`.
