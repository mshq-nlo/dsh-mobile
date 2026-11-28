# Ответ на ревью (06.11.2026)

Что сделано по каждому замечанию. Сборка: `dev.mshq.harness`, `versionName 0.2.0`, `minSdk 26`, `targetSdk 34`, arm64-v8a.

## 1. Поверхность JS-моста

**Было.** Внутрь WebView пускался любой URL с hostname `127.0.0.1`/`localhost` на любом порту, `addJavascriptInterface` стоял на всё время жизни WebView, то есть интерфейс видели и сторонние фреймы.

**Стало.**
- `WebShellView.isTrustedOrigin()` требует точного совпадения: схема `http`, хост `127.0.0.1`, порт `Sandbox.DEFAULT_PORT` (= `HARNESS_PORT` в `Contracts.kt`, тот же const, из которого лаунчер собирает `--port`). Второго литерала `7801` в коде не осталось: `Contracts.HarnessSpec.port`, `Sandbox.DEFAULT_PORT` и `AccountAuth.begin()` берут одно значение.
- Всё, что вне origin: главный кадр — наружу через `ACTION_VIEW` (только `http`/`https`/`mailto`/`tel`; `intent:`/`file:`/`content:` отклоняются), субфреймы — блокируются. `blob:`/`data:`/`about:` разрешены: они наследуют origin страницы.
- `attachBridge()`/`detachBridge()`: интерфейс ставится перед загрузкой доверенной страницы и в `onPageStarted`, снимается при уходе с origin и в `destroy()`. `BOOT_JS` и вставка скина тоже только на доверенном origin.
- Дополнительная страховка от фреймов: `shouldInterceptRequest` отдаёт пустой 403 на документ `iframe`/`embed`/`object` с чужого origin (`Sec-Fetch-Dest`).
- Переход на `WebMessageListener` **не делали**: скин синхронно вызывает `HarnessNative.*` из десятков мест и получает строку JSON обратно; асинхронный `postMessage` потребовал бы переписать весь скин ради того же результата. Привязка интерфейса к origin и к кадру здесь закрывается сменой модели навигации, а не сменой API.

Проверено на устройстве: страница `http://127.0.0.1:7801/` поднимается, мост виден (`typeof HarnessNative === "object"`, 17 методов), скин и статус-строка на месте. Навигация на чужой origin проверена по коду и логам, полный сценарий «сторонний локальный сервер на другом порту» вживую не воспроизводился.

## 2.1. Переключатель «Домашний каталог агента»

**Было.** Тумблер обещал управлять доступом к `~/.dsh` и рабочей папке, но `ScopePolicy.home()` монтировал `$HOME`/`workspace` всегда.

**Стало.** Убрать эти бинды нельзя: `dsh` держит в `$HOME` конфиги, сессии и кэш node, а лаунчер стартует его с `-w /home/dsh/workspace`; без writable `$HOME` CLI умирает до открытия порта. Поэтому выбран честный вариант — врать в UI перестали:
- `ScopePolicy.home()` документирован: `$HOME`, `workspace`, `/tmp`, `logs`, кэш монтируются всегда, `includeHome` управляет только read-only биндами Termux-домов (`termux()`) и списком того, что показывается как видимое;
- в мобильном скине строка переименована в «Доступ к Termux-дому» с описанием, которое говорит ровно это.
Полная изоляция `$HOME` от агента потребовала бы запускать `dsh` не под root и с отдельным uid — это отдельная работа, а не переключатель.

## 2.2. API-ключи доступны агенту

Проверено и подтверждено: `ConfigWriter` пишет секреты провайдеров и grant авторизации в `$HOME` харнесса внутри rootfs, а гость работает под root, поэтому 0600 не защищает — процесс читает файл как свой. Что сделано: в секции провайдеров появилось предупреждение (`providers_secrets_warning`), в `docs/SCOPES.md` — раздел «Что агент видит и может прочитать» с прямым текстом, что это осознанный риск. Реально помогает только non-root запуск гостя с отдельным uid — не сделано, в планах.

## 2.3. Сетевая политика не была подключена

**Стало.** `AndroidManifest.xml`: `android:networkSecurityConfig="@xml/network_security_config"` и `android:usesCleartextTraffic="false"`. Конфиг разрешает cleartext только `127.0.0.1`, `localhost`, `10.0.2.2`; всё остальное — только HTTPS с системными якорями.

## 2.4. Откат при неудачном обновлении

**Было.** Новый образ распаковывался, подменял рабочий, и только потом проверялся; при провале `stamp` удалялся, а предыдущая копия стиралась — то есть сломанный бандл мог уничтожить рабочее окружение.

**Стало.**
- `verify(app, bundle, rootDir)` умеет проверять не только установленный `rootfs`, но и свежераспакованный `rootfs.tmp`: chroot-проба (`/bin/sh -c echo chroot-ok`, затем `node --version`) идёт **до** подмены. Не прошло — `rootfs.tmp` стирается, рабочий `rootfs` не тронут.
- `swapIn()` больше не стирает бэкап: предыдущая генерация остаётся как `rootfs.bak-<ts>` (хранится одна, старые чистит `pruneOldBackups`). Это же использует `reset()`.
- `postInstall()` (раскладка конфигов) выполняется уже после успешной подмены.

## 2.5. OpenCode Zen

Выпилен полностью, вариант «вернуть запуск» не выбирали. Удалены: `providers/ZenShim.kt`, `assets/zen/*` (шим, package.json, seed-сессия), `docs/ZEN.md`; из `Contracts`/`SettingsStore`/`ProviderStore`/`ConfigWriter`/`SettingsActivity`/`strings.xml` убраны `ZenConfig`, `AppSettings.zen`, `ProviderKind.OPENCODE_ZEN`, встроенный провайдер `opencode-zen`, `ZEN_*`-константы, `seedZen`, zen-ветка credentials и zen-блок `harness-mobile.json`. Старые prefs с ключом `zen` игнорируются: неизвестный ключ не роняет парсинг, а строка провайдера с неизвестным `kind` отбрасывается, чтобы мёртвый маршрут на `127.0.0.1:8788` не воскрес.

## 2.6. Выбор папки

`NativeBridge.pickPath()` теперь запускает пикер через `host.runOnUiThread` (метод `@JavascriptInterface` вызывается не на UI-потоке), защищён от двойного запуска (`pickerBusy`). `onTreePicked` валидирует URI: принимается только `com.android.externalstorage.documents`, `DocumentsContract.getTreeDocumentId`, тома `primary`/`home`/`XXXX-XXXX` → реальный путь `/storage/...`; неизвестный провайдер (Downloads/Drive/MTP) больше не возвращается как «путь», а отдаёт `{error: ...}` в `window.HarnessUI.onPathPicked` плюс toast. Persistable-грант берётся на успешный выбор и отпускается при отмене, отказе, замене и в `destroy()`.

## 3. Шапка чата на телефоне

В мобильном скине (`assets/skin/mobile-chat.css`/`.js`) поправлена строка состояния сессии: бейдж количества субагентов сжимается в одну строку и не ломает заголовок, вкладки `Chat`/`Trajectory` читаемы на 471 px (компактные паддинги, горизонтальный скролл вместо обрезки). Клик по бейджу по-прежнему открывает список субагентов — это поведение самого DSH, его не трогали.

## 4. Package name и targetSdk

- `applicationId` = `dev.mshq.harness` (Kotlin-пакет и `namespace` остались `dev.mshq.harness`, чтобы не переписывать 24 файла и ресурсы). Суффикс `.debug` убран, `isDebuggable = false`.
- `targetSdk` = 34. Проверено на устройстве: chroot-путь запускает `node` под root и работает, `HarnessService` стартует как `specialUse` FGS (`startForegroundCount=1`), harness отвечает на `http://127.0.0.1:7801` (401 без токена).
- Цена повышения: Android 10+ (targetSdk ≥ 29) запрещает `execve` файлов из app-private storage — proot из `files/proot/bin/proot` падал с кодом 126. Поэтому proot теперь едет как нативная библиотека: `app/src/main/jniLibs/arm64-v8a/libproot.so` (+ `libtalloc.so`, `libandroid-shmem.so`), `android:extractNativeLibs="true"`, `packaging.jniLibs.useLegacyPackaging = true`; запускается копия из `nativeLibraryDir`, а `libtalloc.so.2` подставляется симлинком (`ensureProotLibAliases`), `LD_LIBRARY_PATH = files/proot/lib:nativeLibraryDir`. Проверено: `/data/app/.../lib/arm64/libproot.so --version` печатает баннер proot. Полный no-root запуск харнесса на этом устройстве не тестировался — root здесь выдан всегда.

## 5. Инцидент 07.11.2026: приложение перестало пускать внутрь

**Симптом.** Экран «Ошибка», лог: `Cannot run program "su" (in directory "…/files/dsh-home"): error=13, Permission denied`. Root приложению был выдан (в allowlist KernelSU есть `dev.mshq.harness` → `u:r:ksu:s0`), так что дело было не в нём.

**Причина.** Гость работает под root, и кто-то внутри песочницы оставил `files/dsh-home` владением `root` с правами `0700`. Приложение (`u0_a589`) не может войти в собственный каталог, а лаунчер запускал `su` с `ProcessBuilder.directory(File(spec.homeDir))` — `chdir` падал с `EACCES` ещё до `execve`, поэтому ошибка выглядела как «нет root».

**Исправления (сборка от 07.11).**
- `HarnessService`: убран `pb.directory(…)`; рабочий каталог задаёт сам скрипт запуска (`cd $ROOT/work`, `proot -w /work`), поэтому права на `dsh-home` больше не влияют на старт.
- `Bootstrap.repair(ctx)` вызывается на **каждом** старте (а не только при установке образа): `chown <uid>` + `chmod 0771` для `files`, `dsh-home`, `.dsh`, `workspace`, `tmp`, `logs`, `cache`, `proot`, `rootfs`. Root игнорирует владельца, поэтому гостю это не мешает.
- Текст ошибки: при `error=13`/«Permission denied» показывается «не удалось запустить su: каталог данных приложения недоступен приложению (владелец root?) — «Повторить» исправит права через root», а если `su` реально нет — «нет root: суперпользователь не выдан этому приложению».

**Проверено на устройстве:** каталог искусственно возвращён в `root:root 0700`, приложение запущено — `files/dsh-home` снова `u0_a589:u0_a589 0771`, харнесс поднялся (`http 401`, `node … lib/bin.js web` с ppid приложения). Разбор — в `docs/TROUBLESHOOTING.md`, раздел «Cannot run program "su"… error=13».

## 6. «Браузерность»: выделение текста и анимации

Замечание пользователя после теста: «можно выделить любой текст, как в браузере, анимаций почти нет; если будешь делать анимации, сразу делай плавными».

**Выделение.** WebView вёл себя как страница: каретка и системное меню копирования появлялись на вкладках, заголовке, кнопках, плюс серый прямоугольник тапа. Теперь `html`/`body` — `user-select: none`, `-webkit-touch-callout: none`, `-webkit-tap-highlight-color: transparent`; выделение включено точечно: `[data-chat-flow]` и его потомки (сообщения пользователя, ответы ассистента, вывод инструментов, ошибки хода), `pre`/`code`/`kbd`/`samp`, `input`/`textarea`, `div[contenteditable="true"]` (композер — это именно contenteditable). Шапка, таб-бар, бейдж субагентов, actions под сообщением, ящик сессий и чипы явно выключены ещё раз, чтобы выделение не «протекало» от родителя.

**Анимации.** Только `transform` и `opacity` (композитор, без пересчёта layout), один easing `cubic-bezier(0.2, 0, 0, 1)`: 90 мс на нажатие (`scale(0.97)`), 160 мс на смену фона/цвета пилюль `Chat`/`Trajectory` и кнопок, 180 мс на появление панели настроек, 200 мс на вход нового сообщения (`opacity 0→1` + `translateY(6px)→0`). Новые сообщения помечает `MutationObserver` по `[data-chat-flow-kind]`, с двумя ограничениями: пачка больше трёх узлов считается открытием сессии и не анимируется, а класс снимается на `animationend`; при `prefers-reduced-motion: reduce` наблюдатель вообще не ставится. Ничего не анимируется на скролле, ресайзе и открытии клавиатуры: композер, скролл-порт и шапка держат прежнюю геометрию.

**Проверено по CDP на живой странице:** `user-select` = `none` для `body`, кнопки шапки и вкладки; `text` для узла сообщения, markdown-абзаца, `code` и композера; `tap-highlight` = `rgba(0,0,0,0)`; переходы на кнопках/вкладках присутствуют; подставленный в поток узел получает `hx-enter` и теряет его по завершении анимации. Геометрия не изменилась: tablist `377×26` @ `(56,36)`, `Chat 43×26`, `Trajectory 70×26`, `docOverflow = 0` при `vw = 471`.

## Отдельно: web-дебаг

`WebView.setWebContentsDebuggingEnabled(BuildConfig.WEBVIEW_DEBUG)`; флаг задаётся только переменной окружения при сборке (`DSH_WEBVIEW_DEBUG=1`), в обычной сборке `false`. Это нужно, чтобы можно было снимать CDP-замеры скина на живой странице, и при этом в релизе DevTools закрыты.