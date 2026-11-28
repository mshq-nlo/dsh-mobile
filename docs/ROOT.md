# Root: зачем он нужен и что он меняет

Коротко: **на проверенном Android 16 без root харнесс не запускается.** Причина не
в изоляции файлов, а в том, что Termux-сборка proot не может выполнить программу
внутри образа на этом ядре:

```
proot error: execve("/usr/bin/sh"): No such file or directory   # из-под root
proot error: execve(...): Permission denied                      # uid приложения
```

Обычный `chroot` работает: `chroot <rootfs> /usr/local/node/bin/node --version` →
`v24.21.0`, `chroot … bin.js web …` → `dsh web: http://127.0.0.1:7801/?token=…`.
Поэтому основной путь запуска — **root + chroot**, а proot остаётся fallback'ом
для устройств/прошивок, где он не сломан.

Смежное: [SCOPES.md](SCOPES.md) — области видимости и разница между proot и
настоящим mount namespace; [ARCHITECTURE.md](ARCHITECTURE.md) — как устроен
запуск; [TROUBLESHOOTING.md](TROUBLESHOOTING.md) — что делать с отказами.

## Что именно даёт root

| Задача | Без root (proot) | С root (chroot) |
|---|---|---|
| Распаковка образа из APK | да | да |
| Запуск Debian и Node 24 | **только если proot умеет execve** | да |
| `dsh web` и веб-интерфейс | то же | да |
| Провайдеры, ключи, вход | то же | да |
| Скрыть соседей разрешённого пути | «не примонтировать» (кооперативно) | настоящие mount: соседей нет в namespace |
| `/proc` можно привязывать | нельзя (обход через `/proc/self/root`) | можно: маски реальные |

Root не ускоряет харнесс сам по себе и не «улучшает совместимость» — он даёт
второй, работающий лаунчер (`unshare -m` + `chroot`) и принудительную изоляцию
файлов.

## Как приложение решает, включать ли root

Дефолт `ScopeConfig.rootEnabled = false`, но это не «root не нужен», а «root не
требуется, пока работает proot». Порядок такой (`Sandbox.plan`):

1. проверяется, есть ли `su` (`RootShell.suBinary`: `/system/bin/su`,
   `/system/xbin/su`, `/sbin/su`, затем `su` в `PATH`) и умеет ли он mount namespace
   (`RootShell.canMount`: `command -v unshare && (unshare -m true || unshare --mount true)`,
   таймаут 8 с) и отдельно pid-namespace
   (`RootShell.canPidNamespace`: `unshare -m -p -f true`, тот же таймаут); проба
   **намеренно ничего не трогает** — раньше она делала `mount -o remount,rw /`, чтобы
   «разбудить» суперпользователя, но это запись в хост-ФС ради вопроса;
2. проверяется, работает ли proot: запуск `/bin/sh` внутри образа с
   привязками `/dev`, `/proc`, `/sys` (таймаут 8 с, кэш 60 с);
3. если proot не умеет execve, а `su`+`unshare -m` есть — план собирается
   **root-путём** (`suWrapped = true`), в лог и в список предупреждений уходит
   объяснение; настройку `rootEnabled` это не меняет;
4. если proot не работает и root нет — запуск **не делается вовсе**: состояние
   `Failed` с текстом «proot не может запустить программу внутри окружения… этому
   устройству нужен root: включите «Root»».

Проверка установки (`Bootstrap.verify`) идёт тем же лаунчером: при наличии `su` —
chroot-проба (`/bin/sh -c "echo chroot-ok"`, затем `node --version`), без `su` —
`proot --version` и `node --version` внутри proot. Если chroot-проба падает, текст
ошибки прямо говорит проверить `unshare -m` и chroot на устройстве.

## Root-путь: один `su`, один namespace

```
# если ядро дало pid-namespace (RootShell.canPidNamespace = true)
su -c "exec unshare -m -p -f -- /system/bin/sh -c '<mount script>
        exec chroot <rootfs> /usr/bin/env -i … node …/lib/bin.js web …'"

# иначе фолбэк: только mount namespace, `/proc` показывает host-процессы
su -c "exec unshare -m -- /system/bin/sh -c '…то же самое…'"
```

Почему `su` снаружи, а не внутри:

1. **`su` внутри proot не работает.** Смена uid через `setresuid`, обмен с
   демоном суперпользователя по unix-сокету с передачей дескрипторов, SELinux
   domain transition и `unshare`/`mount` требуют настоящих привилегий; под
   ptrace-эмуляцией proot это не воспроизводится.
2. **chroot требует uid 0.** `chroot(2)` доступен только root; поэтому
   `unshare -m` и `chroot` выполняются внутри уже привилегированного `su -c`.
3. **`exec` сохраняет pid.** Сигналы и унаследованный stdout остаются валидными
   для сервиса, который читает ready-строку.

Что делает сгенерированный скрипт (`<filesDir>/logs/root-mount.sh`):

* **приватность монтирований**: `unshare -m` даёт новый mount namespace (плюс
  `-p -f`, когда ядро отдаёт pid-namespace), но `/` в нём остаётся в *shared*
  propagation-группе init-namespace, пока её не разорвут. Разрывает её только гостевой
  util-linux: сначала само-бинд корня образа
  (`mount --bind "$ROOT" "$ROOT"`, только если `mountpoint -q "$ROOT"` его ещё не
  нашёл), чтобы `/` стал точкой монтирования, затем
  `chroot "$ROOT" /usr/bin/mount --make-rslave /`. Toybox-mount на Android
  propagation-опций не имеет (`mount --make-rslave /` → rc=1), поэтому старая строка
  `mount --make-rslave / 2>/dev/null || true` была тихим no-op и убрана. Диагностика
  в stderr: `dsh-plan: mount-propagation=rslave|already-private|unavailable|failed`;
* **своё `/dev`**: tmpfs на `$ROOT/dev`, узлы `null/zero/full/random/urandom/tty`
  через `mknod` (или bind одного узла, если `mknod` запрещён), отдельный `devpts`
  (`mode=0620,ptmxmode=0666`), tmpfs `/dev/shm` 64 МБ, симлинки `stdin/stdout/stderr`
  на `/proc/self/fd/N`. Хостовый `/dev` в образ **не** биндится, поэтому
  `/dev/block/by-name/userdata` внутри окружения не существует;
* `mount -t proc proc $ROOT/proc` — свежий procfs в приватном namespace; `/sys`
  биндится **read-only**. При поддержке ядром добавляется `unshare -p -f`, иначе
  `/proc/<pid>/root` показывает хостовые корни — приложение пишет об этом
  предупреждение (`dsh-plan: proc-ns=host`);
* `chmod 1777 $ROOT/tmp` (повторный `chmod` безвреден);
* маски запрещённых путей **внутри образа**: каталог — `tmpfs` с
  `mode=0755,size=256k`, файл — `mount --bind /dev/null`;
* привязки разрешённых путей в образ через `mount --bind`, под `mountpoint -q`; для
  read-only — отдельный проход после всех привязок через гостевой util-linux
  (`chroot $ROOT /usr/bin/mount --bind -o ro`), toybox `remount,ro,bind` не работает;
* сбой маски фатален (иначе агент увидел бы запрещённое), сбой привязки — только
  предупреждение `dsh-mount: …`;
* `cd "$ROOT/work"` и `exec chroot "$ROOT" …`.

С момента `--make-rslave` монтирования приватны и исчезают вместе с процессом:
ручного размонтирования не нужно. Одно исключение — само-бинд корня образа
(`mount --bind "$ROOT" "$ROOT"`): он нужен, чтобы `--make-rslave /` вообще сработал, и
остаётся в host-таблице; повторных таких монтирований не появляется, потому что скрипт
создаёт его только когда `mountpoint -q "$ROOT"` ничего не нашёл.

Строки `dsh-plan`/`dsh-mount`, которые на живом устройстве выглядят подозрительно, но
являются нормой: `dsh-plan: dev=already-mounted` (повторный запуск в новом namespace),
`dsh-mount: already mounted: <dst>` (цель уже была точкой монтирования: `/proc` и
`/sys` занимает pseudo-FS-шаг, и политика привязки их пропускает),
`dsh-mount: skip mask …: absent in the image` (маскировать нечего) и
`dsh-mount: warning: read-only views stayed writable (mount --bind -o ro failed)`
(read-only для bind'а на файловой системе приложения ядро не гарантирует; изоляция
держится масками внутри образа). Разбор — в
[TROUBLESHOOTING.md](TROUBLESHOOTING.md#chroot-не-стартует).

## Что живёт вне образа и почему

`<filesDir>/rootfs` — расходник: «сбросить окружение» переименовывает его в
`rootfs.bak-<ts>` и распаковывает заново из APK. Поэтому всё, что создал
пользователь, лежит **рядом** с образом и привязывается внутрь него:

| Хост | Гость | Что там |
|---|---|---|
| `<filesDir>/dsh-home` | `/home/dsh` и `/root` | вход, ключи, сессии, настройки харнесса |
| `<filesDir>/dsh-home/workspace` | `/work` | файлы проекта (cwd харнесса) |
| `<filesDir>/tmp` | `/tmp` | временные файлы, `TMPDIR` |
| `<filesDir>/logs` | `/var/log/dsh` | логи приложения и харнесса |
| `<filesDir>/cache` | `/var/cache/dsh` | кэш node/npm, `XDG_CACHE_HOME` |
| `<filesDir>/proot/bin/proot` | — | launcher proot (fallback), распакован из ассета; при `targetSdk 34` исполняться не может |
| `nativeLibraryDir/libproot.so` | — | тот же proot как исполняемый ELF из jniLibs; отсюда его берёт проверка образа |

Хост-каталоги создаются при установке (`Bootstrap.layout`) и переживают
переустановку образа. В proot-пути те же каталоги привязываются `-b`; в
chroot-пути — `mount --bind` в `$ROOT/...` по тем же гостевым путям, так что
смена лаунчера не меняет, где лежат данные.

## proot теперь едет как jniLibs

Раньше host-proot распаковывался в `<filesDir>/proot/bin/proot` и запускался
оттуда. С `targetSdk 34` это перестало работать: Android 10+ запрещает приложению
с `targetSdk ≥ 29` делать `execve` файла в своём записываемом data-каталоге
(SELinux W^X). Запуск падал с кодом `126` (`Permission denied`).

Поэтому копия proot лежит в `app/src/main/jniLibs/arm64-v8a/`:

| Файл | Что это |
|---|---|
| `libproot.so` | proot 5.1.107.102 (ELF-исполняемый, расширение `.so` — обход требования «только библиотеки») |
| `libtalloc.so` | `libtalloc.so.2` из Termux-пакета, без версии в имени |
| `libandroid-shmem.so` | зависимость proot |

Android сам распаковывает их в `nativeLibraryDir` — каталог, из которого
`execve` разрешён и при новом `targetSdk`. Для этого в манифесте стоит
`android:extractNativeLibs="true"`, в `build.gradle.kts` —
`packaging.jniLibs.useLegacyPackaging = true`. `libtalloc.so.2` в каталоге
`<filesDir>/proot/lib` подменяется симлинком на `libtalloc.so`
(`AppPaths.ensureProotLibAliases`), а проверка образа выставляет
`LD_LIBRARY_PATH=<filesDir>/proot/lib:<nativeLibraryDir>`.

Что проверено: `nativeLibraryDir/libproot.so --version` на устройстве печатает
баннер proot. Что **не** проверено: полный запуск харнесса без root этим proot'ом —
на тестовом устройстве root выдан всегда, и root-путь через chroot используется по
умолчанию.

Ассет `assets/bootstrap/proot-aarch64.bin` при этом никуда не делся: из него по
традиции раскладывается `<filesDir>/proot` (библиотеки, симлинки, старый путь) —
пригодится, если на конкретной прошивке proot из `nativeLibraryDir` окажется не
нужен или не заведётся.

## Root-путь и SELinux / targetSdk

Приложение собирается с `compileSdk 36`, `minSdk 26`, `targetSdk 34`. Раньше
стоял `targetSdk 28` — с ним приложение жило в старом SELinux-домене, где `execve`
из data-каталога разрешён. Сейчас живём на 34 и платим за это так:

* **root-путь не страдает.** `node` запускается внутри `chroot` уже
  привилегированным процессом (`su`/`ksu` домен), а W^X ограничивает обычное
  приложение, а не суперпользователя. Проверено: chroot поднимает `node` и
  харнесс отвечает на `http://127.0.0.1:7801`.
* **proot-путь требовал переезда.** `execve` из `<filesDir>` теперь запрещён,
  поэтому proot нужен в `nativeLibraryDir` (см. выше): оттуда его берёт проверка
  образа. `node` внутри образа chroot'ится, а не исполняется из data-каталога, —
  его это не касается. Текущий launcher proot-пути и проба `prootExecWorks()` всё
  ещё смотрят на `<filesDir>/proot/bin/proot`, то есть без root план уйдёт в
  auto-root (при `su`) или в `Failed` — известное ограничение, см.
  [TROUBLESHOOTING.md](TROUBLESHOOTING.md#код-126-и-targetsdk-34).
* **Побочные следствия 34:** приложение нельзя публиковать в Google Play;
  `MANAGE_EXTERNAL_STORAGE` требует отдельного разрешения и политика Play его
  такому приложению не даст; широкие режимы области видимости опираются на
  legacy-разрешения, а для записи в общие каталоги без root их уже недостаточно
  (с root доступ даёт сам uid 0 через привязки).

`targetSdk 34` не освобождает от root: на проверенном ядре proot не выполняет
программу внутри образа даже когда `execve` разрешён, а chroot требует uid 0.

## Если KernelSU/Magisk скрывает su

Симптом: из `adb shell` команда `su -c id` работает (`uid=0`), а приложение
показывает «Root недоступен» / «su не найден»; в настройках root-переключатель
включается, но chroot-путь не поднимается.

Причина: приложение ищет файл `su` в `/system/bin/su`, `/system/xbin/su`,
`/sbin/su` и в `PATH`, затем выполняет `su -c id` с таймаутом 2 с. KernelSU с
SUSFS (или аналогичные «скрывающие» модули) прячет `su` от процессов, которых нет
в allowlist, — приложению достаётся «not found», хотя из adb всё видно.

Что делать: добавить приложение в список разрешённых в менеджере
суперпользователя (KernelSU → Superuser → `dev.mshq.harness`), при необходимости
отключить скрытие su для этого uid, затем перезапустить харнесс
(Настройки → «Среда» → «Перезапустить»). Точные пункты меню зависят от прошивки и
версии менеджера; главное — `su -c id` должен работать из-под uid приложения, а не
только из adb.

**После смены applicationId** (`dev.mshq.harness.debug` → `dev.mshq.harness`)
разрешение старому пакету ничего не даёт: это для системы другое приложение, и его
надо выдать заново. Старую сборку можно удалить вместе с её данными.

## Проверка на телефоне

```
adb shell su -c id                                   # uid=0 работает?
adb shell su -c 'unshare -m true && echo unshare-ok' # mount namespace (в коде есть фолбэк `unshare --mount true`)
adb shell su -c 'unshare -m -p -f true && echo pidns-ok' # приватный pid-namespace: /proc без host-pid
adb shell su -c 'ls /data/data/dev.mshq.harness/files/rootfs/usr/local/node/bin'
```

`adb run-as` не поможет: сборка не debuggable (`isDebuggable = false`), поэтому
файлы читаются только через `su`.

Что смотреть в работающем окружении (PID — процесс `node … bin.js web`):

```
adb shell su -c 'cat /proc/<pid>/mountinfo'          # tmpfs-маски и привязки
adb shell su -c 'ls /proc/<pid>/root/data'           # SDCARD: только скелет
adb shell su -c 'ls /proc/<pid>/root/data/local/tmp' # SDCARD: ENOENT
adb shell su -c 'ls /proc/<pid>/root/storage/emulated/0'
```

и журнал приложения: там будет строка `plan: …` с выбранным лаунчером
(`chroot`/`proot`), причина автоподъёма root и полный `exec:`. Журнал целиком —
Настройки → «Среда» → «Показать журнал», он же в logcat: `adb logcat -s HarnessBus`.

## Мост, сеть и foreground-сервис

С root-путём это связано косвенно, но важно для понимания, кто вообще может
дёргать харнесс:

* WebView пускает внутрь только точный origin `http://127.0.0.1:7801/` (порт —
  `HARNESS_PORT` из `Contracts.kt`); чужие ссылки уходят во внешний браузер,
  чужие субфреймы блокируются;
* мост — не `@JavascriptInterface`, а `WebMessagePort`-канал: он открывается только
  на доверенной странице, закрывается при уходе с неё (`attachBridge`/`detachBridge`),
  а каждый вызов подписан одноразовым токеном этой загрузки и обязан попасть в
  allow-list из 9 методов (`BridgeProtocol.METHODS`); скин — по тому же условию;
* cleartext разрешён только для `127.0.0.1` и `localhost` (`10.0.2.2` убран)
  (`usesCleartextTraffic="false"` + `res/xml/network_security_config.xml`);
* сервис объявлен как foreground `specialUse`
  (`FOREGROUND_SERVICE_SPECIAL_USE`) — под `targetSdk 34` это единственный
  корректный тип для «локальный сервер в фоне».

Подробности — в [ARCHITECTURE.md](ARCHITECTURE.md#webview-доверенный-origin-и-мост).

## Предупреждение

* `FULL` + root — это доступ ко всему, что видит uid 0: чужие каталоги приложений,
  системные разделы, `/data`, `/proc`. Не включайте, если не понимаете зачем.
* Root-путь использует настоящий `mount --bind` хостовых деревьев в образ: если
  смонтировать `/data`, агент увидит её целиком и без маскировки — это ровно то,
  что просили, но и ровно то, что произойдёт.
* Отозвать root можно в любой момент; следующий запуск уйдёт в proot-fallback, а
  на сломанном ядре — в `Failed` с требованием root.
* Приложение использует root только для `unshare -m`/`chroot` и монтирований.
  Никаких модулей не ставит и системные настройки не меняет.