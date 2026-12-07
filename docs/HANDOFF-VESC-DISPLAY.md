# Передача задачи: VESC Display Navigator + Settings (состояние на 07.12.2026, 21:10)

Кому: следующему агенту (Gemini). Ниже — что сделано, что не доделано, где лежит и
какими командами продолжать. Всё проверялось на реальном железе: телефон Samsung
SM-A236B (`adb` serial `R5CTB019HGH`) и голова Guition JC4880P443C (ESP32-P4 v1.3,
USB-порт `COM13`).

---

## 1. Где что лежит

| Что | Путь | Ветка / состояние |
|---|---|---|
| Головное устройство + приложение «Настройки» | `D:\work\esp32p4-android-auto` | `main` @ `074ac7b` (firmware 1.3.60, app 0.3.73); rename-коммит в ветке `feat/lite-split` — `81b9da4` |
| Навигатор (форк Organic Maps) | `D:\work\cycleway` | ветка `vesc-display-navigator`, HEAD `03dc8430`, **не запушено** |
| Временный worktree для сборки Settings | `C:\Users\payal\AppData\Local\Temp\opencode\lite-settings` | тот же `feat/lite-split` |

Ключевое: приложений два, они независимы.

- **VESC Display Settings** (`applicationId = com.vescdisplay.lite`, лейбл «VESC Display
  Settings»): сопряжение, батарея велосипеда, прошивка/OTA, файлы, LISP, уведомления.
- **VESC Display Navigator** (`applicationId = com.vescdisplay.navigator`, namespace
  `app.organicmaps`): только навигация + своё сопряжение с дисплеем.

`com.vescdisplay.lite` намеренно **не** переименован в id — по нему Navigator
открывает приложение кнопкой «Остальные настройки — VESC Display Settings»
(`VESC_SETTINGS_PACKAGE` в `VescSettingsActivity.kt`).

---

## 2. Что уже сделано

### Navigator (`D:\work\cycleway`)

- `168b50cd` — мерж upstream organicmaps master (`389c466`, 1267 коммитов).
  Конфликты разведены: `MwmActivity` (upstream выпилил `mIsTabletLayout` и
  `closeFloatingToolbarsAndPanels(true)`), `Framework.java` (наш
  `nativeGetRoutePolyline`), `build.gradle` (имена пакетов
  `com.vescdisplay.navigator` в allow-list пермишенов), `strings.xml` обе стороны
  дописывали в конец — оставлены оба блока.
  Поправлен нативный вызов: upstream убрал `M2::PolylineD::GetPolyline()`, теперь
  `rm.GetRoutePolyline().GetPoints()`.
- `9d566aa` — `PARTIAL_WAKE_LOCK 'vesc:ride'` на время ведения (берётся в
  `VescNavFeed.onNavigationStarted()`, снимается в `onNavigationStopped()`).
  **Проверено:** при погашенном экране в логе
  `VescNavFeed.maybeSendRoute(): route: 695 points`, лок держится
  (`dumpsys power` → `PARTIAL_WAKE_LOCK 'vesc:ride' ... LONG`).
- `e133e1a` — экран сопряжения вернулся в Navigator (состояние связи, имя/адрес,
  «Найти дисплей», «Забыть дисплей», свитч «Передавать навигацию») + кнопка
  открытия Settings.
- `51207f3` — переименование напарника в «VESC Display Settings».
- `23d835b7` — типы транспорта: ячейка «мотоцикл» на экране маршрута рядом с
  машиной + список в экране сопряжения (Мотоцикл / Машина / Велосипед / Пешком).
- `03dc8430` — переделано «как в Organic Maps»: источник истины —
  `RoutingController.get().getLastRouterType()`, переключение —
  `setRouterType()`, никакого `Router.set()` на старте. Наш преф
  (`VescSettings.vehicle`) остался только чтобы отличить ячейку «мотоцикл» от
  «машины»: в ОМ оба — `Router.Vehicle`.

### Settings (`D:\work\esp32p4-android-auto`, ветка `feat/lite-split`)

- `40bf09f` + `a1029d4` — навигатор выпилен, приложение переименовано.
- `81b9da4` — лейбл «VESC Display Settings» (заголовок, FGS-нотификация, About,
  README, имена APK).
- Собран и поставлен на телефон debug-APK 52.4 МБ (лейбл проверен
  `aapt2 dump badging` → `application-label:'VESC Display Settings'`).

### Голова

- Прошита по USB: было 1.3.56 → стало **1.3.60** (`release/esp32p4_android_auto-jc4880-1.3.60.bin`
  на `0x20000`, NVS не тронут). В логе `App version: 1.3.60`, `nav_screen`,
  `ble_nav ready`.
- **SD-карты нет**: `sdmmc_card_init failed (0x107)` → телефон видит
  `vector=false`, панель рисует только линию и манёвр, без улиц.

---

## 3. Что НЕ доделано (по пунктам)

1. **Релизный APK Navigator не получен.** На момент передачи идёт
   `assembleFdroidRelease` (лог `C:\Users\payal\AppData\Local\Temp\opencode\navrel6.log`,
   нативный C++ был на 228/264). Первый прогон упал на
   `checkFdroidReleaseApkPermissions` — добавлен
   `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` в `allowedPermissions`
   (`android/app/build.gradle`), это ещё **не закоммичено**.
2. **На телефоне стоит битый release-APK** (`OrganicMaps-26120709-fdroid-release.apk`,
   20:51): собран, когда нативной библиотеки ещё не было → при старте
   `UnsatisfiedLinkError: library "liborganicmaps.so" not found`. Его надо
   переустановить нормальным APK (или `adb uninstall com.vescdisplay.navigator`).
3. **Временные правки релизной сборки не откачены** (иначе APK 46+ МБ не влезает в
   Telegram):
   - `android/app/secure.properties` — создан (debug keystore), **untracked**;
   - `android/app/build.gradle` — `ndk.debugSymbolLevel = 'none'` (в репозитории `'full'`);
   - `android/gradle.properties` — `supportedLocalizations=en,ru`, `org.gradle.jvmargs=-Xmx6G -XX:MaxMetaspaceSize=768m`
     (в репозитории полный список локалей и `-Xmx2048m -Xms512m`).
4. **Симлинки материализованы** перед сборкой — после сборки восстановить:
   `node C:\Users\payal\AppData\Local\Temp\opencode\restore_symlinks_now.js`
   (скрипт сам находит изменённые симлинки через `git ls-files -s`; старый список
   `symlinks.txt` устарел — в нём есть путь, которого больше нет).
5. **Типы транспорта не проверены на релизной сборке.** На debug всё видел:
   на экране маршрута 6 ячеек (мотоцикл, машина, пешеход, транспорт, велосипед,
   линейка), в экране сопряжения 4 радио (Мотоцикл / Машина / Велосипед / Пешком),
   выбор «Велосипед» подхватился экраном маршрута. После рефакторинга `03dc8430`
   проверялось только что код компилируется и ktlint чист.
6. **Мотоцикл — это `Router.Vehicle`,** отдельного профиля в ОМ нет (в
   `libs/routing/router.hpp` даже `@TODO rename Vehicle to Car`). Если нужен
   настоящий мотоциклетный роутинг — это доработка ядра (модель ТС, ограничения
   доступа/скоростей), отдельный этап.
7. **Профили из старого Lite не перенесены:** `RideProfile` (Велосипед / Самокат /
   Только тротуары / Спокойный) жил в навигаторе Lite и был выпилен вместе с ним.
   Сейчас в Navigator их нет; если нужны — это маппинг на `RoutingOptions`
   (avoid/road types) + `setRouterType`.
8. **Карта на голове без SD.** Пакет генерится `cd scripts/mapgen && python main.py --download-pbf && python main.py --build`
   (bbox в `config.py` — Малое Польское/Краков, ~106 МБ: `vtiles/` + `route_graph.bin`
   + `search_index.tsv`). Нужна карта в голове; без неё улиц не будет.
9. **Релизный APK Settings не собран** — на телефоне debug 52.4 МБ (в Telegram не
   влезает, лимит бота 50 МБ). Релизная сборка Lite раньше падала по памяти
   (`R8 OutOfMemory`), теперь есть шанс: гасить Gradle-демоны и собирать с
   `-Xmx6G`.
10. **В Telegram ничего не отправлено** (последнее — старый APK 46.3 МБ, message_id 319).
11. **Не проверено после мержа:** `ROUTE`-пакет доходит до головы, но
    `route acknowledgement timed out` в логе телефона (голова не подтверждает
    ROUTE — надо смотреть `ble_nav.c`), и `visible=false` — голова была на
    дашборде, не на экране навигации.
12. **Утечка wake lock при отмене ведения «назад»:** после выхода из навигации
    кнопкой «назад» лок `vesc:ride` остался висеть (в `dumpsys power`), т.е.
    `MwmActivity.onNavigationCancelled()` в этом сценарии не вызвался. Надо
    разобраться (скорее всего upstream теперь гасит панель, не отменяя маршрут).
13. **Черновики/мусор:** на телефоне остался `com.vescdisplay.navigator.debug`
    (старая сборка), в `lite-settings` мог остаться `*.hprof`.

---

## 4. Команды, которыми продолжаем

### Navigator release APK

```powershell
# (если правил код — материализовать симлинки, иначе CMake не соберётся на Windows)
node C:\Users\payal\AppData\Local\Temp\opencode\materialize_symlinks.js

cd D:\work\cycleway\android
$env:JAVA_HOME='C:\dev\jdk-17.0.21.1+2'
$env:Path="$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat :app:assembleFdroidRelease --console=plain -Parm64 -Pnjobs=2
# → app\build\outputs\apk\fdroid\release\OrganicMaps-<ver>-fdroid-release.apk (~33 МБ с en,ru)
```

Перед сборкой убить старые демоны, иначе R8 съест память:

```powershell
Get-CimInstance Win32_Process -Filter "name='java.exe'" |
  Where-Object { $_.CommandLine -match 'kotlin-compiler-embeddable|GradleDaemon' } |
  ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
```

`-Pnjobs=2` обязателен: clang на этой машине падает с `LLVM ERROR: out of memory`
при большем числе параллельных TU.

### Установка и проверка

```powershell
$adb='C:\dev\android-sdk\platform-tools\adb.exe'
& $adb uninstall com.vescdisplay.navigator   # снести битый 20:51
& $adb install -r <apk>
# экран маршрута: Поиск → POI в Кракове → иконка «маршрут» → 6 ячеек
# экран сопряжения: Меню → Настройки → Дисплей VESC → Транспорт
```

### Откат временных правок после сборки

```powershell
cd D:\work\cycleway
git checkout -- android/app/build.gradle android/gradle.properties
Remove-Item android\app\secure.properties
# затем вернуть в build.gradle строку allowedPermissions для
# REQUEST_IGNORE_BATTERY_OPTIMIZATIONS (она должна остаться в репозитории!)
node C:\Users\payal\AppData\Local\Temp\opencode\restore_symlinks_now.js
```

**Внимание:** `allowedPermissions` — постоянная правка, а `debugSymbolLevel`,
`secure.properties` и `supportedLocalizations` — временные. Не потерять первую при
`git checkout`.

### Settings (Lite) release APK

```powershell
cd C:\Users\payal\AppData\Local\Temp\opencode\lite-settings\flutter-application
# публичные firmware-ассеты вырезаны из pubspec.yaml ради памяти; в релизе они нужны,
# поэтому либо скопировать assets/firmware/* из основного дерева и вернуть строки,
# либо собирать с '-Xmx4G' (в android/gradle.properties уже стоит)
$env:JAVA_HOME='C:\dev\jdk-17.0.21.1+2'
$env:Path="C:\dev\jdk-17.0.21.1+2\bin;C:\Users\payal\AppData\Local\Temp\opencode\flutter329\bin;$env:Path"
flutter build apk --release --target-platform android-arm64
```

Flutter локальный 3.50.1 этот проект не собирает (нужен Gradle 9.3.1/AGP 9) —
использовать SDK из `…\opencode\flutter329` (3.29.3 / Dart 3.7.2).

### Telegram

```powershell
python "$env:USERPROFILE\.config\opencode\skills\telegram\scripts\telegram_send.py" send --file <apk> --caption 'Navigator: merge + transport'
```

Лимит бота — 50 МБ на файл; поэтому локали урезаны до en,ru, а символы отладки
выключены. Русский текст — только через `--text-file` (UTF-8), не через `--caption`.

### Голова

```powershell
$esp='C:\Espressif\python_env\idf5.5_py3.11_env\Scripts\python.exe'
& $esp -m esptool --port COM13 chip_id     # ESP32-P4 revision v1.3 → профиль jc4880, НЕ jc4880-rev3
& $esp -m esptool --chip esp32p4 --port COM13 --baud 921600 write_flash `
    --flash_mode dio --flash_freq 80m --flash_size 16MB `
    0x20000 D:\work\esp32p4-android-auto\release\esp32p4_android_auto-jc4880-1.3.60.bin
```

Прошивка app-only по `0x20000` сохраняет NVS. Мерженный образ (с `0x0`) затирает
настройки.

Лог головы без сброса: `python C:\Users\payal\AppData\Local\Temp\opencode\read_serial.py COM13 10`
(пишет в `head_serial.txt`, перед чтением обязательно `setDTR(False)/setRTS(False)`).

---

## 5. Грабли, на которые я уже наступил

- **BOM в `gradle.properties`.** `Set-Content -Encoding utf8` в PowerShell 5 пишет
  BOM, из-за чего Gradle не видит первый ключ:
  `Could not get unknown property 'propMinSdkVersion'`. Писать только через Node/без BOM.
- **Сабмодули.** После мержа upstream поднял expat (b8fedbb), zlib-ng, BLAKE3 и
  заменил boost на `boost_headers`. Без `git submodule update --init --recursive`
  сборка падает на `XML_GetCurrentLineNumber64` / отсутствующем `zlib-ng`.
  Старые каталоги `3party/{boost,jansson,just_gtfs,protobuf}` удалены — не тащить
  их обратно.
- **Симлинки в репозитории.** На Windows их надо разворачивать в копии
  (`materialize_symlinks.js`), иначе CMake не видит исходники; после сборки
  вернуть через `git restore` по списку, иначе в `git status` 150 «изменённых» файлов.
- **Память.** На машине ~24 ГБ, но Gradle/Kotlin-демоны суммарно держат 6–8 ГБ.
  Перед релизной сборкой их гасить; `R8` при `-Xmx3G` стабильно падает
  (`OutOfMemoryError: Java heap space`, «JVM garbage collector is thrashing»).
  `-Xmx6G` проходит.
- **ktlint** в этом репозитории ругается на `if/else` без фигурных скобок в
  многострочном виде и на enum-имена в нижнем регистре (`VescVehicle.MOTORCYCLE`).
- **allow-list пермишенов.** `android/app/build.gradle` содержит
  `allowedPermissions`; любой новый `<uses-permission>` валит
  `checkFdroidReleaseApkPermissions`. У нас добавлены:
  `BLUETOOTH_SCAN/CONNECT`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`,
  `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`.
- **Телефон.** Скриншоты только через `cmd /c "adb exec-out screencap -p > file"`
  (PowerShell `>` портит PNG). Разрешения для Navigator:
  `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`, `ACCESS_FINE_LOCATION`, `POST_NOTIFICATIONS`.

---

## 6. Что я бы проверил первым делом

1. Собрать/поставить нормальный release APK Navigator, убедиться, что приложение
   стартует (в APK есть `lib/arm64-v8a/liborganicmaps.so`).
2. Кнопка «Остальные настройки — VESC Display Settings» открывает Settings.
3. Экран маршрута: ячейка «мотоцикл» выбрана по умолчанию, переключение
   Велосипед ↔ Мотоцикл перестраивает маршрут, выбор сохраняется после перезапуска
   (`getLastRouterType`).
4. Экран сопряжения: список «Транспорт» показывает текущий профиль, а не дефолт.
5. Погасить экран во время ведения → в `logcat` продолжают идти `VescNavFeed`
   строки, в `dumpsys power` держится `vesc:ride`.
6. Разобраться с `route acknowledgement timed out` и с утечкой лока при отмене
   ведения «назад».
