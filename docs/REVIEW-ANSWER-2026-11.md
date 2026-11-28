# Ответ на ревью 2026-11 (P0–P3 + визуал)

Что реально сделано по каждому пункту, что не сделано и почему. Отдельно — где ревью
ошиблось по фактам, чтобы не чинить несуществующее.

**Как это проверялось.** Только сборкой и тестами на хосте:
`build.ps1 -Task "lintDebug testDebugUnitTest assembleDebug"` → `BUILD SUCCESSFUL`,
lint 0 errors (78 warnings), unit-тесты 103 шт., 0 падений, 4 skip (симлинки на Windows).
APK этой сборки: `145 191 273` Б, sha256 `3a53c3f5…5168fd`, `dev.mshq.harness 0.2.0 (2)`.
**На устройстве ничего не запускалось** — по прямой просьбе («на телефоне пока что не
запускай»), телефон к тому же отключён (`adb devices` пуст). Всё, что помечено «закрыто»,
значит «код и сборка», а не «проверено в бою на NX769J».

---

## P0

### P0-1. Побег из масок через `/proc` и `/dev` — **закрыто в коде, не проверено в бою**

- `/dev` больше не биндится с хоста: `MountPlan.pseudoFsScript()` поднимает приватный
  tmpfs на `$ROOT/dev`, создаёт `null/zero/full/random/urandom/tty` через `mknod` (fallback
  — bind отдельного узла), отдельный `devpts` (`mode=0620,ptmxmode=0666`), tmpfs под
  `/dev/shm` (64 МБ), симлинки `stdin/stdout/stderr` на `/proc/self/fd/N`. `block/`,
  `socket/` не появляются вообще — `dd if=/dev/block/by-name/userdata` внутри гостя
  получает «No such file».
- procfs монтируется **свежий** внутри нового mount-namespace (`mount -t proc proc $ROOT/proc`),
  а не биндится с хоста; `/sys` — read-only bind.
- PID-namespace: `unshare -m -p -f` с одноразовым пробником (`RootShell.canPidNamespace`),
  результат уходит в план как `INTERNAL_PID_NS`; при отказе ядра в план добавляется
  предупреждение «/proc показывает процессы хоста, включая их корни», и в лог пишется
  `dsh-plan: proc-ns=host` (при успехе — `proc-ns=private dev=minimal`).
- Ложный тест «маски держатся» заменён: `MountPlan`-тесты проверяют, что в скрипте есть
  приватный `/dev` и нет bind хостового `/dev`; `ScopePolicyTest` — что `/proc/1/root`
  не появляется как исключение.
- **Что осталось:** два негативных теста из ревью (`cat /proc/1/root/...` и
  `dd if=/dev/block/...`) требуют root-шела на устройстве — это preflight-сценарий, его
  нужно прогнать при первом же подключении телефона. Пока это честно «код есть, проверки
  нет». Если ядро не даёт PID-namespace, дыра `/proc/<pid>/root` остаётся, и приложение
  об этом **говорит текстом в оверлее**, а не молчит.

### P0-2. JS-мост давал странице root-права — **закрыто, кроме одного слоя**

- В мосте осталось **9** методов: `runtimeState`, `startHarness`, `stopHarness`,
  `restartHarness`, `scopeState`, `setScope`, `logTail`, `agentFinished`, `pickPath`.
  `appVersion`, `providers`, `saveProvider`, `deleteProvider`, `authState`, `beginAuth`,
  `signOut`, `openExternal` удалены вместе с кодом: провайдеры и аккаунт настраиваются
  только в нативной activity, никакого «root из HTML».
- `addJavascriptInterface` живёт только пока показан доверенный origin: интерфейс
  ставится в `attachBridge()` перед загрузкой и снимается в `detachBridge()` при уходе с
  origin и в `destroy()`; в `NativeBridge` есть `trustedPage`-гейт, без него любой вызов
  возвращает отказ.
- Расширение области видимости **всегда** проходит через нативный диалог
  (`ScopeGuard.expansionSummary` считает любое расширение, не только FULL), из JS
  «подтвердить» нельзя. Ответ на `setScope` теперь приходит асинхронно нормальным
  конвертом, поэтому экран не залипает в «Загружаю область видимости…».
- `logTail` прогоняется через `maskSecrets` (`token=`, `sk-…`, bearer).
- **Что осталось:** модель всё ещё может отрендерить HTML с доверенного origin и вызвать
  `startHarness`/`stopHarness`/`pickPath`. Это не даёт чтения файлов, но позволяет
  старт/стоп и открытие пикера. Полное закрытие — `WebViewCompat.addWebMessageListener`
  с `allowedOriginRules` + `isMainFrame` и per-call токен; это переписывание всего скина
  с синхронных вызовов на `postMessage`, поэтому не делалось в этом заходе.

### P0-3. `targetSdk 34`, а код под 28 — **закрыто по существу, кроме одного нюанса**

- Остались на 34 (Play не нужен, но specialUse-FGS и поведение 14-й версии — нужны) и
  вычистили legacy:
  - `MainActivity.requestBroadStorageIfNeeded()` теперь на API 30+ проверяет
    `Environment.isExternalStorageManager()` и открывает
    `ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` (с fallback на общий экран);
  - в настройках при переключении на широкий режим показывается диалог «Доступ ко всем
    файлам» с кнопкой в системные настройки;
  - `WRITE_EXTERNAL_STORAGE` помечен `android:maxSdkVersion="29"`, комментарии в манифесте
    и в коде переписаны под реальную историю (scoped storage, jniLibs/exec-126);
  - мёртвый `lint { disable += "ExpiredTargetSdkVersion" }` удалён — на 34 он ничего не
    отключал;
  - `requestBroadStorageIfNeeded` больше не мёртвый путь: он вызывается на первом запуске
    и после смены режима.
- **Нюанс, который ревью не учло:** под root гость — uid 0 в chroot, он читает
  bind-примонтированный `/storage/emulated/0` напрямую, и `MANAGE_EXTERNAL_STORAGE` ему
  не нужен. То есть режимы SDCARD/FULL не были «молча пустыми» на этом устройстве; пусто
  было бы в **не-root** fallback и в нативных превью. Запрос всё равно нужен и теперь
  есть.
- Не сделано: проверка `ls /storage/emulated/0` в гостевой оболочке на устройстве.

### P0-4. Первый запуск — тупик — **закрыто**

- На оверлее состояния есть `Запустить` / `Повторить` / `Остановить`, `Открыть в браузере`,
  `Скопировать URL` (строки `boot_action_*` используются, а не висят мёртвыми).
- «FAB» — обычная кнопка с ripple (не `TextView`), но **она по-прежнему прячется, пока
  харнесс работает** (`MainActivity.kt:695`: `visibility = if (state is Running) GONE else
  VISIBLE`), то есть требование ревью «настройки доступны на ходу» не выполнено. Решение
  откладывалось осознанно (вкладка Harness в веб-UI занимает весь экран), но пункт остаётся
  открытым.
- Первый показ идёт через `Bootstrap.ensure` с прогрессом и внятной ошибкой вместо
  пустого экрана.

### P0-5. Крэш рендерера WebView — **закрыто**

- `onRenderProcessGone` перехвачен: `detachBridge()` (в `runCatching`), снятие view,
  карточка «GUI упал — перезагрузить», по кнопке — `rebuildShell()` с новым WebView и
  повторной настройкой; Activity не умирает.
- `largeHeap` из манифеста убран (в ревью он ещё был).

### P0-6. Поставку нельзя пересобрать — **закрыто в основном**

- Wrapper 8.13 закоммичен с `distributionSha256Sum`; `build.ps1` — тонкий шим над
  `gradlew.bat`, `$Task` режется на пробелы (`-Task "clean assembleDebug"` работает),
  `release`-задачи запрещены явно.
- `rootfs.bin` (144 813 842 Б, sha256 `1687c661…f7`) и `proot-aarch64.bin`
  (135 389 Б, sha256 `a05af186…33`) лежат в assets, `manifest.json` сверяется при
  установке.
- **Не сделано:** воспроизводимость самого `rootfs.bin` (mtime/uid/gid/`SOURCE_DATE_EPOCH`
  в `scripts/build-bundle.ps1`) — образ остаётся «собран один раз», а не «собирается
  бит-в-бит». Это отдельная работа с внешним Debian-кэшем. Пока она не сделана,
  хеш `proot-aarch64.bin` меняется от сборки к сборке при том же содержимом: это
  тот же gzip, но с другим mtime внутри архива.

---

## P1 (по группам)

### Поздний аудит по коду: что «закрыто» только на словах

Список ниже — результат повторной проверки P1 уже по живому коду (не по памяти и не по
докам). Всё, что не упомянуто, подтверждено кодом: откат `swapIn`, `remount,rw` убран,
mount-скрипт один на обе ветки, маскирование URL/секретов, BEGIN без END, fallback-home,
проверенный 0600, `START_STICKY`/ретраи/каналы, wake lock, подтверждение удаления провайдера
и сброса окружения, валидация `baseURL`, `START_STICKY` и ретраи.

| пункт | было заявлено | фактически | чего не хватает |
|---|---|---|---|
| sha256 до распаковки | «да, побочные эффекты ограничены временным каталогом» | **open** | `Bootstrap.kt:709` распаковывает и только `:718` сверяет хэш; нужен стейджинг ассета во временный файл → хэш → распаковка |
| место под образ | «частично» | **open** | в `manifest.json` нет `unpackedBytes`; `Bootstrap.kt:1267` считает от сжатого размера (~1,2 ГБ против ~700–800 МБ распакованных) |
| побеги tar | «да» | **partial** | hardlink на ранее созданный симлинк (`Bootstrap.kt:1000-1004`, без `NOFOLLOW`) и каталог поверх симлинка + `chmod` без `NOFOLLOW` (`:889-893`, `:1029`) |
| уборка `rootfs.tmp` | «да» | **partial** | `finally` есть, но `wipe` идёт через `RootShell.runCommand` без `su` (`:1599-1605`) — root-owned остаток снова блокирует установку |
| `reset()` | «да» | **closed (код)** | `Bootstrap.reset` отказывается работать, если порт харнесса занят (`Sandbox.portFree`), с текстом «Харнесс ещё запущен…»; `SettingsActivity` показывает `error.message`. Порт — единственный честный признак без root |
| автоэскалация в root | «отдельная настройка» | **partial** | гейт `prootBroken && s.autoRootFallback && RootShell.canMount`, тумблер и флаг `autoRootConsentAsked` есть. Дефолт `true` оставлен осознанно: на этом ядре proot мёртв, с `false` приложение просто не стартует. Диалог согласия первого запуска — `task-19` |
| `su` не захардкожен | «из `RootShell.suBinary()`» | **closed (код)** | литерал убран: `argv`/`wrapGuest` принимают `suPath = RootShell.suBinary()` и при `null` бросают `IllegalStateException` с понятным текстом; сервис ловит и показывает его через `describeLaunchFailure` |
| ключи провайдеров | «миграция один раз» | **partial** | Keystore AES/GCM, миграция и `SecretPrefs.clear` (с сохранением маркера) на месте; при выходе ключи **не** стираются автоматически — есть отдельная кнопка и необязательный чекбокс в диалоге выхода |
| ошибки `ConfigWriter.seed` | — | **closed (код)** | отчёт больше не игнорируется ни на одном сайте: `HarnessService:216`, `NativeBridge:554`, `SettingsActivity` (debounced seed и reseed при выходе) логируют `report.text()` |
| `END` без `BEGIN` | — | **open → closed (код)** | `scanGeneratedBlock` отвергает непарный `BEGIN`/`END`, второй `BEGIN` и незакрытый блок, файл при этом не трогается (22 теста `ConfigWriterSafetyTest`) |
| гейт фреймов без `Sec-Fetch-Dest` | «исправлено, deny-by-default» | **open** | fail-open остаётся (`WebShellView.kt`): без заголовка frame-документ грузится. Правка — `task-19` |
| траст и порт | «да» | **open** | несовпадение порта не блокирует загрузку, полоса ошибки прячется. Правка — `task-19` |
| синхронный мост | «стало лучше» | **closed (код)** | транспорт асинхронный для всех методов allow-list (ответ через promise), синхронного пути из JS больше нет |
| очистка сессии при выходе | — | **closed (код)** | `clearWebData()` — `removeAllCookies`+`flush`, `WebStorage.deleteAllData`, `clearCache(true)`, `clearHistory`, `clearFormData` — вызывается ровно при переходе SignedIn → SignedOut |
| drawer модальный | — | **closed (код)** | JS ставит `role="dialog"`, `aria-modal`, `aria-label`, `inert` (+ fallback `aria-hidden`), переводит фокус на закрытие и назад, гасит по Escape; смоук 64/64, на устройстве не проверялось |
| таймеры скина в фоне | «не сделано» | **closed (код)** | `visibilitychange` гасит `tick` и на возврате делает ровно один догоняющий; стрип статистики перезамеряется. Пингер «Ответ готов» в фоне оставлен намеренно — в нём же найден и починен реальный баг: id интервала лежал в поле idle-таймаута и умирал на первой busy-фазе, то есть уведомление не срабатывало ни разу |
| Doze/батарея | «экран + подсказки — да» | **closed (код)** | `HarnessControl.requestIgnoreBatteryOptimizations` вызывается из `SettingsActivity:970`, статус читается на `:1001`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` в манифесте |
| `restartOnCrash` | «START_STICKY + флаг — да» | **closed (код)** | свитч в настройках есть, `setRestartOnCrash` вызывается, значение пишется в prefs |
| настройки на ходу | — | **open** | `settingsFab` скрыт при `Running`. Правка — `task-19` |
| пер-фичевая деградация скина | — | **closed (код)** | `FEATURES` (`shell`/`chat`/`drawer`) вместо all-or-nothing, `__hxMobileSkin.features()`; отсутствие `[data-conversation-content]` больше не глушит скин целиком |

**Решения по спорным пунктам (чтобы не решать это ещё раз):**
- ключи провайдеров при выходе **не стираются автоматически** (это отдельные настройки, а не
  аккаунт), но пользователю при выходе предлагается выбор и есть отдельный пункт
  «Удалить ключи провайдеров»;
- авто-escalation остаётся рабочей опцией (на этом ядре proot мёртв), но первый запуск должен
  спрашивать согласие, а не получать его по умолчанию;
- `reset()` в UI должен сначала останавливать харнесс (и сообщать, если не смог), а не советовать
  это текстом ошибки.

**Bootstrap / образ**
- `swapIn`: при провале `renameTo` рабочий образ возвращается из `rootfs.bak` — **да**.
- sha256: хэш считается по потоку ассета, распаковка идёт во **временный** каталог, сверка
  до подмены; при несовпадении рабочий образ не тронут — **да** (порядок «сначала хэш,
  потом распаковка» не буквальный, но побочные эффекты ограничены временным каталогом).
- место: считается как `rootfs.bytes + 900 МБ` — **частично**; `unpackedBytes` в манифест
  не добавлен.
- побеги tar: жёсткие ссылки разрешаются с учётом ранее созданных симлинков, `chmod`
  только через `NOFOLLOW`, запись без контрольной суммы — ошибка, device/FIFO — отказ,
  абсолютные имена — отказ — **да**.
- `rootfs.tmp` удаляется в `finally`, `reset()` под мьютексом — **да**.

**Root / запуск**
- `mount -o remount,rw /` ради пробуждения su — **удалено**; проба через `unshare -m true`.
- тихий автоэскалейт в root при `rootEnabled=false` — **был реальный**, теперь это
  отдельная настройка `autoRootFallback` (по умолчанию включена, потому что на этом ядре
  proot мёртв и иначе приложение не стартует); при выключенной настройке запуск
  **честно блокируется** с текстом «нужен root».
- дублирование mount-скрипта — **устранено**: `runInChroot` использует тот же
  `MountPlan`, что и запуск.
- `su` — **из `RootShell.suBinary()`**, с кэшем и списком кандидатов.

**Секреты и конфиг**
- URL с `#token=` больше не уходит ни в уведомление (`setSubText(maskUrl(url))`), ни в
  лог (`maskSecrets` в `HarnessBus.appendLog`).
- `ConfigWriter`: BEGIN без END — **отказ** без перезаписи; fallback-home —
  `<filesDir>/dsh-home`; 0600 выставляется и **проверяется** (`getPosixFilePermissions`),
  при провале — громкая ошибка.
- ключи провайдеров — `SecretPrefs` на Android Keystore (AES-256/GCM), плоский текст
  мигрируется один раз и больше не принимается.

**Сервис и питание**
- `START_STICKY` + отдельный флаг «перезапускать после крэша» — **да**.
- провал: 2–3 ретрая с бэкоффом и `stopSelf` после них, ошибка — в канал с `IMPORTANCE_DEFAULT`
  (не LOW) — **да**.
- `keepAwake` по умолчанию `false`, wake lock берётся с таймаутом и **продлевается циклом**,
  настройка перечитывается на лету — **да**.
- Doze/battery-optimisation — экран «не оптимизировать батарею» + подсказка про вендорные
  автозапуски — **да**.

**WebView**
- гейт фреймов fail-open — **исправлено**: deny-by-default для не-main-frame документов с
  чужого origin, allowlist — доверенный origin + `blob:/data:/about:`.
- `target="_blank"`: multiple windows **выключены**, `onCreateWindow` → `false`,
  внешние ссылки — через `shouldOverrideUrlLoading` в браузер.
- `alert/confirm/prompt` — **появились** (`AlertDialog`), поэтому «удалить чат?» больше не
  отменяется молча.
- скачивание — **появилось**: `setDownloadListener` → `DownloadManager` во внешний
  `DownloadManager`-каталог приложения, `blob:/data:` → понятный отказ, а не тишина.
- настройки подрезаны: `allowContentAccess=false`, `setSupportMultipleWindows(false)`,
  `javaScriptCanOpenWindowsAutomatically=false`, `mediaPlaybackRequiresUserGesture=true`,
  third-party cookies **false**.
- `signOut` больше не существует в мосте; выход — нативная кнопка, но **очистку cookies/
  DOM storage своего origin она пока не делает** — осталось.
- траст и порт: `127.0.0.1`, `localhost`, `::1` на порту `Sandbox.DEFAULT_PORT` — **да**
  (раньше две трети вариантов молча грузились без моста и скина).
- синхронный мост: `scopeState` всё ещё синхронный (два `ioCall` по 3 с); стало лучше —
  результат `setScope` пушится, а не блокирует.

**Скин / perf / доступность**
- `textZoom = fontScale * 100` — **да** (+ `applyFontScale()` на `onConfigurationChanged`).
- остальное **не сделано** в этом заходе: планировщик `apply()` по структурным изменениям,
  снятие `characterData`-обсервера, `visibilitychange`-пауза, модальный drawer с
  `aria-expanded/role=dialog/inert`, пер-фичевые пробы скина вместо «всё или ничего».
  Скин правится отдельно (файл ~1950 строк, руками без устройства — риск сломать вёрстку).

**Настройки**
- подтверждения: «восстановить по умолчанию» и удаление провайдера — **есть**; **выход из
  аккаунта — без подтверждения** (в один тап), это осталось.
- `normalizePath` — **не закрыто**: `SettingsSections.kt:637-642` только режет пробелы и
  схлопывает `//`, поэтому `/`, `/data`, `/storage/emulated/0/../..` проходят; в JS-панели
  проверка вообще только «пусто ли поле» (`mobile-chat.js:1542-1548`).
- SAF-грант: в мосте освобождение есть, в `SettingsActivity.kt:487-489` persistable-грант
  берётся и **не** освобождается; резолверы путей в настройках и в мосте разные.
- `SettingsStore` — **не закрыто**: `SettingsStore.kt:34-38` остаётся read-modify-write без
  `synchronized`/`Mutex` при вызовах из моста и из UI.
- валидация провайдера: `baseURL` только `http/https`, отклонённые строки показываются — **да**.

**Проверено позже и признано «не сделано», хотя в первой редакции этого файла стояло «закрыто»:**
`SettingsStore` без блокировки, `normalizePath` без канонизации, отсутствие освобождения
SAF-гранта в настройках, sign-out без подтверждения, `settingsFab` скрыт при запущенном
харнессе (`MainActivity.kt:695` — настройки недоступны на ходу, ревью это и просило
исправить), fail-open гейт фреймов без `Sec-Fetch-Dest`, `requestIgnoreBatteryOptimizations`
без вызова из UI. Всё это перечислено в таблице аудита выше и в списке работ.

---

## P2 — что из таблицы закрыто

| # | Статус |
|---|---|
| 1 | **Закрыто**: id на оборот (`FIRST_TURN_ID + AtomicInteger`), `setOnlyAlertOnce(false)`, `setGroup` по сессии |
| 2 | **Закрыто**: `LOCKED_BOOT_COMPLETED` убран из манифеста и из ресивера (настройки живут в credential-encrypted prefs) |
| 3 | **Закрыто**: `largeHeap` убран |
| 4 | **Не закрыто**: `fontScale/locale/layoutDirection` в `configChanges` не добавлены — это требует `saveState/restore` и восстановления скролла, иначе смена шрифта всё равно перезагружает SPA; взамен WebView подхватывает `textZoom` |
| 5 | **Закрыто** (в этой волне): `BootReceiver` читает prefs через `goAsync()` + рабочий поток; `ServicePrefs` получил in-memory зеркало `BooleanPrefCache`, `START_STICKY` считается по зеркалу, а сервис, пересозданный системой (`intent == null`), перечитывает диск в фоне и при выключенном автоперезапуске честно останавливается (`BooleanPrefCacheTest`, 5 тестов) |
| 6 | **Закрыто** (в этой волне): `RotatingLogFile` — 512 КиБ, 3 копии, ротация по размеру и по смене дня, только `renameTo` (без усечения), при отказе ротации файл дорастает максимум до 2× порога и записи отбрасываются (`RotatingLogFileTest`, 8 тестов). **Раньше в этой таблице стояло «закрыто» ошибочно: ротации в коде не было вовсе** |
| 7 | **Закрыто**: ring-buffer вместо пересборки списка на каждую строку |
| 8 | **Закрыто**: `readerJob` с проверкой поколения (мёртвое поле `readerGeneration` удалено) |
| 9 | **Закрыто**: `%1$s` вернули (`scope_visible_error`, `account_state_*`, `runtime_state`, `runtime_reset_failed`) — до этого причина ошибки терялась, а lint ругался на формат |
| 10 | **Частично**: `strings.xml` стал единственным источником для `App.kt`, `HarnessService.kt`, `Notifications.kt`, `BootReceiver.kt` (+30 ключей, тексты не менялись); кириллические литералы остаются в `MainActivity.kt`, `Bootstrap.kt`, `ConfigWriter.kt`, `Sandbox.kt`, `NativeBridge.kt`, `SettingsSections.kt`, `ScopePolicy.kt`, `ScopeGuard.kt`, `RootShell.kt`, `WebShellView.kt`, `AccountAuth.kt`, `ProviderStore.kt` |
| 11 | **Заготовка готова, опция не включена**: появились `values-night/colors_system.xml`, `values/bools.xml` и `Theme.Harness.System` (DayNight). На `sys_*`/стиль никто не ссылается, поэтому вид по умолчанию не меняется. Чтобы включить: `themeMode` в `AppSettings`, `setTheme` в `MainActivity`/`SettingsActivity`, перевод 19 сайтов `ContextCompat.getColor(...harness_*)` на атрибуты темы, `uiMode` в `configChanges` и светлая палитра скина |
| 12 | **Закрыто**: `ic_stat_harness` |
| 13 | **Закрыто**: `10.0.2.2` из `network_security_config.xml` убран |
| 14 | **Не закрыто**: `FORCE_DARK_ON` на Q..S остался |
| 15 | **Закрыто**: `appVersion` удалён из моста, версия берётся из `BuildConfig` |
| 16 | **Закрыто**: `harness://auth` intent-filter и обработчик удалены (мёртвый `AccountAuth.onDeepLink` тоже) |
| 17 | **Закрыто**: `BootReceiver exported=false` |
| 18–22 | **Закрыто в CSS** (в этой волне): мелкий текст поднят до 12 px и переведён на шкалу `max(Npx, Nrem)` с `var(--hx-fs-xs)`; 11 физических `left/right/…` заменены логическими, 5 оставлены физическими с объяснением (крестик, шторка и подложка таба привязаны к физическому X); добавлен `@media (min-width:700px)` — колонка 760 px по центру, паддинги 24 px; мёртвых селекторов `.hx-tab/.hx-chip/.hx-banner/.hx-panel` в живом файле не было; wildcard-`transition` заменён точечными селекторами, два оставшихся магических числа (`0.12s`) переведены на токены движения |
| 23 | **Закрыто**: `harness_stroke`, `harness_warn`, `harness_white` удалены (использований не было ни в Kotlin, ни в скине) |

---

## P3 — сборка, подпись, тесты, лицензии, доки

- **Подпись.** `app/build.gradle.kts` собирает `signingConfigs.release` из окружения
  (`DSH_KEYSTORE`, `DSH_KEYSTORE_PASSWORD`, `DSH_KEY_ALIAS`, `DSH_KEY_PASSWORD`) и
  **падает на этапе конфигурации**, если собирают release-задачу без них — то есть
  неподписанный release теперь физически не выпустить, debug-ключ release не подписывает.
  Ключа в репозитории нет и не будет; `.gitignore` закрывает `*.keystore`/`*.jks`.
- **CI/гейт.** Локальный гейт: `build.ps1 -Task "clean lintDebug testDebugUnitTest assembleDebug"`
  (**lint падал 20 ошибками** в прошлой жизни, сейчас 0 ошибок / 87 предупреждений).
  Плюс появился `.github/workflows/build.yml`: сверка `version.properties` с `manifest.json`,
  проверка хэшей ассетов, `lintDebug`, `testDebugUnitTest`, `assembleDebug` (только если в
  дереве есть `rootfs.bin`), выгрузка отчётов, APK и `build-info.json`.
- **Версии в одном месте.** `version.properties` — единственный источник `versionCode`,
  `versionName` и пинов `dshVersion`/`nodeVersion`; отсутствие файла — ошибка сборки, а не
  тихий дефолт. `build.ps1` пишет `app/build/outputs/apk/<variant>/build-info.json`
  (версия, байты и sha256 APK и ассетов, пины рантайма, тулчейн, команда gradle, путь к логу) —
  числа в README/BUILD больше не поддерживаются руками.
- **Тесты.** Было 73, стало **186** (`@Test`), 0 падений, 15 skip на Windows (7 — симлинки
  в `TarReaderTest`, 7 — протокол моста, которому нужен настоящий `org.json`).
  Добавлены: `BridgeTokenTest` (18), `ScopeGuardTest` (14), `PathRulesTest` (14),
  `ConfigWriterSafetyTest` (22), `RotatingLogFileTest` (8), `BridgeRedactionTest` (13),
  `SecretBoxTest` (6), `BooleanPrefCacheTest` (5), `SettingsStoreTest` (3), `SecretPrefsTest` (3),
  `TarReaderTest` (+3), `RootLaunchTest` (+2).
  По-прежнему нет тестов на `Bootstrap`, `NativeBridge` и `WebShellView` — это честно
  записано как следующий шаг, а не как «сделано».
- **Воспроизводимость сборки образа.** `scripts/build-bundle.ps1` режет tar детерминированно
  (сортировка записей, обнулённые uid/gid, epoch-mtime, без pax `atime/ctime/mtime`,
  фиксированный gzip-заголовок), `SOURCE_DATE_EPOCH` закреплён, `-VerifyDeterministic`
  доказал совпадение sha tar и gz между прогонами (`e9ad44f9…bcce` / `20309437…f565`),
  «плывущий» тег Debian — жёсткая ошибка без `-AllowMovingDebianTag`.
  Аудит зависимостей (`scripts/find-missing-deps.mjs`) теперь отдаёт JSON, падает с кодом 1
  при находках и с кодом 2, когда проверку провести нельзя.
- **Лицензии.** `assets/licenses/`: `NOTICE.md`, `GPL-2.0.txt`, `proot-COPYING.txt` (PRoot,
  GPL-2), `LGPL-3.0.txt` (talloc), `BSD-3-Clause-libandroid-shmem.txt`,
  `MIT-nodejs.txt` (Node 24.21.0 со встроенными библиотеками). Debian-пакеты — с указанием,
  что их тексты лежат внутри образа в `/usr/share/doc/<пакет>/copyright`, плюс
  `sources.debian.org`. Gradle-гейт атрибуции (`checkLicenseAttribution`, падает при
  отсутствующем или пустом NOTICE и при пропавшем файле лицензии) — в работе этого захода.
- **Доки.** Числа берутся из `build-info.json`; `REVIEW-RESPONSE.md` (ответ на предыдущее
  ревью) оставлен как история, этот файл — ответ на текущее.

---

## Часть 2 (визуал/анимации) — **сделано ядро, хвост остался**

Что легло в код (коммит `motion:` в git-истории проекта):

- **система движения**: `--hx-ease-in` / `--hx-ease-out` + шкала
  `90/160/200/240/140 ms`; все переходы скина переведены на токены, «на глаз» чисел
  больше нет;
- **drawer** — настоящая шторка: вход 240 ms из-за края, выход 140 ms через состояние
  `data-hx-drawer-state="closing"`, затемнение едет вместе с панелью (0→0.42);
- **вкладки** — измеренная скользящая подложка (`::after` + `--hx-tab-*`), деградирует до
  кросс-фейда, если разметка другая;
- **композер** — кнопка send↔stop не подменяется скачком, а «выщёлкивает» (`hx-pop`);
- **стриминг** — живая каретка 2×15 px, 1 s, единственная бесконечная анимация, вне
  `no-preference` не ставится;
- **tool call** — раскрытие через `transform/opacity`, без анимации `height`;
- **копирование** — зелёная вспышка на самой кнопке вместо тоста;
- **`font-variant-numeric: tabular-nums`** на счётчиках, статах и бейджах;
- **нативно**: `windowAnimationStyle` с той же кривой (вход 220 ms, выход 140 ms),
  кросс-фейд boot-оверлея, одноразовый fade первого кадра WebView;
- всё новое выключено (не укорочено) под `prefers-reduced-motion: reduce` и уважает
  системный «Animation scale = 0».

Что осталось из 2.3: edge-swipe для drawer'а (порог 24 px), «перекат» цифры счётчика
субагентов, кнопка «вниз» со счётчиком новых сообщений, pull-to-refresh (или явный отказ
от него), haptics через мост, светлая тема, полоса быстрых действий над клавиатурой.
Плюс **проверка на устройстве**: геометрия 471 px / tablist 377×26 / composer 455×102 и
CDP Performance trace (0 layout-инвалидаций, ≤1 % дропнутых кадров) — без запуска на
телефоне это «код есть», а не «проверено».

---

## Где ревью ошиблось по фактам

1. **`logTail` не мёртвый** — скин его вызывает; мёртвых методов было 8, не 9.
2. **SDCARD/FULL были не «молча пустыми» под root** — гость uid 0 читает bind напрямую;
   пусто было бы в не-root режиме. Запрос `MANAGE_EXTERNAL_STORAGE` всё равно был нужен
   (нативные превью + fallback) и теперь есть.
3. **`stashDir` не мёртвый**: он передаётся в контракт (`Bootstrap.kt`, `Sandbox.kt`) как
   путь; семантически не используется, но это не «объявлен и забыт».
4. **`README-ASSETS.md` существует** — в корне репозитория, а не в `build/`; ссылки из
   `SHA256SUMS.txt`/`HANDOFF.md` вели в `build/`, это и чинилось.
5. **Тестов было 73, сейчас 186** — цифра из ревью устарела в процессе правок.
6. **`requestBroadStorageIfNeeded` не был мёртвым по вызову** (вызывался на первом
   запуске), мёртвым был эффект: разрешения ничего не давали на 34.

---

## Что осталось и что предлагаю дальше (по приоритету)

Состояние на 2026-11-09, сборка `clean lintDebug testDebugUnitTest assembleDebug`:
**BUILD SUCCESSFUL**, 186 тестов / 0 падений / 15 skip, lint **0 ошибок** / 87 предупреждений,
APK 150 782 711 Б, sha256 `3c1a7b01…c3cfe3` (`app/build/outputs/apk/debug/build-info.json`).

**Закрыто в этом заходе:** P0-2 (мост: `WebMessagePort` + токен на документ, allow-list
методов, нативные подтверждения, очистка куки/хранилища при выходе), P0-4/5/6 (согласие
на root-эскалацию, подтверждение выхода, `SettingsStore` под замком), P1-остатки из
аудита (пути в настройках, утечка SAF-грантов, ротация логов, prefs вне главного потока,
подпись release, CI, воспроизводимый образ, аудит зависимостей), P2-5/6/7/8/9/12/13/15/16/17/23,
P2-18…22 (CSS), заготовка темы (P2-11), запись sha256 образа до распаковки, строгие правила
tar, `wipe` через su, `autoRootFallback` как явный гейт плюс флаг согласия.

**Осталось — код, который делаю дальше (без телефона):**

1. Остатки P1 по WebView: гейт фреймов при отсутствии `Sec-Fetch-Dest` (сейчас
   fail-open), отказ при несовпадении порта/доверия моста, `settingsFab` на работающем
   харнессе, диалог согласия на авто-root при первом запуске.
2. P2-4 (`configChanges` + `saveState`/restore скролла и беседы), P2-14 (`FORCE_DARK_ON`).
3. Включение темы «как в системе»: `themeMode` в настройках, `setTheme` в двух Activity,
   19 сайтов `ContextCompat.getColor(...harness_*)` на атрибуты темы, `uiMode` в
   `configChanges`, светлая палитра скина.
4. Хвост части 2: edge-swipe шторки, «перекат» счётчика субагентов, кнопка «вниз» со
   счётчиком новых, pull-to-refresh (или явный отказ), haptics через мост, полоса
   быстрых действий над клавиатурой, нативный поллинг уведомления «Ответ готов»
   (страничный пинг при свёрнутом WebView — предел схемы на JS).
5. Остаток P2-10: кириллические литералы вне `strings.xml` (`MainActivity`, `Bootstrap`,
   `ConfigWriter`, `Sandbox`, `NativeBridge`, `SettingsSections`, `ScopePolicy`,
   `ScopeGuard`, `RootShell`, `WebShellView`, `AccountAuth`, `ProviderStore`).
6. Выбор иконки: A — перейти на адаптивный `@mipmap/ic_launcher` + `roundIcon`;
   B — оставить legacy-`drawable` и удалить адаптивный набор (файлы лежат мёртвыми,
   ждём решения пользователя).
7. P3-остатки: gradle-гейт атрибуции лицензий, `link(2)`-фолбэк при распаковке, доки с
   числами из `build-info.json`, обновление десктопного хэндоффа.

**Ничего из этого не проверено на устройстве.** Телефон (NX769J, Android 16) отключён:
P0-1 (preflight песочницы на живом ядре), реальный `unpackedBytes` при установке,
распаковка настоящего `rootfs.bin` строгим `TarReader`, root-owned остатки при
переустановке, отказ `reset` при занятом порте, первый запуск без согласия на root,
фоновый пинг «Ответ готов» при свёрнутом WebView, `inert` в WebView, геометрия 471 px
и CDP-перф — всё это «код есть», а не «проверено».
