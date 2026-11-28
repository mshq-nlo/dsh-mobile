# Harness Mobile

Android-обёртка штатного GUI **DeepSeek Harness**: приложение поднимает настоящий
`dsh web` (Node 24.21.0) внутри Debian-окружения на телефоне и показывает его
веб-интерфейс в WebView. Это не «мобильная версия» харнесса: в WebView загружается
тот же React-клиент, что и на десктопе, только сервер локальный. Сверху
накладывается мобильный чат-скин, чтобы это выглядело как обычный мессенджер
(страница, мост и скин проверены на устройстве; точные CDP-замеры снимались на
более ранней сборке).

Текущая версия — **1.0.0** (versionCode 3). Проект экспериментальный и
распространяется как есть, без гарантий: см. [Ограничения](#ограничения) и
[LICENSE](LICENSE).

**APK самодостаточен.** Всё окружение — Debian 12 bookworm-slim arm64, Node 24, pnpm
11.28.5, дерево `@deepseek-ai/dsh` 0.2.1-rc.5 и host-proot — лежит внутри APK. При первом
запуске **ничего не скачивается**: приложение распаковывает ассеты в свой приватный
каталог. Ни `apt-get`, ни `npm install` на устройстве не выполняются. Исключение —
плагины: явная команда `dsh plugin add` запускает pnpm и ходит в реестр npm; ставит
она их в постоянный профиль (`$DSH_HOME/profiles/<profile>`), поэтому они переживают
обновление образа.

**Запуск — chroot из-под root.** Termux-сборка proot на проверенном ядре (Android
16, RedMagic NX769J, KernelSU) не может выполнить программу внутри образа:
`proot error: execve("/usr/bin/sh"): No such file or directory`. Обычный `chroot`
работает: `chroot <rootfs> node --version` → `v24.21.0`, `dsh web` печатает
`dsh web: http://127.0.0.1:7801/?token=…` и отдаёт клиента по этому адресу. Поэтому
основной лаунчер — `su -c "exec unshare -m -- sh -c '<монтирования>; exec chroot
<rootfs> … node bin.js web …'"`, proot оставлен как fallback для устройств, где он
не сломан. Приложение само определяет, что proot не работает, и поднимает
root-режим, если `su` и `unshare -m` доступны.

Приложение ставится как `dev.mshq.harness`: с версии 1.0.0 совпадают applicationId и
Kotlin `namespace`, так что имя пакета, имя процесса и разрешение в менеджере
суперпользователя — одно и то же.

## Быстрый старт

Что нужно на машине: Windows (скрипты сборки — PowerShell 5.1), JDK 21,
Android SDK с `platforms;android-36`, ~4 ГБ свободного места под `build-cache/`.

```powershell
git clone https://github.com/mshq/dsh-mobile.git
cd dsh-mobile

# 1. Рантайм-образ. В git его нет (138 МиБ) — либо собрать, либо взять из
#    release-assets и положить в app\src\main\assets\bootstrap\.
powershell -ExecutionPolicy Bypass -File .\scripts\build-bundle.ps1

# 2. APK. build.ps1 сам найдёт JDK 21, SDK и обойдёт не-ASCII путь через junction.
powershell -ExecutionPolicy Bypass -File .\build.ps1 -Task clean assembleDebug

# 3. Установка на телефон (adb в PATH, root выдан приложению).
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
```

Точные байты и sha256 собранного APK, ассетов и версии тулчейна лежат в
`app\build\outputs\apk\debug\build-info.json` — его пишет `build.ps1` после каждой
сборки; это единственный источник цифр, ручные таблицы в доках не поддерживаются.

**`rootfs.bin` и `proot-aarch64.bin` не в репозитории.** В чистом клоне их нет, и
`build.ps1` намеренно падает с инструкцией, а не собирает APK без рантайма: такая
сборка устанавливается, но не запускается ни разу. Готовые файлы публикуются как
release assets и проверяются по `assets/bootstrap/manifest.json`.

## Ограничения

Честно, до первого запуска на своём устройстве:

* **Проверено на одном устройстве.** RedMagic NX769J, Android 16, KernelSU,
  arm64. Другие прошивки, Magisk, Android 8–15 и x86-эмулятор не проверялись;
* **root фактически обязателен.** На проверенном ядре proot не может `execve`
  внутри образа, работает только `chroot` из-под root. proot-fallback существует,
  но полный запуск без root **не проверялся** — проверен только сам бинарь;
* **подпись — debug-ключ.** Публикуемый APK подписан локальным debug-ключом
  (`isDebuggable = false`, но ключ стандартный). Release-подпись настраивается
  переменными окружения и в поставке не используется — см.
  [docs/BUILD.md](docs/BUILD.md);
* **нет Google Play и не будет.** `MANAGE_EXTERNAL_STORAGE` плюс собственный
  рантайм и `execve` — не то, что магазин пропускает без исключения; ставится
  только вручную (`adb install`), обновления — тоже;
* **архитектура только arm64-v8a**, `minSdk 26`, APK ~150 МБ (144 МиБ);
* **мост WebView на устройстве не проверялся в текущем виде.** Канал
  `WebMessagePort` покрыт JVM-тестами; на телефоне снимались более ранние сборки
  с `@JavascriptInterface`;
* **детерминированность бандла не гарантируется:** `scripts/build-bundle.ps1`
  кладёт в tar реальные mtime/uid/gid, поэтому одинаковый вход даёт разный
  `rootfs.bin`. Сравнивать сборки можно по байтам APK, но не по образу;
* **лицензии третьих сторон** едут внутри: `assets/licenses/NOTICE.md` в APK,
  полные тексты Debian/Node/dsh — внутри `rootfs.bin` (доступны только с root и
  chroot).

## Что внутри и сколько весит

| Компонент | Размер | Комментарий |
|---|---|---|
| `app-debug.apk` | ~150 МБ (144 МиБ) | байты и sha256 — в `app/build/outputs/apk/debug/build-info.json` (его пишет `build.ps1`); от пересборки к пересборке меняются |
| `app/build/outputs/apk/debug/build-info.json` | генерируется | единственный источник цифр сборки: байты/sha256 APK и ассетов, пины рантайма, тулчейн, дата |
| `assets/bootstrap/rootfs.bin` | 144 813 842 Б (138,1 МиБ) | gzip-tar: Debian 12 bookworm-slim arm64 + Node + dsh + pnpm; пины и sha256 — в `manifest.json` |
| `assets/bootstrap/proot-aarch64.bin` | 135 389 Б | gzip-tar: Termux-proot + libtalloc + libandroid-shmem; распаковывается в `<filesDir>/proot` для fallback |
| `assets/bootstrap/manifest.json` | 354 Б | размеры и sha256 обоих архивов + версии node/dsh/pnpm; поля `unpackedBytes` в шипнутой версии ещё нет (см. [docs/BUILD.md](docs/BUILD.md)) |
| `assets/skin/mobile-chat.css` | скин | мобильный чат-скин |
| `assets/skin/mobile-chat.js` | скин | раскладка/ящик/drawer скина |
| `jniLibs/arm64-v8a/libproot.so` | 259 832 Б | тот же proot, но исполняемый файл в `nativeLibraryDir` (см. targetSdk) |
| `jniLibs/arm64-v8a/libtalloc.so` | 33 592 Б | зависимость proot, рядом |
| `jniLibs/arm64-v8a/libandroid-shmem.so` | 14 432 Б | зависимость proot, рядом |

`rootfs.bin`: 43 421 запись, ~520 МБ в распакованном виде, `usr/local/node/bin/node`
(24.21.0, glibc, 122,9 МБ), `opt/pnpm` (11.28.5, шимы `/usr/local/bin/pnpm` и
`/usr/local/bin/pnpx` — на них опирается `dsh plugin add`), дерево dsh (33 859 файлов,
309,7 МБ, 310 пакетов `@deepseek-ai`).

Расширение `.bin` вынужденное: aapt2 распаковывает ассеты с именем `*.gz` при
упаковке APK и ломает gzip-поток. Подробности — [docs/BUILD.md](docs/BUILD.md).

## Требования

* устройство **arm64**, Android 8.0+ (`minSdk 26`), `compileSdk 36`, `targetSdk 34`;
* ≥ **1,2 ГБ** свободного места. Точная формула — `max(1,2 ГБ, unpackedBytes × копии + 200 МБ)`
  (`Bootstrap.requireFreeSpace`): при переустановке копий две, поэтому на телефоне с уже
  распакованным образом приложение просит заметно больше. `unpackedBytes` берётся из
  `manifest.json`; в шипнутом манифесте поля пока нет, и приложение считает 800 МБ;
* **root (KernelSU или Magisk)** — на проверенном Android 16 обязателен для запуска;
  без root proot-fallback может сработать на других ядрах, но не гарантируется;
* сеть нужна только агенту (модели), не установке.

Приложение не публикуется в Google Play: полный доступ к файлам
(`MANAGE_EXTERNAL_STORAGE`) и запуск собственного рантайма — не те вещи, которые
магазин пропускает без отдельного исключения. Формально `targetSdk 34` этому не
мешает; ограничение — политика, а не API.

## Почему targetSdk 34 и при чём здесь jniLibs

`targetSdk` поднят с 28 до 34. Это не косметика: начиная с Android 10 приложение с
`targetSdk ≥ 29` не может делать `execve` файла в своём записываемом data-каталоге
(SELinux W^X). Раньше жили на `targetSdk 28` — процесс оставался в старом домене,
где это разрешено, но получал все ограничения legacy-режима.

Почему теперь можно:

* **root-путь не затронут.** `node` исполняется внутри `chroot` процессом, который
  уже перешёл в домен `su`/`ksu`; W^X ограничивает приложение, а не суперпользователя.
  Проверено на устройстве: chroot-путь запускает `node` и харнесс поднимается.
* **proot больше не запускается из data-каталога.** Его копия едет как нативная
  библиотека (`jniLibs/arm64-v8a/libproot.so`), Android распаковывает её в
  `nativeLibraryDir`, откуда `execve` разрешён: `adb shell` →
  `/data/app/.../lib/arm64/libproot.so --version` печатает баннер proot.
  Для этого в манифесте стоит `android:extractNativeLibs="true"`, а в
  `build.gradle.kts` — `packaging.jniLibs.useLegacyPackaging = true`.
  `libtalloc.so.2` подставляется симлинком на `libtalloc.so` (`ensureProotLibAliases`),
  `LD_LIBRARY_PATH` в проверках — `<filesDir>/proot/lib:<nativeLibraryDir>`.

Честная оговорка: **полный запуск харнесса без root на этой сборке не проверялся** —
на тестовом устройстве root выдан всегда. Проверено только, что proot из
`nativeLibraryDir` запускается и печатает баннер.

## Первый запуск

1. Установить APK (`adb install -r`).
2. Выдать root приложению в менеджере суперпользователя — пакет `dev.mshq.harness`.
   Разрешение, выданное прежним сборкам (другие applicationId), относится к другому
   пакету и не подхватится; на проверенном устройстве без root ничего не
   запустится, приложение скажет об этом прямым текстом).
3. Разрешить уведомления. Без этого foreground-сервис не покажет постоянное
   уведомление и система вправе его остановить. Широкая область видимости позже
   отдельно попросит legacy-доступ к памяти; `SDCARD` — нет.
4. Запустить. Идёт «Подготовка» с полосой и подписью шага: `распаковка` →
   `проверка`. Сеть не нужна. Распаковка 139 МБ — десятки секунд.
5. Стадия `проверка`: при наличии `su` приложение пробует chroot (`/bin/sh` →
   `echo chroot-ok`, затем `node --version`), без `su` — `proot --version` и node
   внутри proot. Проверка идёт **до** подмены рабочего образа: если новый бандл
   битый, `rootfs.tmp` стирается, а прежнее окружение остаётся на месте.
6. Состояние «Работает» — WebView открывает локальный URL харнесса с одноразовым
   токеном.

Сброс окружения (Настройки → «Среда» → «Сбросить окружение») переименовывает
`<filesDir>/rootfs` в `rootfs.bak-<epoch>` и удаляет `proot`; следующий запуск
ставит всё из APK. Домашний каталог харнесса (`<filesDir>/dsh-home`: настройки,
ключи, сессии) при сбросе сохраняется.

## Обновление образа и откат

Порядок в `Bootstrap.ensure()`: распаковка в `rootfs.tmp` → проверка
(`verify(app, bundle, rootfs.tmp)`) → только потом подмена. Прежняя генерация не
стирается, а остаётся как `rootfs.bak-<ts>` (хранится одна, старые чистит
`pruneOldBackups`). Поэтому сломанный бандл не может уничтожить рабочее окружение:
не прошла проверка — временный каталог удаляется, `rootfs` не тронут.

## Что вырезано

* **OpenCode Zen выпилен целиком.** Удалены `ZenShim`, `assets/zen/*`, `docs/ZEN.md`,
  `ZenConfig`/`ProviderKind.OPENCODE_ZEN`, встроенный провайдер `opencode-zen` и
  все `ZEN_*`-константы. Причина простая: маршрут не переживал перезапуски и
  требовал отдельной сессии, которую негде взять; поддерживать мёртвую ветку дороже,
  чем не иметь её. Старые prefs с ключом `zen` игнорируются, строка провайдера с
  неизвестным `kind` отбрасывается — воскреснуть маршрут не может.
* **Нативная панель (`assets/panel`) удалена.** Отдельного WebView с панелью больше
  нет: статус и журнал живут в настройках («Среда» → «Показать журнал»), управление —
  там же.

Что осталось от прунинга: `libreoffice-kit-wasm` (конвертация офисных файлов),
`sherpa-onnx-*` (локальное распознавание речи), `*-win32-*`/`*-darwin-*` — чужие
платформы и ленивые фичи, на запуск харнесса не влияют. Была реальная регрессия:
без `@deepseek-ai/dsh-win32-process` `dsh web` стартовал, но 9 плагинов оставались
в pending (нет shell и терминала), а без четырёх `dsh-client-*` не поднимался GUI.
Теперь `build-bundle.ps1` падает, если прунинг съел рантайм-зависимость
(`Assert-NoMissingDshDeps`), а `Ensure-RuntimePackages` доставляет 5 пакетов из
оффлайн-кэша или npm. Норма аудита: `packages present: 310`, `missing: 8` — и все 8
optional-платформенные.

## Безопасность моста и сети

* **WebView пускает только свой origin.** Доверенный адрес — ровно
  `http://127.0.0.1:7801/`: схема, хост и порт сверяются точно, порт берётся из
  одной константы `HARNESS_PORT` (`Contracts.kt`), из неё же лаунчер собирает
  `--port`. Ссылки на чужой origin открываются во внешнем браузере, чужие
  субфреймы блокируются, `blob:`/`data:`/`about:` разрешены (они наследуют origin).
* **Мост существует только на доверенной странице.** Это не `@JavascriptInterface`:
  `WebShellView` открывает `WebMessagePort`-канал (`createWebMessageChannel` +
  `postWebMessage` в главный кадр) и подписывает каждый вызов одноразовым токеном,
  который знает только эта загрузка страницы. Канал открывается на своём origin и
  закрывается при уходе с него и в `destroy()`; скин инжектится по тому же условию.
  Странице доступен allow-list из **9 методов** (`BridgeProtocol.METHODS`), события
  приходят в `window.HarnessUI` (`onScopeApplied`, `onScopeDenied`, `onPathPicked`).
  API — в [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md#webview-доверенный-origin-и-мост).
* **Cleartext только для loopback.** В манифесте `usesCleartextTraffic="false"` и
  `networkSecurityConfig`: открытый HTTP разрешён только `127.0.0.1` и `localhost`,
  всё остальное — HTTPS с системными якорями. Эмуляторный `10.0.2.2` из шипнутой
  сборки убран.
* **Foreground-сервис — `specialUse`** (`FOREGROUND_SERVICE_SPECIAL_USE`): под
  `targetSdk 34` это единственный корректный тип для «локальный сервер в фоне».

## Как выглядит

Проверено на живом телефоне (сборка 07.11, мост тогда был `@JavascriptInterface`
`HarnessNative`): страница `http://127.0.0.1:7801/` поднимается, мост
виден, скин и статус-строка на месте. Детальные CDP-замеры (раскладка, drawer,
размеры композера) снимались на более ранней сборке и здесь не повторялись;
скриншоты — `build-cache\shots\`. Текущий канальный мост на устройстве **не
проверялся**: он покрыт JVM-тестами (`BridgeTokenTest`, `BridgeRedactionTest`,
`ScopeGuardTest`), а на телефоне снимались только прошлые сборки.

Скин инжектится после загрузки страницы: одна колонка сообщений, сайдбар уезжает в
выдвижной «ящик», появляется плавающая кнопка. Включается только если в DOM нашлись
контейнеры фронтенда (`[class*="sidebarCol"]`, `[data-conversation-content]`); если
версия фронтенда другая — скин не применяется, остаётся штатный десктопный GUI, а в
logcat пишется `[skin] not applied: …`.

В 1.0.0 скин умеет больше: полоса статистики (токены/стоимость сессии), светлая
тема рядом с тёмной, а блоки кода и картинки открываются полноэкранно **внутри
приложения** — модуль `viewer` в `mobile-chat.js` и `.hx-viewer` в
`mobile-chat.css` (код — с подсветкой и копированием, изображение — с зумом, без
ухода во внешний браузер). В debug-сборке включён WebView remote debugging:
`chrome://inspect` через `adb forward tcp:9222 localabstract:webview_devtools_remote_<pid>`;
в обычной сборке он выключен.

Без ключа и входа показывается штатный онбординг «Could not sign in / Add API Key»
— это нормально, а не ошибка запуска.

Настройки — чип `☰` в правом верхнем углу (пока харнесс работает, его нет: экран
целиком принадлежит чату, чип остаётся «аварийным выходом» на время ошибки):
«Файловая система», «Провайдеры», «Аккаунт», «Среда». Запуск/остановка/перезапуск —
в «Среде», кнопок поверх оверлея нет.

## Риски

* **`FULL` — это всё.** Ключи харнесса (`.credentials.yaml`), сессии, а с root —
  все файлы устройства.
* **`SDCARD` — личные файлы.** Фото, документы, загрузки, вложения мессенджеров.
* **Домашний каталог агента виден всегда** (`/home/dsh`), иначе харнесс не
  запустится; ключи лежат в файле `0600`, но инструменты агента работают от того
  же uid, поэтому 0600 не защищает.
* **proot — не граница безопасности**; настоящая изоляция — только chroot в mount
  namespace.
* **Root + `FULL`** = полный доступ ко всему устройству.

Подробно: [docs/SCOPES.md](docs/SCOPES.md), [docs/ROOT.md](docs/ROOT.md).

## Как проверить на телефоне

Основной инструмент — `scripts/device-check.ps1`. Он сам находит adb
(`ANDROID_HOME`, `ANDROID_SDK_ROOT`, `%LOCALAPPDATA%\Android\Sdk`, `PATH`),
проверяет API/ABI/модель, свободное место на `/data` и наличие root, ставит APK
(или берёт уже установленный), запускает `MainActivity`, до `-Wait` секунд поллит
logcat, дампит видимый текст UI и кладёт скриншот в
`build-cache\shots\device-<время>.png`.

```
powershell -ExecutionPolicy Bypass -File .\scripts\device-check.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\device-check.ps1 -SkipInstall -Wait 60
```

`-Package` по умолчанию уже `dev.mshq.harness`; передавайте его только если
проверяете другую сборку.

Параметры: `-Apk`, `-Package`, `-Wait` (секунды ожидания, по умолчанию 240),
`-SkipInstall`, `-KeepRunning`. Коды выхода: `0` — харнесс поднялся, `1` — нет adb,
`2` — нет устройства, `3` — APK/установка, `4` — ready-строку не дождались.

Готовность скрипт считает по `state: running …` **или** `dsh web: https?://…` из
тега `HarnessBus`. Что смотреть в логе:

* `HarnessBus` (INFO) — журнал сервиса: `ds[h] dsh web: http://127.0.0.1:7801/?token=…`
  (сырой stdout харнесса), `state: running pid=… url=…`, `plan: …`, `exec: …`,
  `state: failed …` с хвостом;
* `HarnessBootstrap` — шаги установки (`распаковка`, `проверка`);
* `DSHWeb` — WebView и скин: `[skin] applied`, `[skin] drawer ready`,
  `[skin] not applied: …`.

Отладочная сборка **не debuggable** (`isDebuggable = false`), поэтому `adb run-as`
не работает; файлы внутри `files/` читаются через `su -c`, а WebView DevTools
включаются только сборкой с `DSH_WEBVIEW_DEBUG=1`.

## Статус сборки

**Проверено:**

* `build.ps1 -Task clean lintDebug testDebugUnitTest assembleDebug` → `BUILD SUCCESSFUL`;
  APK ~150 МБ, мёртвых записей в zip нет; точные байты и sha256 — в
  `app/build/outputs/apk/debug/build-info.json` (там же тулчейн и дата);
* тесты и lint на хосте: **186 тестов, 0 падений, 15 skip** (симлинки на Windows),
  `lintDebug` — **0 ошибок, 87 предупреждений**; тулчейн Gradle 8.13 / AGP 8.11.0 /
  Kotlin 2.2.10 / JDK 21, `compileSdk 36`, `minSdk 26`, `targetSdk 34`;
* бандл собирается `scripts/build-bundle.ps1`, `manifest.json` сходится с
  `rootfs.bin`/`proot-aarch64.bin` по размеру и sha256 (проверено `Get-FileHash`:
  `1687c661…`, `a05af186…`);
* на реальном телефоне (NX769J, Android 16, KernelSU), уже с `targetSdk 34`:
  `adb install` → Success, bootstrap перераспаковал образ целиком
  (`state: bootstrap распаковка … 100%`, `проверка 100%`), chroot-путь запускает
  `node` под root, сервис стартует как `specialUse` FGS, харнесс отвечает на
  `http://127.0.0.1:7801` (401 без токена — правильно);
* на том же устройстве (сборка 07.11): страница грузится, мост виден (тогда —
  `HarnessNative`), скин и статус-строка на месте;
* `nativeLibraryDir/libproot.so --version` печатает баннер proot — то есть proot из
  `jniLibs` исполняется под `targetSdk 34`;
* в logcat чисто: нет `did not activate`, `pending` и `ERR_MODULE_NOT_FOUND`,
  есть `ds[h] dsh web: http://127.0.0.1:7801/?token=…` и `state: running pid=…`;
  в `files/rootfs/opt/dsh/node_modules/@deepseek-ai/` — 310 каталогов;
* монтирования на живом харнессе: `dsh-mount: already mounted: /dev,/proc,/sys`,
  `dsh-mount: skip mask <app data dir>: absent in the image`,
  `dsh-mount: warning: bind …/files is not read-only on this kernel` — последнее
  норма, маски живут внутри образа;
* chroot в образ, `node --version` → `v24.21.0`, `dsh web` на 127.0.0.1:7801,
  токен-URL отдаёт клиент (941 КБ, GET 200);
* на том же ядре воспроизведён отказ proot (`execve … No such file or directory`,
  `Permission denied`), включая минимальный rootfs — поэтому chroot основной.

**Не проверено:**

* полный запуск без root (proot из `nativeLibraryDir`) — на тестовом устройстве
  root выдан всегда; проверен только сам `libproot.so --version`;
* вход в аккаунт и провайдеры при живом харнессе, онбординг с реальным ключом;
* поведение при нехватке места и при прерывании распаковки;
* другие прошивки/устройства (KernelSU/Magisk, Android 8–16);
* детальные CDP-замеры скина на этой сборке (мост и страница — проверены).

**Известные проблемы:**

* `scripts/smoke-adb.ps1` и `scripts/run-locally.md` местами описывают прошлый
  флоу (они оставлены для истории); актуальный инструмент — `device-check.ps1`,
  актуальная памятка — [scripts/run-locally.md](scripts/run-locally.md). Имена
  пакетов во всех скриптах уже `dev.mshq.harness`;
* устаревшие `scripts/make-bootstrap-release.ps1` и `scripts/pack-rootfs.ps1`
  (GitHub-release-флоу) не участвуют в сборке; их deprecation описан в
  [docs/BUILD.md](docs/BUILD.md).

## Документация

| Документ | О чём |
|---|---|
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | устройство: два лаунчера, что внутри APK, пути, bootstrap, мост, скин |
| [docs/BUILD.md](docs/BUILD.md) | пересборка бандла и APK, откуда артефакты, аудит зависимостей, `.bin`, jniLibs, release-подпись, `build-info.json` |
| [docs/SCOPES.md](docs/SCOPES.md) | пять режимов, proot против namespace, риски |
| [docs/ROOT.md](docs/ROOT.md) | зачем root, chroot, KernelSU/SUSFS, targetSdk/W^X, jniLibs |
| [docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md) | отказы, logcat-строки, проверка на устройстве |
| [docs/GITHUB-PUBLISH.md](docs/GITHUB-PUBLISH.md) | чек-лист публикации: что коммитить, что в release assets, теги, секреты |
| [docs/REVIEW-RESPONSE.md](docs/REVIEW-RESPONSE.md) | что и почему менялось после ревью 06.11.2026 |
| [SECURITY.md](SECURITY.md) | как сообщить об уязвимости и что считается границей доверия |
| [CHANGELOG.md](CHANGELOG.md) | что вошло в 1.0.0 |

## Устройство репозитория

```
dsh-mobile/
├── app/src/main/
│   ├── assets/{bootstrap,skin}/
│   ├── jniLibs/arm64-v8a/        libproot.so, libtalloc.so, libandroid-shmem.so
│   ├── java/dev/mshq/harness/
│   │   ├── Contracts.kt           типы кросс-модульных контрактов (HARNESS_PORT)
│   │   ├── sandbox/              Bootstrap, Sandbox, MountPlan, ScopePolicy, RootShell
│   │   ├── web/                  WebShellView, NativeBridge, BridgeJson
│   │   ├── providers/            ProviderStore, ConfigWriter
│   │   ├── auth/AccountAuth.kt
│   │   └── MainActivity.kt, SettingsActivity.kt, HarnessService.kt, App.kt
│   ├── res/xml/network_security_config.xml
│   └── res/values/strings.xml
├── scripts/
│   ├── build-bundle.ps1          образ + ассеты + manifest (актуальный путь)
│   ├── ensure-runtime-packages.mjs  доставить 5 рантайм-пакетов до прунинга
│   ├── find-missing-deps.mjs     аудит @deepseek-ai-пакетов в дереве dsh
│   ├── device-check.ps1          проверка на телефоне (install → ready → UI dump)
│   ├── run-locally.md            памятка: ручная проверка на телефоне (актуальная)
│   └── (устаревшие) smoke-adb.ps1, make-bootstrap-release.ps1, pack-rootfs.ps1,
│       storage-diagnose.sh, build-image-wsl.sh, verify-image*.sh, check-tar-stream.py
├── build.ps1                     сборка APK
├── version.properties            единственный источник versionCode/versionName и пинов
├── build-cache/                  кэш сборки (не коммитится)
├── .github/workflows/build.yml   CI-гейт: lint + unit-тесты + сборка, когда есть образ
├── LICENSE, CHANGELOG.md, SECURITY.md
└── docs/
```

## Сборка

```
powershell -ExecutionPolicy Bypass -File .\scripts\build-bundle.ps1
powershell -ExecutionPolicy Bypass -File .\build.ps1 -Task clean assembleDebug
```

Бандл уже лежит в `app/src/main/assets/bootstrap/`; пересобирать его нужно, только
если менялись версии dsh/node или ассеты (`build-bundle.ps1` сам доставит
рантайм-пакеты и упадёт, если прунинг съест зависимость). **После замены ассетов
собирайте с `-Task clean`**: инкрементальная упаковка оставляет в zip мёртвые
записи от старых `rootfs.bin` (файл раздувается без дубликатов имён — проверяли:
272 МБ при 147,6 МБ содержимого). Байты, sha256 и версия APK этой сборки — в
`app/build/outputs/apk/debug/build-info.json`.
Подробности, флаги и коды выхода — [docs/BUILD.md](docs/BUILD.md).
Как публиковать выпуск (тег, release assets, проверка секретов) —
[docs/GITHUB-PUBLISH.md](docs/GITHUB-PUBLISH.md).

## Лицензия

Код приложения — **MIT**, Copyright (c) 2026 `mshq`, полный текст в
[LICENSE](LICENSE).

Внутри APK едут сторонние компоненты под своими лицензиями: proot (GPL-2.0),
libtalloc (LGPL-3.0-or-later), libandroid-shmem (BSD-3-Clause), Node.js (MIT и
лицензии встроенных библиотек), pnpm (MIT), Debian-пакеты образа. Их тексты
лежат в `app/src/main/assets/licenses/` и попадают в APK; для Debian-пакетов
полные тексты — внутри `rootfs.bin` (доступны с root и chroot). Атрибуция —
`assets/licenses/NOTICE.md`.

Проект не связан с правообладателями DeepSeek Harness, Debian, Node.js, pnpm и
proot; товарные знаки принадлежат их владельцам. Поставляется «как есть», без
гарантий — см. [Ограничения](#ограничения).

## Статус проекта

Экспериментальный проект. Источник истины по контрактам — `Contracts.kt` и код;
если документация расходится с кодом, прав код, а документацию нужно поправить.