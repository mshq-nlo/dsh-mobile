# Архитектура Harness Mobile

Документ описывает, что физически лежит в APK, как оно разворачивается на
телефоне, каким лаунчером запускается харнесс, где лежит состояние и по какому
контракту общаются WebView и нативная часть.

Смежные документы: [BUILD.md](BUILD.md) (как пересобрать бандл и APK),
[SCOPES.md](SCOPES.md) (области видимости), [ROOT.md](ROOT.md) (root, chroot,
mount namespace, jniLibs), [TROUBLESHOOTING.md](TROUBLESHOOTING.md) (отказы).

## Два лаунчера (это главное)

Приложение умеет запускать окружение двумя способами, и они дают разные гарантии:

| | root / chroot | без root / proot |
|---|---|---|
| Команда | `su -c "exec unshare -m -p -f -- /system/bin/sh -c '<mount script>; exec chroot <rootfs> …'"` (без `-p -f`, если ядро отказало в pid-namespace) | `<nativeLibraryDir>/libproot.so --link2symlink -0 -r <rootfs> …` |
| Корень гостя | настоящий chroot в Debian-дерево | proot эмулирует `-r` |
| Изоляция файлов | ядро: приватный mount namespace, маски — реальные mount | договорённость: proot не монтирует лишнее |
| Работает на проверенном Android 16 | да | **нет**, см. ниже |
| Root нужен | да | нет |

**Почему proot не работает на проверенном устройстве.** Termux-сборка proot
5.1.107.102 на ядре тестового телефона (RedMagic, Android 16, KernelSU) не может
выполнить программу внутри образа: `proot error: execve("/usr/bin/sh"): No such
file or directory` (из-под root) или `Permission denied` (uid приложения).
Воспроизводилось на нашем rootfs, на его копии в `/data/local/tmp` и на
минимальном образе из трёх файлов. При этом обычный
`chroot <rootfs> /usr/local/node/bin/node --version` отвечает `v24.21.0`, а
`chroot … bin.js web --host 127.0.0.1 --port 7801 --no-open` печатает
`dsh web: http://127.0.0.1:7801/?token=…` и отдаёт по этому URL настоящий
клиент (941 КБ бандла, GET 200).

Поэтому **root+chroot — основной путь**, а proot остался запасным для устройств и
прошивок, где он работает. Приложение само это определяет: пробует
`prootExecWorks()` (запуск `/bin/sh -c echo …` в образе, таймаут 8 с, кэш 60 с) и,
если proot не может выполнить программу, а `su` и `unshare -m` есть, поднимает
root-режим и пишет предупреждение в лог. Если root нет — вместо заведомо мёртвого
процесса показывается одна внятная ошибка (`blockingReason`).

## targetSdk 34 и jniLibs (коротко)

`compileSdk 36`, `minSdk 26`, `targetSdk 34`, `applicationId dev.mshq.harness`
(Kotlin-пакет и `namespace` остались `dev.mshq.harness`).

Android 10+ запрещает приложению с `targetSdk ≥ 29` исполнять файлы из своего
data-каталога (SELinux W^X). Поэтому:

* root-путь работает как раньше: `node` исполняется уже привилегированным
  процессом `su`/`ksu`, а W^X ограничивает обычное приложение;
* proot запускается не из `<filesDir>`, а из `nativeLibraryDir`, куда Android
  распаковывает `jniLibs/arm64-v8a/libproot.so` (`extractNativeLibs="true"`,
  `packaging.jniLibs.useLegacyPackaging = true`).

Подробности, включая честное «полный no-root запуск не проверялся», —
в [ROOT.md](ROOT.md); сборка библиотек — в [BUILD.md](BUILD.md).

## Что внутри APK

```
assets/bootstrap/manifest.json      формат, arch, размеры и sha256 (+ необязательный rootfs.unpackedBytes)
assets/bootstrap/rootfs.bin         gzip-tar: Debian 12 bookworm-slim arm64 + Node + dsh + pnpm
assets/bootstrap/proot-aarch64.bin  gzip-tar: Termux-proot + libtalloc + libandroid-shmem
assets/skin/mobile-chat.css|js      мобильный чат-скин для штатного GUI
jniLibs/arm64-v8a/libproot.so       proot как исполняемый ELF из nativeLibraryDir
jniLibs/arm64-v8a/libtalloc.so      libtalloc.so.2 без версии в имени
jniLibs/arm64-v8a/libandroid-shmem.so
```

Фактические размеры и хеши этой сборки (из `manifest.json`, он же генерируется, а
не правится руками):

```json
{"format":1,"arch":"arm64",
 "rootfs":{"file":"rootfs.bin","bytes":144813842,
           "sha256":"1687c661018dcd68c4a3122456b22d64ca178e981747fe7728393e8837c79f71"},
 "proot":{"file":"proot-aarch64.bin","bytes":135389,
          "sha256":"a05af1868181c56ecdadb798f539383bde0f1709bc022b2710a97c1f840adb33"},
 "nodeVersion":"24.21.0","dshVersion":"0.2.1-rc.5","pnpmVersion":"11.28.5"}
```

Это ровно содержимое шипнутого `manifest.json` (354 Б): поля
`rootfs.unpackedBytes` в нём **пока нет** — манифест старый. Поле необязательное, и
когда его нет, приложение считает распакованный размер равным **800 МБ**
(`Bootstrap.DEFAULT_UNPACKED_BYTES`); packer, который его пишет, — более новый
`build-bundle.ps1`. Значение не выдумывается: в APK едет именно этот манифест.

`rootfs.bin` — 144 813 842 Б (138,1 МиБ сжатого). Внутри 43 421 запись
(файлы, каталоги, симлинки), суммарно около 520 МБ в распакованном виде:
Debian 12 bookworm-slim arm64, `usr/local/node/bin/node` (24.21.0, glibc,
122 893 672 Б), `opt/pnpm` (11.28.5: `bin/`, `dist/`, `package.json`, `LICENSE`) с
шимами `usr/local/bin/pnpm` и `usr/local/bin/pnpx`, дерево
`opt/dsh/node_modules/@deepseek-ai/dsh` (0.2.1-rc.5, 33 859 файлов, 309,7 МБ после
прунинга, 310 пакетов `@deepseek-ai`), `home/harness`, `root`, `tmp` (0777), пустые
`dev/proc/sys`, плейсхолдер `etc/resolv.conf`.

`proot-aarch64.bin` — 135 389 Б сжатого: `bin/proot`, `lib/libtalloc.so.2`,
`lib/libandroid-shmem.so`. Дополнительно те же бинари лежат в `jniLibs` — им
нужен путь, из которого `execve` разрешён при `targetSdk 34`.

Скин: `mobile-chat.css` — 62 142 Б, `mobile-chat.js` — 121 124 Б. Помимо раскладки скин отвечает за «неоклик браузера»: текст выделяется только в сообщениях/коде/полях ввода, интерфейс не выделяется, тап-хайлайт прозрачный, анимации только на `transform`/`opacity` (90–220 мс, `cubic-bezier(0.2, 0, 0, 1)`, выключаются под `prefers-reduced-motion`).

### Почему ассеты называются `.bin`, а не `.tar.gz`

Внутри обычный gzip-tar. aapt2 особо обрабатывает ассеты с именем `*.gz`:
распаковывает их при упаковке APK и кладёт результат как `.tar` (в этом проекте —
576 МБ, stored, без сжатия), после чего приложение получает не gzip-поток и не
может распаковать образ. `.bin` ничем не специализируется и доезжает байт в байт;
в `app/build.gradle.kts` для этого стоит `noCompress += listOf("bin", "xz")`.
**Не переименовывайте ассеты обратно** — сборка пройдёт, установка упадёт.

## Цепочка рантайма

```
app-debug.apk
├── assets/bootstrap/*.bin
│   │  первый запуск: распаковка в приватный каталог приложения
│   ▼
│   <filesDir>/rootfs/            userland == chroot root == proot -r
│   <filesDir>/proot/bin/proot    host-proot (bionic), копия из ассета
│   <filesDir>/proot/lib/         libtalloc.so.2, libandroid-shmem.so
│   <filesDir>/dsh-home/          $HOME (настройки, ключи, сессии) — вне образа
└── jniLibs/arm64-v8a/libproot.so proot из nativeLibraryDir (для targetSdk 34)
    ▼
HarnessService (foreground specialUse)
    ├── root: su -c "exec unshare -m -p -f -- /system/bin/sh -c
    │         '<само-бинд <rootfs> + --make-rslave / гостевым mount>;
    │          <монтирования в <rootfs>>;
    │          exec chroot <rootfs> /usr/bin/env -i … node …/lib/bin.js web …'"
    │         (`-p -f` добавляются только если ядро дало pid-namespace,
    │          иначе — `exec unshare -m -- …`)
    │
    └── без root: <nativeLibraryDir>/libproot.so --link2symlink -0 -r <rootfs> -b …
                  /usr/bin/env -i … /usr/local/node/bin/node …/lib/bin.js web …
    ▼
dsh web -> HTTP на 127.0.0.1:7801 (URL с одноразовым токеном)
    ▼
WebView (Chromium в процессе приложения)
  └── только http://127.0.0.1:7801/…  штатный web-GUI харнесса + инжект скина
```

Порт `7801` — это `HARNESS_PORT` из `Contracts.kt`, тот же const, из которого
собирается `--port` и которым проверяется доверенный origin в WebView. Второго
литерала в коде нет.

## Почему Debian glibc

Node 24 и нативные модули харнесса собраны под glibc: в дереве dsh лежат
prebuilt-бинарники `@deepseek-ai/node-addon-system-linux-arm64`,
`node-pty/prebuilds/linux-arm64`, `@img/sharp-linux-arm64`,
`@koromix/koffi-linux-arm64`. Поэтому userland — Debian 12 bookworm (glibc 2.36),
а не Termux (bionic) и не Alpine (musl).

Сам proot — наоборот Android-бинарь (Termux, bionic), он лежит рядом с образом, а
не внутри: `<filesDir>/proot/bin/proot` + `<filesDir>/proot/lib`, плюс копия в
`nativeLibraryDir`. Проверка образа запускает его с
`LD_LIBRARY_PATH=<filesDir>/proot/lib:<nativeLibraryDir>` и
`PROOT_TMP_DIR=<filesDir>/tmp`. На root-пути proot не используется вообще.

## Где что лежит

`<filesDir>` — приватный каталог приложения
(`/data/data/dev.mshq.harness/files`; `.debug`-суффикса больше нет).

| Что | На хосте | В guest | Примечание |
|---|---|---|---|
| Окружение | `<filesDir>/rootfs/` | `/` | то же, что `chroot <rootfs>` / `proot -r` |
| Временный распаковочный | `<filesDir>/rootfs.tmp` | — | проверяется до подмены, затем переименовывается в `rootfs` |
| Предыдущее окружение | `<filesDir>/rootfs.bak-<ts>` | — | остаётся после swapIn/reset, хранится одна |
| Host-proot (ассет) | `<filesDir>/proot/bin/proot` | — | legacy-путь; при targetSdk 34 исполняться не может |
| Proot для targetSdk 34 | `nativeLibraryDir/libproot.so` | — | исполняемый ELF из jniLibs; его использует проверка образа |
| Библиотеки proot | `<filesDir>/proot/lib/` + `nativeLibraryDir` | — | `LD_LIBRARY_PATH`, симлинк `libtalloc.so.2` |
| Node 24 | `<filesDir>/rootfs/usr/local/node/bin/node` | `/usr/local/node/bin/node` | glibc linux-arm64 |
| Пакет dsh | `<filesDir>/rootfs/opt/dsh/node_modules/@deepseek-ai/dsh` | тот же | полное дерево |
| pnpm | `<filesDir>/rootfs/opt/pnpm/` | `/opt/pnpm` | 11.28.5; шимы `/usr/local/bin/pnpm` и `/usr/local/bin/pnpx` запускают `node /opt/pnpm/bin/pnpm.mjs` |
| Точка входа dsh | `…/@deepseek-ai/dsh/lib/bin.js` | тот же | `node … web` |
| Домашний каталог | `<filesDir>/dsh-home/` | `/home/dsh` + `/root` | `HOME`; привязан дважды |
| Harness home | `<filesDir>/dsh-home/.dsh/` | `/home/dsh/.dsh` | `DSH_HOME` |
| Профили и плагины | `<filesDir>/dsh-home/.dsh/profiles/<profile>/` | `/home/dsh/.dsh/profiles/<profile>/` | сюда `dsh plugin add` ставит плагины через pnpm; лежит **вне** образа и переживает обновление rootfs |
| Store pnpm | `<filesDir>/dsh-home/.local/share/pnpm/store/v11` | `/home/dsh/.local/share/pnpm/store/v11` | кэш пакетов pnpm, тоже вне образа |
| Рабочий каталог | `<filesDir>/dsh-home/workspace` | `/work` | привязан всегда; cwd: `/work` на chroot-пути (`cd "$ROOT/work"`), на proot-пути `-w` не задаётся |
| `/tmp` | `<filesDir>/tmp/` | `/tmp` | он же `PROOT_TMP_DIR`, режим 1777 |
| Логи харнесса | `<filesDir>/logs/` | `/var/log/dsh` | плюс `root-mount.sh` на хосте |
| Кэш node/npm | `<filesDir>/cache/` | `/var/cache/dsh` | `XDG_CACHE_HOME` |
| Штамп установки | `<filesDir>/rootfs/.bundle-stamp` | — | sha256 rootfs и proot |
| Каталог данных приложения | `/data/data/<pkg>` | — | **маскируется** в любом режиме |

`dsh-home` лежит вне образа: сброс окружения пересоздаёт userland, но настройки,
ключи и сессии остаются.

## Первый запуск (без сети)

`HarnessService` вызывает `Bootstrap.isReady()`; если штампа нет —
`Bootstrap.ensure()`, состояние `Bootstrapping(step, progress)`.

1. **Манифест.** `assets/bootstrap/manifest.json`: `format=1`, `arch=arm64`,
   размеры и sha256. Расхождение с фактическими файлами — ошибка, установка не
   начинается.
2. **Место.** Требуется `max(1,2 ГБ, unpackedBytes × копии + 200 МБ)`
   (`Bootstrap.requireFreeSpace`): `unpackedBytes` берётся из `manifest.json`, а если
   поля нет — 800 МБ; копий две, когда рабочий образ уже стоит (новый распаковывается
   рядом, а старый живёт до успешной подмены) и одна при первой установке. Проверка
   идёт до распаковки и называет конкретные числа.
3. **Распаковка.** `rootfs.bin` → `<filesDir>/rootfs.tmp` потоком, с подсчётом
   размера и sha256 по ходу; `proot-aarch64.bin` → `<filesDir>/proot`
   (`proot.tmp` → `proot`). Обрыв или несовпадение хеша — временное удаляется.
4. **Подготовка.** `prepareImage()`: раскладка конфигов харнесса в образе,
   проверка `lib/bin.js`, права на `/tmp`.
5. **Штамп.** `writeStamp()`: `sha256 rootfs` + `sha256 proot`.
6. **Проверка до подмены.** `verify(app, bundle, rootfs.tmp)`:
   * при наличии `su` — chroot-проба: `/bin/sh -c "echo chroot-ok"`, затем
     `node --version` внутри `chroot` (таймаут 20 с);
   * без `su` — proot из `nativeLibraryDir` (`--version`, должен быть 5.1.x) и
     `node --version` внутри proot; добавляется подсказка «нужен root», если
     guest-проба провалилась.
   Не прошло — `rootfs.tmp` стирается, рабочий `rootfs` не тронут.
7. **Подмена.** `swapIn()`: текущий `rootfs` → `rootfs.bak-<ts>`, `rootfs.tmp` →
   `rootfs`; `pruneOldBackups(keep=1)`. Затем `postInstall()` — раскладка
   конфигов уже в рабочем образе.

Итог: сломанный бандл не может уничтожить рабочее окружение — проверка всегда
раньше подмены, предыдущая генерация остаётся бэкапом.

## Root-путь: монтирования и запуск

Аргументы (`Sandbox.argv` для root):

```
# основной вариант: ядро отдаёт pid-namespace (RootShell.canPidNamespace = true)
su -c "exec unshare -m -p -f -- /system/bin/sh -c '<mount script>
        exec chroot <rootfs> /usr/bin/env -i <env> /usr/local/node/bin/node
        /opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js web
        --host 127.0.0.1 --port 7801 --no-open'"

# фолбэк, если ядро отказало: только mount namespace, /proc остаётся с host-pid
su -c "exec unshare -m -- /system/bin/sh -c '…то же самое…'"
```

`unshare -m` внутри `su` даёт приватный mount namespace; `-p -f` добавляет к нему
pid-namespace (`Sandbox.wrapGuest` выбирает форму по `RootShell.canPidNamespace`, а
без `-f` `unshare` вообще отказывается создавать pid-namespace). Одного mount
namespace мало: `/` в новом namespace остаётся в *shared*
propagation-группе init-namespace, и всё, что смонтировано позже, всплывает туда же.
Группу рвёт только гостевой util-linux — сначала само-бинд корня образа
(`mount --bind "$ROOT" "$ROOT"`, если `mountpoint -q "$ROOT"` ещё ничего не нашёл),
затем `chroot "$ROOT" /usr/bin/mount --make-rslave /`; у toybox-mount
propagation-опций нет (`mount --make-rslave /` → rc=1), поэтому старая строка
`mount --make-rslave / 2>/dev/null || true` была тихим no-op и убрана. `exec` перед
`chroot` и перед `node` сохраняет pid — сервису нужен один процесс, чей stdout он
читает.

Скрипт монтирования генерируется на каждый запуск (`MountPlan.rootScript`) и
сохраняется в `<filesDir>/logs/root-mount.sh`. Он выполняется в приватном
namespace и делает:

* само-бинд корня образа и `chroot "$ROOT" /usr/bin/mount --make-rslave /` — рвут
  shared propagation-группу **до** первого mount; toybox-mount этого не умеет, что
  видно в stderr: `dsh-plan: mount-propagation=rslave|already-private|unavailable|failed`;
* **свои pseudo-FS**: `/dev` — пустой tmpfs 2 МиБ, поверх — `mknod` для
  `null/zero/full/random/urandom/tty` (если `mknod` не разрешён, биндится один этот
  узел с хоста), затем `devpts` на `/dev/pts` и tmpfs `/dev/shm` 64 МиБ; `/proc` —
  свежий procfs; `/sys` — bind **read-only**. Хостовый `/dev` не биндится вовсе
  (`ScopePolicyTest` это проверяет), поэтому `/dev/block/…` в окружении не существует.
  Повторный запуск распознаётся по `mountpoint -q` для `/dev`, `/proc`, `/sys`
  (`dsh-plan: dev=already-mounted`), каталоги и `chmod 1777 $ROOT/tmp` — `mkdirp`/`chmod`;
* маски и привязки **внутрь образа**, чередуя их по глубине пути: маска каталога —
  `mount -t tmpfs -o mode=0755,size=256k`, маска файла — `mount --bind /dev/null`;
  привязка — `mount --bind <хост> $ROOT<dst>` под `mountpoint -q` (повтор даёт
  `dsh-mount: already mounted: …`), а read-only — отдельным проходом **после** всех
  привязок через гостевой util-linux (`chroot $ROOT /usr/bin/mount --bind -o ro`);
  toybox `remount,ro,bind` для этого не используется — он не работает;
* сбой маски **фатален** (агент увидел бы запрещённое), сбой привязки или
  отсутствующий источник — только предупреждение `dsh-mount: …` в stderr;
* `cd "$ROOT/work"` перед `exec chroot`, поэтому cwd харнесса — `/work`;
* с момента `--make-rslave` монтирования приватны и умирают вместе с процессом; в
  host-таблице остаётся ровно один само-бинд корня образа — сознательная и стабильная
  плата, повторных само-биндов `mountpoint -q` не создаёт.

Переменные гостя (`/usr/bin/env -i`): `HOME=/home/dsh`, `TMPDIR=/tmp`,
`PATH=/usr/local/bin:/usr/bin:/bin`, `TERM=xterm-256color`, `LANG=C.UTF-8`,
`DSH_HOME=/home/dsh/.dsh`, `DSH_WORKDIR=/work`,
`XDG_CACHE_HOME=/var/cache/dsh`, `DSH_HOST=127.0.0.1`, `DSH_PORT=7801`,
`HARNESS_MOBILE=1`. Хостовые `LD_LIBRARY_PATH`, `PROOT_TMP_DIR`, `PROOT_LOADER`
в гостя не попадают: `env -i` получает только перечисленное.

Готовность: сервис читает stdout/stderr и ждёт строку `dsh web: <url>`
(регексп `dsh web:\s*(https?://\S+)`, таймаут 180 с; фолбэк — loopback-URL на
строке про listen/ready). В URL одноразовый токен (`?token=`/`#token=` в
зависимости от версии), сервис берёт строку целиком. WebView грузит именно URL с
токеном: сервер выдаёт cookie и редиректит на «чистый» адрес.

## Запуск харнесса: fallback через proot

На устройствах, где proot умеет `execve`, задуман такой запуск:

```
<nativeLibraryDir>/libproot.so --link2symlink -0 -r <rootfs> -b <src>:<dst>[!] …
      /usr/bin/env -i <те же переменные> /usr/local/node/bin/node <entry> web …
```

с `LD_LIBRARY_PATH=<filesDir>/proot/lib` (плюс `nativeLibraryDir`, если он есть)
и `PROOT_TMP_DIR=<filesDir>/tmp`. Рабочий каталог в proot-режиме отдельно не
задаётся (`-w` в `prootArgs` нет): proot стартует в каталоге процесса сервиса, а
`/work` остаётся привязанным путём. Маски в proot-режиме — привязка пустого
каталога `<filesDir>/.empty`; в root-режиме они не нужны: их уже сделали
настоящими mount'ами. Хостовый `/proc` в proot-режиме не привязывается (иначе
`/proc/self/root` обходит все ограничения) — вместо него пустой каталог; см.
[SCOPES.md](SCOPES.md).

**Известное ограничение (честно).** В текущем коде и launcher
(`MountPlan.prootBinary` → `<filesDir>/proot/bin/proot`), и проба
`prootExecWorks()` берут копию proot из ассета, то есть из data-каталога. При
`targetSdk 34` `execve` там запрещён (код 126), поэтому на устройстве без root
план посчитает proot сломанным: при наличии `su` уйдёт в auto-root, без `su` —
в `Failed`. Проверка образа (`Bootstrap.verify`) при этом уже умеет брать
`nativeLibraryDir/libproot.so` — на ней и проверено, что этот файл исполняется.
Полный no-root запуск харнесса не тестировался: подробности и ручная диагностика —
в [TROUBLESHOOTING.md](TROUBLESHOOTING.md#код-126-и-targetsdk-34).

## WebView, доверенный origin и мост

WebView — обычный Chromium в процессе приложения. Внутренняя навигация
ограничена **одним точным origin**: `http` + `127.0.0.1` + порт
`HARNESS_PORT` (`Sandbox.DEFAULT_PORT`).

| Событие | Поведение |
|---|---|
| Главный кадр на свой origin | грузится в WebView, мост аттачится, скин инжектится |
| Главный кадр на чужой `http(s)` | открывается во внешнем браузере (`ACTION_VIEW`), WebView не уходит с харнесса |
| Главный кадр на `intent:`/`file:`/`content:` | блокируется |
| Субфрейм на чужой origin | блокируется; на `blob:`/`data:`/`about:` — разрешён (наследует origin) |
| `iframe`/`embed`/`object` документ с чужого origin | `shouldInterceptRequest` отдаёт пустой 403 (`Sec-Fetch-Dest`) |
| Смена страницы | `onPageStarted` аттачит мост только для своего origin, иначе снимает |

Мост — **не** `@JavascriptInterface`. `WebShellView` открывает
`WebView.createWebMessageChannel()` и отдаёт странице её конец (`postWebMessage`
адресует только главный кадр), поэтому субфрейм порт даже не получает. Вместе с
портом страница получает одноразовый токен этой загрузки (`BridgeToken`, 24 байта
из `SecureRandom`, кладётся в замыкание скина как `hxBridgeToken`): он не лежит в
DOM и не доступен скрипту, который просто выполнился на странице. Канал открывается
на доверенном origin и закрывается при уходе с него и в `destroy()`; скин и
`BOOT_JS` инжектятся по тому же условию. Окно попапов не создаётся
(`onCreateWindow` → false), доступ к файлам выключен, mixed content запрещён,
camera/mic отклоняются.

Каждый вызов проверяется трижды — доверенный origin, токен, метод из allow-list
(`WebShellView.handleCall` → `NativeBridge.dispatch`); отказ отвечает
`{"error":"untrusted"}` (или `unknown method`) и пишет предупреждение в logcat, так
что подделка видна, а не молчит. Ответы и события — тот же JSON, что описан в
`BridgeProtocol`: `{"type":"dsh-harness-reply","id":…,"payload":"…"}` и
`{"type":"dsh-harness-event","method":…,"payload":…}`; события доставляются в
`window.HarnessUI`. Исключения заворачиваются в `{ok:false,error:…}`.

**Allow-list — 9 методов** (`BridgeProtocol.METHODS`):

| Метод | Аргумент | Назначение |
|---|---|---|
| `runtimeState()` | — | `HarnessState` |
| `startHarness()` / `stopHarness()` / `restartHarness()` | — | управление сервисом |
| `scopeState()` / `setScope(json)` | — / JSON | область видимости, root |
| `logTail(n)` | int | хвост журнала: `n ≤ 400`, `n ≤ 0` → 100 строк, секреты маскируются |
| `agentFinished(title)` | String | уведомление «Ответ готов» после ответа агента |
| `pickPath()` | — | выбор каталога; ответ позже событием `HarnessUI.onPathPicked` |

События в страницу: `onScopeApplied`, `onScopeDenied`, `onPathPicked`. Скин реально
зовёт 5 из 9 (`runtimeState`, `scopeState`, `setScope`, `agentFinished`, `pickPath`) —
остальные нужны нативной панели и тестам.

Провайдеры, аккаунт и выход из него из моста убраны: их делает нативный экран
настроек (`ProviderStore`/`SecretPrefs`, `AccountAuth`), и страница к ключам не
имеет доступа. Нативной панели больше нет: `openPanel()`/`panelReady()` и
`assets/panel` удалены, статус и журнал живут в настройках. Zen-методов
(`zenState`, `setZen`, `detectZenSession`) тоже нет — Zen выпилен целиком.

## Сеть и foreground-сервис

* `usesCleartextTraffic="false"` + `res/xml/network_security_config.xml`:
  открытый HTTP разрешён только `127.0.0.1` и `localhost`; всё остальное — только
  HTTPS с системными якорями (эмуляторный `10.0.2.2` в шипнутой сборке не разрешён).
* `HarnessService` — foreground-сервис типа `specialUse`
  (`FOREGROUND_SERVICE_SPECIAL_USE`): под `targetSdk 34` это честный тип для
  «локальный сервер в фоне»; постоянное уведомление показывает состояние и URL.
  `START_STICKY` — когда включён «перезапускать после крэша» (дефолт) или автозапуск;
  `BootReceiver` ловит только `BOOT_COMPLETED` (`LOCKED_BOOT_COMPLETED` не
  подписывается: настройки лежат в credential-encrypted storage).

## Мобильный чат-скин

`WebShellView` после `onPageFinished` инжектит `assets/skin/mobile-chat.css` в
`<style id="hx-mobile-chat-skin">`, затем `mobile-chat.js`. Скин делает интерфейс
похожим на обычный телефонный чат: одна колонка, сайдбар — off-canvas «ящик»,
создаётся плавающая кнопка 44dp.

На живой странице проверено (сборки до 09.11, когда мост ещё был
`@JavascriptInterface` `HarnessNative` с 17 методами): `http://127.0.0.1:7801/`
поднимается, мост виден, скин и статус-строка на месте. Канальный мост текущей
сборки на устройстве **не проверялся** — он покрыт JVM-тестами
(`BridgeTokenTest`, `BridgeRedactionTest`, `ScopeGuardTest`).
Детальные CDP-замеры (раскладка 471 px, drawer `fixed 320×985`, композер
455×102, `skinApplied=1`) снимались на более ранней сборке и на текущей не
повторялись; скриншоты — `build-cache/shots/`.

Гейт: скин включается только когда в DOM есть реальные контейнеры фронтенда —
`[class*="sidebarCol"]` (плагин layout) и `[data-conversation-content]` (плагин
conversation). Их нет (другая версия фронтенда) — скин не применяется, страница
остаётся штатной десктопной, в logcat одна строка `[skin] not applied: …`. Это
осознанная деградация, а не ошибка. Логи (тег `DSHWeb`): `[skin] applied`,
`[skin] drawer ready`, `[skin] not applied: …`.

## Логи

Журнал живёт в памяти приложения (`HarnessBus`, последние 400 строк с метками
времени) и **зеркалится в logcat под тегом `HarnessBus`, уровень INFO**:
`Log.i("HarnessBus", line)`. Поэтому `adb logcat -s HarnessBus` видит всё, что
видно в приложении, — это и есть основной путь диагностики на устройстве:

* `state: bootstrap <шаг> <процент>`, `state: starting pid=…`,
  `state: running pid=… url=…`, `state: failed <текст>`, `state: stopped`;
* `plan: chroot|proot …`, `plan: <предупреждение>`, `plan: launch blocked: …`;
* `exec: <argv>`;
* `ds[h] <строка>` — сырой stdout/stderr харнесса (поток склеен), включая
  `ds[h] dsh web: http://127.0.0.1:7801/?token=…`.

Тег выбран один и INFO, а не VERBOSE: часть прошивок выкидывает verbose-логи
сторонних приложений, а ready-строка и argv — первое, что нужно при разборе.
Отдельно: `HarnessBootstrap` (шаги установки), `DSHWeb` (WebView и скин),
`HarnessSandbox`/`HarnessService` (план запуска и процесс),
`AndroidRuntime` (краши). `device-check.ps1` ищет `state: running …` или
`dsh web: https?://…` именно в `HarnessBus`.

## Экран и состояния

`MainActivity` строит всё программно (XML-layout'ов нет, `viewBinding = false`).

| Состояние | Что видно |
|---|---|
| `Stopped` | «Остановлено», подсказка запустить из настроек |
| `Bootstrapping` | «Подготовка» + шаг и полоса |
| `Starting` | «Запуск», `pid N` |
| `Running` | WebView с GUI, оверлей скрыт |
| `Failed` | «Ошибка», текст + «показать лог» (до 40 строк) |

Кнопок «Запустить/Остановить/Настройки» поверх оверлея нет: пока харнесс
работает, экран целиком принадлежит чату, а чип `☰` в правом верхнем углу
показывается только когда харнесс не запущен — это «аварийный выход» в настройки
(там же кнопки «Запустить», «Остановить», «Перезапустить»). При холодном старте
приложение само вызывает `HarnessControl.start`, если состояние `Stopped`
(повторный запуск не дублируется). При первом запуске просится
`POST_NOTIFICATIONS`; широкие режимы области видимости отдельно просят
legacy-доступ к памяти, `SDCARD` — нет. Пока харнесс работает и включён
`keepAwake`, держится `FLAG_KEEP_SCREEN_ON`.

Уведомления: foreground-уведомление сервиса (состояние и URL) и отдельное
«Ответ готов» — его присылает `agentFinished` из скина на переходе busy → idle;
если `MainActivity` на экране, уведомление не показывается.

## Остановка, сироты и переживание перезагрузки

Остановка: сервис убивает дерево процессов — сначала потомков от листа к корню
(обход `/proc`), затем лидера `destroyForcibly`; состояние `Stopped`, wake lock
отпускается. Root-режим не требует ручного размонтирования: после `--make-rslave`
монтирования namespace приватны и исчезают вместе с процессом, а в host-таблице
остаётся только само-бинд корня образа.

Перед запуском сервис чистит **сирот от прошлой установки/запуска**:
`killOrphans(argv)` ищет процессы с тем же argv (через `/proc` и
`ps -A -o PID,ARGS` из-под `su`), шлёт `SIGKILL` с тремя эскалациями и ждёт до
~3 с, после чего повторно проверяет порт (`portWarning`). Это защита от
`EADDRINUSE` на 7801, когда старый `node` пережил падение приложения. Разбор
ручного случая — в [TROUBLESHOOTING.md](TROUBLESHOOTING.md#порт-7801-занят-чужой-node).

| Данные | Переживает перезагрузку | Переживает сброс окружения |
|---|---|---|
| rootfs (Debian, Node, dsh) | да | нет, ставится из APK |
| `dsh-home` (настройки, ключи, сессии) | да | да |
| область видимости, настройки приложения | да | да |
| запущенный харнесс | нет | — |

## Проверено на устройстве

* установка новой сборки (`dev.mshq.harness`, `targetSdk 34`) → bootstrap
  распаковал образ, `проверка 100%`;
* chroot-путь запускает `node` под root; harness отвечает на
  `http://127.0.0.1:7801` (401 без токена — правильно);
* `HarnessService` стартует как `specialUse` FGS (`startForegroundCount=1`);
* страница GUI поднимается, мост виден (на тех сборках — `HarnessNative`,
  17 методов; текущий канальный мост из 9 методов на устройстве не проверялся),
  скин и статус-строка на месте;
* `nativeLibraryDir/libproot.so --version` печатает баннер proot;
* `dsh web` и отдача клиента по токен-URL (941 КБ, GET 200);
* отказ proot на этом ядре (`execve … No such file or directory` /
  `Permission denied`), поэтому основной путь — chroot;
* монтирования на живом харнессе: `dsh-plan: proc-ns=private|host dev=minimal`,
  `dsh-plan: dev=minimal` (на повторном запуске — `dsh-plan: dev=already-mounted`),
  `dsh-mount: already mounted: …` для уже стоящих привязок (`/proc` и `/sys` занимает
  pseudo-FS-шаг, и политика их пропускает), `dsh-mount: skip mask …: absent in the image`
  и `dsh-mount: warning: read-only views stayed writable (mount --bind -o ro failed)`
  (норма — маски внутри образа);
* плагины: 310 пакетов `@deepseek-ai`, без `pending`/`did not activate`.

## Что не проверено на устройстве

* полный запуск без root (proot из `nativeLibraryDir`) — root на тестовом
  устройстве выдан всегда; проверен только `libproot.so --version`;
* вход в аккаунт (кнопка «Войти» в UI самого харнесса — `harness://auth` и
  intent-filter для него удалены, приложение только открывает страницу) и живые
  провайдеры: ключи теперь вводятся в нативном экране настроек;
* поведение при нехватке места/прерывании распаковки;
* разные прошивки (KernelSU/Magisk, Android 10–16);
* детальные CDP-замеры скина на этой сборке.