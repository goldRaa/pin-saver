# PinSaver

Крихітний Android-застосунок (~0.3 МБ APK): поділяєшся відео з Pinterest через системне «Поділитися» — PinSaver забирає файл у фоновому режимі й зберігає у галерею. Без власного важкого UI, без трекінгу, без надлишкових дозволів.

## Можливості

- **Share-ціль** — з'являється в системному «Поділитися» Pinterest/браузера; ловить `pinterest.com/pin/…` (усі регіональні домени, `www`/`m`) та `pin.it/…`.
- **Пакетне збереження** — якщо в тексті кілька Pinterest-посилань, усі ставляться в обмежену чергу.
- **HLS + прогресивний MP4** — розбирає master-плейлист сам (без ffmpeg): обирає варіант якості, качає відео- та аудіо-потоки за ByteRange, зливає в один MP4 системним `MediaMuxer`.
- **Налаштування** (екран із лаунчера):
  - тека збереження — дефолтна `Movies/PinSaver` або своя через SAF (з перевіркою стану дозволу);
  - якість — найкраща / до 720p / до 480p / до 240p;
  - що зберігати — відео+звук / лише відео / лише звук (.m4a у `Music/PinSaver`);
  - лише нелімітна мережа (Wi-Fi);
  - питати перед завантаженням (вибір на цей раз НЕ змінює постійних налаштувань);
  - скидання до типових, інформація про історію/кеш, очищення застарілого кешу, остання помилка.
- **Історія завантажень** — до 100 записів із thumbnail з локального файла, тривалістю/роздільністю/розміром, сортуванням, станом доступності файла, дубль-детектом (працює і після розкриття `pin.it`), копіюванням посилання. «Очистити історію» і «Видалити завантаження» — окремі дії.
- **Прогрес у нотифікації** — тротлінг 4 оновлення/с, реальний відсоток лише коли він відомий (HLS без BYTERANGE → indeterminate), швидкість/ETA коли даних достатньо, кнопка «Скасувати», унікальні ID фінальних сповіщень.
- **Надійність** — обмежені retry з backoff/Retry-After для 429/5xx/timeout, перевірка цілісності (MediaExtractor) перед записом у історію, прибирання тимчасових файлів і недописаних результатів, адаптивний буфер муксера, захист від зашифрованих HLS-плейлистів.

## Мови

Українська (за замовчуванням), English, Русский — Android вибирає за локаллю системи.

## Збірка

```powershell
$env:JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :app:testDebugUnitTest   # unit-тести
.\gradlew.bat :app:assembleDebug       # debug APK (підпис стандартним debug-ключем)
.\gradlew.bat :app:assembleRelease     # release (R8); підпис — лише за наявності ключа
```

Вимоги: JDK 17+ (JBR з Android Studio), Android SDK (compileSdk 37.1).

### Release-підпис

Release більше НЕ підписується debug-ключем. Параметри беруться з `keystore.properties`
(у `.gitignore`) або змінних середовища:

```
storeFile=/path/to/release.jks
storePassword=…
keyAlias=…
keyPassword=…
```

Змінні CI: `PINSAVER_RELEASE_STORE_FILE`, `PINSAVER_RELEASE_STORE_PASSWORD`,
`PINSAVER_RELEASE_KEY_ALIAS`, `PINSAVER_RELEASE_KEY_PASSWORD`.
Без них `assembleRelease` створює unsigned APK — цього достатньо для локальної перевірки.

## CI

- `.github/workflows/ci.yml` — unit-тести + debug build (без секретів).
- `.github/workflows/release.yml` — ручний запуск; виконується лише якщо в репозиторії
  виставлено змінну `RELEASE_SIGNING_CONFIGURED=true` і додані signing secrets.

## Як це працює

1. `ShareReceiverActivity` витягує Pinterest-посилання з тексту intent (одне або кілька).
   Для `pin.it` спершу розкриває редірект (`LinkResolver`), щоб працював дубль-детект.
2. Незмінний `DownloadConfig` (якість, режим, мережа, тека) передається в `DownloadService`
   через Intent — глобальні налаштування під час роботи не перечитуються.
3. `PinApi` запитує публічний `PinResource/get/` — `videos.video_list` або
   `story_pin_data.pages[].blocks[].video.video_list`.
4. `MediaDownloader`: прямий MP4 → стрім у кінцевий файл; HLS → master → варіант →
   init-сегмент (`EXT-X-MAP`) + сегменти через `Range`-запити; retry з backoff.
5. `FMp4Muxer` / `Mp4TrackExtractor` зливають/вирізають доріжки через
   `MediaExtractor`/`MediaMuxer` з адаптивним буфером семплів.
6. `DownloadService` пише результат у MediaStore (`IS_PENDING`) або SAF-теку, перевіряє
   файл `MediaValidator`, бере фактичний розмір і лише тоді додає запис в історію.

## Обмеження

- Тільки публічні піни (без логіна/cookies).
- Зашифровані HLS-плейлисти (AES-128/SAMPLE-AES) не підтримуються — свідома помилка.
- Немає resume перерваного завантаження після перезапуску процесу (тільки retry поточного запиту).
- Особисте використання; права на відео належать авторам, ToS Pinterest не передбачає масового автоматичного скачування.
