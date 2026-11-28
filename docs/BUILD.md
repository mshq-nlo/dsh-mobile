# Сборка и установка

Документ описывает, как собирается самодостаточный APK на этой машине: из чего
состоит бандл, как его пересобрать, как собрать APK и как проверить результат на
телефоне.

Все команды — для Windows PowerShell 5.1 (pwsh 7 на машине нет, он не нужен;
`build-bundle.ps1` намеренно ASCII-only).

## Два шага

```
scripts/build-bundle.ps1        готовит образ и кладёт его в assets/bootstrap/
        │                       (rootfs.bin, proot-aarch64.bin, manifest.json)
        ▼
build.ps1 -Task assembleDebug   собирает APK, упаковывая всё это внутрь
        │                       (+ jniLibs: proot как нативная библиотека)
        ▼
app/build/outputs/apk/debug/app-debug.apk
```

Телефон ничего не качает и ничего не устанавливает: при первом запуске приложение
только распаковывает ассеты. «Bootstrap base URL» больше не существует — не
возвращайте его.

## Что нужно на сборочной машине

| Компонент | Путь / версия |
|---|---|
| Android SDK | `%LOCALAPPDATA%\Android\Sdk` |
| JDK для APK | `%USERPROFILE%\.gradle\jdks\eclipse_adoptium-21-amd64-windows.2` |
| JDK Android Studio (jbr) | 25 — AGP его не принимает, `build.ps1` не использует |
| Gradle | 8.13 в `%USERPROFILE%\.gradle\wrapper\dists` |
| adb | `C:\Users\Пользователь\Desktop\platform-tools\adb.exe` |
| node + npm | нужны для дерева dsh |
| curl.exe | `C:\Windows\System32\curl.exe` |
| bsdtar | `C:\Windows\System32\tar.exe` (bsdtar 3.8.9; нужен для `.deb`/`.tar.xz`) |
| Диск | ~4 ГБ под `build-cache/` |

## Шаг 1: бандл (`scripts/build-bundle.ps1`)

```
powershell -ExecutionPolicy Bypass -File .\scripts\build-bundle.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\build-bundle.ps1 -SkipDownload
powershell -ExecutionPolicy Bypass -File .\scripts\build-bundle.ps1 -Clean
powershell -ExecutionPolicy Bypass -File .\scripts\build-bundle.ps1 -OutDir D:\bundle
```

| Флаг | Смысл |
|---|---|
| `-Clean` | удалить `build-cache/` и собрать с нуля (нужна сеть) |
| `-SkipDownload` | оффлайн: сеть не трогать; каждый артефакт берётся из `build-cache/` и проверяется по sha256; отсутствующий — код 3 |
| `-OutDir` | куда класть результат, по умолчанию `app\src\main\assets\bootstrap` |

Коды выхода: `0` — бандл готов; `2` — не хватает места; `3` — upstream-артефакт
недоступен/неверного формата/не сошёлся по хешу; `1` — прочее.

Откуда берутся артефакты (только официальные источники):

| Артефакт | Источник | Проверка |
|---|---|---|
| Debian rootfs | Docker Hub, официальный `library/debian:bookworm-slim`, arm64-манифест, слой `sha256:2d66c782e4847b8495b17a4b86be1159aa13d140fe4fd17cb1d536953d5114c6` (28 144 358 Б) | digest слоя = sha256 блоба, проверяется end-to-end; если upstream «уехал», скрипт предупредит и соберёт из нового |
| Node.js 24.21.0 linux-arm64 | `nodejs.org/dist/v24.21.0/node-v24.21.0-linux-arm64.tar.xz` | sha256 из `SHASUMS256.txt`, есть встроенный фолбэк |
| proot / libtalloc / libandroid-shmem | `packages.termux.dev/apt/termux-main/`: `proot_5.1.107.102`, `libtalloc_2.5.0`, `libandroid-shmem_0.7` (aarch64) | sha256 из индекса `Packages` |
| дерево `@deepseek-ai/dsh` | `npm install @deepseek-ai/dsh@0.2.1-rc.5 --os=linux --cpu=arm64 --libc=glibc --ignore-scripts` | версия из `local.properties` (`dshPinnedVersion`), версия node — `nodePinnedVersion` |
| pnpm 11.28.5 | npm-тарбол `pnpm@11.28.5` с `registry.npmjs.org` | sha256 закреплён в `build-bundle.ps1` — `1ef4e447a68713656064f3f174c0f44719960a043a3fe2299169d08cf1dbf8ee` (5 736 887 Б), сверяется с `dist.integrity` из ответа реестра; pnpm требует Node >= 22.13, это проверяется при сборке |

pnpm едет в образ как `/opt/pnpm` — только `bin/`, `dist/`, `package.json` и
`LICENSE` (без `CHANGELOG.md`/`README.md`), плюс `sh`-шимы `/usr/local/bin/pnpm` и
`/usr/local/bin/pnpx`; оба запускают
`exec /usr/local/node/bin/node /opt/pnpm/bin/pnpm.mjs "$@"` (для `pnpx` — `pnpx.mjs`).
Зачем он нужен — в разделе «Плагины и pnpm» ниже.

`--os/--cpu/--libc` и `--ignore-scripts` обязательны: иначе npm поставит
win32-бинари или попытается выполнить postinstall чужой платформы.

### Прунинг, доставка рантайм-пакетов и аудит

Порядок в `build-bundle.ps1`: `Install-DshTree` → `Ensure-RuntimePackages` →
`Prune-DshTree` (внутри неё — `Assert-NoMissingDshDeps`).

`Prune-DshTree` удаляет `.map`/`.d.ts`/`.md`, тесты, wasm, `sherpa-onnx-*` и
`*-win32-*`/`*-darwin-*`. Целые пакеты из `@deepseek-ai` защищены: правило
`win32|darwin` применяется только к подкаталогам внутри пакетов, а
`dsh-win32-process` (68 КБ JS-шим, не win32-бинарь) в явном списке `keepPackages`.
В этой сборке дерево после прунинга — 309,7 МБ в 33 859 файлах, 310 пакетов
(порог предупреждения — `PruneLimitMb = 350`).

**Почему это важно.** Прунинг уже один раз сломал образ: вырезанный
`@deepseek-ai/dsh-win32-process` оставил `dsh web` работающим, но 9 плагинов в
pending (bash-sandbox, permission, ptc-runtime, open-in-app, terminal-controller,
ui-deliverables, workspace-changes, subprocess, sandbox) — у агента не было shell
и терминала. А `dsh-client-store`, `dsh-client-ui-primitives`,
`dsh-client-ui-slots`, `dsh-client-ui-dockkit` npm не ставит на linux/arm64:
они достижимы только по optional/peer-связям, и без них не поднимается GUI.

**`Ensure-RuntimePackages`** вызывает `scripts/ensure-runtime-packages.mjs <tree>
<version> --tgz-dir build-cache/downloads/npm-fix`: скрипт проверяет 5 пакетов
(`dsh-client-store`, `dsh-client-ui-primitives`, `dsh-client-ui-slots`,
`dsh-client-ui-dockkit`, `dsh-win32-process`), берёт их из оффлайн-кэша
`npm-fix/*.tgz`, иначе просит npm; если пакет всё равно отсутствует — ненулевой
код, и бандл не собирается.

**`Assert-NoMissingDshDeps`** после прунинга запускает аудит:

```
node scripts/find-missing-deps.mjs build-cache/dsh-tree
```

Скрипт сканирует `import`/`require`/`package.json` всех пакетов `@deepseek-ai` и
печатает отсутствующие. `Assert-NoMissingDshDeps` пропускает только строки
`(optionalDependencies)`; любая другая пропажа — `Stop-Critical 3` с текстом
`pruning removed runtime dependencies: …`. Тихо собрать сломанный образ нельзя.

Нормальный вывод аудита для этой сборки: `packages present: 310`, `missing: 8`, и
все 8 — optional-платформенные: `libreoffice-kit-darwin-arm64/x64`,
`libreoffice-kit-win32-arm64/x64`, `libreoffice-kit-wasm`,
`node-addon-system-darwin-arm64/x64`, `node-addon-system-linux-x64`. Их отсутствие
намеренное (это чужие платформы/ленивые фичи), всё остальное в «missing» —
регрессия бандла.

### Почему файлы называются `.bin`

aapt2 особо обрабатывает ассеты, имя которых оканчивается на `.gz`: распаковывает
их при упаковке APK и кладёт результат как `.tar` (в этом проекте — 576 МБ,
stored, без сжатия). Приложение получает не gzip-поток и падает на распаковке.

Поэтому ассеты называются `rootfs.bin` и `proot-aarch64.bin`, а в
`app/build.gradle.kts` стоит:

```kotlin
androidResources {
    noCompress += listOf("bin", "xz")
}
```

Внимание: комментарии и `-OutDir` внутри `build-bundle.ps1` всё ещё говорят
`rootfs.tar.gz`/`proot-aarch64.tar.gz` — это устаревший текст, фактически на диск
пишутся `.bin`. Не «исправляйте» имена обратно.

### Почему слоем Debian нельзя манипулировать на Windows

Слой не распаковывается на NTFS: `build-bundle.ps1` читает исходный tar-поток,
дописывает в него свои записи (node, дерево dsh, каталоги, `resolv.conf`) и
сжимает заново. Причина — usrmerge-симлинки (`bin -> usr/bin`, `lib -> usr/lib`,
`sbin -> usr/sbin`), права и владельцы: Windows `bsdtar` их теряет, и в образе
ломается glibc-loader (`bad ELF interpreter`). Не распаковывайте образ на Windows
и не собирайте tar обратно вручную.

### Результат бандла (эта сборка)

```
assets/bootstrap/rootfs.bin          144 813 842 Б
  sha256 1687c661018dcd68c4a3122456b22d64ca178e981747fe7728393e8837c79f71
assets/bootstrap/proot-aarch64.bin   135 389 Б
  sha256 a05af1868181c56ecdadb798f539383bde0f1709bc022b2710a97c1f840adb33
assets/bootstrap/manifest.json       354 Б
```

Числа выше совпадают с `manifest.json` и с полем `assets` в
`app/build/outputs/apk/debug/build-info.json`, который пишет `build.ps1`; там же
лежат байты/sha256 самого APK. Если эти цифры расходятся с рукописным текстом —
верна цифра из `build-info.json`, а текст надо править.

Внутри образа: 43 421 запись, около 520 МБ распакованного; node 24.21.0
(122 893 672 Б), pnpm 11.28.5 (`/opt/pnpm`), дерево dsh — 33 859 файлов / 309,7 МБ /
310 пакетов `@deepseek-ai` (включая все 5 восстановленных: `dsh-win32-process`,
`dsh-client-store`, `dsh-client-ui-primitives`, `dsh-client-ui-slots`,
`dsh-client-ui-dockkit`).

`manifest.json` (формат 1) — единственный контракт между бандлом и приложением:
`format`, `arch`, `rootfs{file,bytes,sha256}`, `proot{file,bytes,sha256}`,
`nodeVersion`, `dshVersion`, `pnpmVersion`, а с недавних пор ещё и
`rootfs.unpackedBytes` — честный распакованный размер образа (`Bootstrap` берёт его
для проверки места). Поле необязательное: в шипнутом сейчас `manifest.json` его
**ещё нет** (манифест старый), и тогда приложение считает распакованный размер
равным **800 МБ** (`Bootstrap.DEFAULT_UNPACKED_BYTES`). Манифест **генерируется из
фактических файлов**, руками не правится; расхождение любой цифры — ошибка установки
на устройстве.

### Плагины и pnpm

`dsh plugin add` / `dsh plugin remove` (и плагинный UI, включая сторонний
`dshmarket`) не ставят пакеты сами — они вызывают `pnpm` в каталоге профиля
`$DSH_HOME/profiles/<profile>`. В образах без пакетного менеджера установка падала
с `pnpm was not found` (код 127) и в профиль не попадало ничего, поэтому pnpm
11.28.5 теперь лежит внутри `rootfs.bin` (`/opt/pnpm` + шимы в `/usr/local/bin`,
которые есть в гостевом `PATH`), а pnpm требует Node >= 22.13 — это проверяется при
сборке бандла. Плагины ставятся в `$DSH_HOME/profiles/<profile>/`, то есть в
постоянный каталог **вне** распаковываемого образа, и переживают обновление rootfs;
там же, в `/home/dsh/.local/share/pnpm/store/v11`, лежит store pnpm. Проверено на
устройстве: `pnpm -v` → 11.28.5, `pnpm view dshmarket` резолвится, установка
`js-yaml` в scratch-каталог завершается успешно.

pnpm распространяется под MIT: текст лицензии — `assets/licenses/MIT-pnpm.txt`, он
же едет в образ как `/opt/pnpm/LICENSE`; строка компонента — в
`app/src/main/assets/licenses/NOTICE.md`.

`build-cache/` (не коммитится): скачанные архивы (`downloads/npm-fix/*.tgz` — те
самые 5 пакетов), `dsh-tree/`, собранный `image/`, `proot-tree/`, `*-stamp.json`,
`npm-install.log`, `shots/`. `-SkipDownload` работает только при целом кэше.

## proot как нативная библиотека (jniLibs)

С `targetSdk 34` proot нельзя исполнять из `assets`/data-каталога: Android 10+
запрещает `execve` файлов в `app_data_file` (код 126). Поэтому в репозитории
лежит **вторая** копия proot в виде нативных библиотек:

```
app/src/main/jniLibs/arm64-v8a/libproot.so          259 832 Б
app/src/main/jniLibs/arm64-v8a/libtalloc.so          33 592 Б
app/src/main/jniLibs/arm64-v8a/libandroid-shmem.so   14 432 Б
```

Это не генерируемые файлы: они лежат в исходниках и попадают в APK через
`sourceSets`/`jniLibs.srcDirs("src/main/jniLibs")`. В манифесте для них стоит
`android:extractNativeLibs="true"`, в `app/build.gradle.kts` —
`packaging.jniLibs.useLegacyPackaging = true` (иначе AGP упакует библиотеки
сжатыми в APK и не распакует их на устройстве).

Требования к файлам:

* `libproot.so` — это ELF-исполняемый proot 5.1.107.102 (aarch64), а не
  библиотека; расширение `.so` и имя `lib*.so` нужны только чтобы Android
  согласился положить файл в `lib/<abi>/`;
* `libtalloc.so` — `libtalloc.so.2` **без версии в имени**: `jniLibs` не умеет
  класть файлы с суффиксом `.2`, поэтому симлинк `libtalloc.so.2 → libtalloc.so`
  делает приложение в `<filesDir>/proot/lib` при установке
  (`AppPaths.ensureProotLibAliases`);
* `libandroid-shmem.so` — зависимость proot, имя уже подходящее.

Обновлять их нужно вместе с `proot-aarch64.bin`: проще всего взять готовые файлы
из `build-cache/proot-tree/` (там `bin/proot`, `lib/libtalloc.so.2`,
`lib/libandroid-shmem.so`), переименовать `bin/proot` → `libproot.so`,
`libtalloc.so.2` → `libtalloc.so` и скопировать в `jniLibs/arm64-v8a/`.
После этого — чистая сборка APK.

Проверка после установки:

```
adb shell su -c 'ls /data/app/*/dev.mshq.harness*/lib/arm64/'
# libproot.so, libtalloc.so, libandroid-shmem.so
adb shell su -c '/data/app/*/dev.mshq.harness*/lib/arm64/libproot.so --version'
# печатает баннер proot
```

Ассет `proot-aarch64.bin` при этом остаётся: из него приложение раскладывает
`<filesDir>/proot` (библиотеки + симлинки + старый launcher), это нужно для
fallback-пути и для проверки образа без `su`.

## Шаг 2: APK (`build.ps1`)

```
powershell -ExecutionPolicy Bypass -File .\build.ps1
powershell -ExecutionPolicy Bypass -File .\build.ps1 -Task clean assembleDebug
powershell -ExecutionPolicy Bypass -File .\build.ps1 -Task clean lintDebug testDebugUnitTest assembleDebug
powershell -ExecutionPolicy Bypass -File .\build.ps1 -Task installDebug
powershell -ExecutionPolicy Bypass -File .\build.ps1 -Offline
```

На сборке 09.11.2026 полный набор (`clean lintDebug testDebugUnitTest assembleDebug`)
дал `BUILD SUCCESSFUL`: **186 тестов, 0 падений, 15 skip** (симлинки не создаются на
Windows) и **lint: 0 ошибок / 87 предупреждений**. Тесты и lint — тоже проверки хоста:
они не заменяют запуск на телефоне.

Скрипт уходит от не-ASCII пути через junction `C:\dsh-build\mobile`, подставляет
JDK 21 из `~/.gradle/jdks`, находит Gradle 8.13, выставляет
`ANDROID_HOME`/`ANDROID_SDK_ROOT`, пишет лог в `build-last.log` и печатает путь к
APK. Параметры: `-Task`, `-Offline`, `-Sdk`, `-GradleBin`, `-JavaHome`.

Результат: `app\build\outputs\apk\debug\app-debug.apk`. Пакет — `dev.mshq.harness`
(суффикса `.debug` больше нет), подпись — debug-ключ, `isDebuggable = false`
(сборка не отлаживается через `run-as`, WebView DevTools включаются только
переменной `DSH_WEBVIEW_DEBUG=1` при сборке).

Рядом с APK `build.ps1` пишет **`app\build\outputs\apk\debug\build-info.json`** —
машинный отчёт об этой сборке: байты и sha256 APK, дата, `versionName`/`versionCode`,
пакет, варианты Gradle-задач, байты и sha256 обоих ассетов из `manifest.json`,
пины рантайма (`dshVersion`, `nodeVersion`, `pnpmVersion`, `imageFormat`, `imageArch`,
`imageRootfsBytes`), путь к JDK и версию Java, Gradle, AGP, Kotlin, `compileSdk`,
`minSdk`, `targetSdk`, `sdkRoot`, команду сборки и путь к логу. **Это источник истины
для чисел в документации:** рукописные размеры/хеши в `README.md` и в этом файле
должны либо совпадать с ним, либо ссылаться на него.

### Подпись release

`assembleRelease`/`packageRelease` **падают на этапе конфигурации**, если в окружении
нет всех четырёх переменных: `DSH_KEYSTORE` (путь к `.jks`/`.keystore`),
`DSH_KEYSTORE_PASSWORD`, `DSH_KEY_ALIAS`, `DSH_KEY_PASSWORD`; отдельная проверка
падает, если `DSH_KEYSTORE` указывает на несуществующий файл. Release-keystore в
репозитории нет и не должно быть: `.gitignore` закрывает `*.keystore` и `*.jks`,
ключ живёт вне дерева (сгенерировать — `keytool`, хранить у владельца). Debug-ключ
release не подписывает, неподписанный release выпустить нельзя — это осознанно.

**Про размер APK.** Чистая сборка (`-Task clean` + `assembleDebug`) этой версии
даёт `150 782 711 Б` (143,8 МиБ, 9 ноября 22:24), sha256
`3c1a7b0142b411d027e42402acb9ac50abf94b56080fe48f07c6ce6062c3cfe3` — обе цифры из
`app\build\outputs\apk\debug\build-info.json`. Цифра немного плавает от
пересборки к пересборке (ресурсы, zip-выравнивание) — это норма; сумма записей
zip сходится с файлом, дубликатов имён нет. Инкрементальная упаковка после
подмены `rootfs.bin` оставляет в архиве мёртвые записи — файл раздувается до
~272 МБ при том же содержимом. Поэтому **после замены ассетов собирайте с
`-Task clean`**; `device-check.ps1` тоже предупреждает, если APK больше 200 МБ.
На установку раздутый APK не влияет, на раздачу — да.

## Шаг 3: проверка на телефоне

```
powershell -ExecutionPolicy Bypass -File .\scripts\device-check.ps1 -Package dev.mshq.harness
```

`-Package` нужен, пока в параметрах скрипта по умолчанию стоит старое имя
`dev.mshq.harness.debug`: без него установка/запуск/`force-stop` уйдут не
туда. Это долг скрипта, а не приложения.

Скрипт: сам находит adb (`ANDROID_HOME`, `ANDROID_SDK_ROOT`,
`%LOCALAPPDATA%\Android\Sdk`, `PATH`), проверяет API/ABI/модель, свободное место
на `/data` и наличие root, ставит APK (`-SkipInstall` — не ставить), запускает
`MainActivity`, до `-Wait` секунд (по умолчанию 240) поллит logcat, дампит текст
UI через uiautomator, делает скриншот в `build-cache\shots\device-<время>.png`,
печатает хвост лога и останавливает приложение (`-KeepRunning` — не
останавливать). Готовность = `state: running …` или `dsh web: https?://…` в
теге `HarnessBus`.

Параметры: `-Apk`, `-Package`, `-Wait`, `-SkipInstall`, `-KeepRunning`.
Коды: `0` — харнесс поднялся, `1` — нет adb, `2` — нет устройства, `3` —
APK/установка, `4` — ready-строку не дождались.

Полезные строки: `HarnessBus` (INFO, сюда сервис зеркалит свой журнал):
`ds[h] dsh web: http://…`, `state: running pid=… url=…`, `plan: …`, `exec: …`,
`state: failed …`; `HarnessBootstrap` (шаги распаковки/проверки), `DSHWeb`
(`[skin] …`), `AndroidRuntime` (краши).

`scripts/smoke-adb.ps1` — прошлая проверка (ждала 1,5 ГБ и старый флоу, пакет по
умолчанию тоже старый); оставлен, но актуальный инструмент — `device-check.ps1`.

## Устаревшие скрипты

Не участвуют в текущем пайплайне; не документируйте их как способ сборки.

| Файл | Почему устарел |
|---|---|
| `scripts/make-bootstrap-release.ps1` | старый GitHub-release-флоу: приложение качало rootfs/node/proot при первом запуске. Теперь всё внутри APK |
| `scripts/pack-rootfs.ps1` | упаковка rootfs в `assets/rootfs.tar.gz`; имя `.gz` ломается aapt2, а текущий бандл собирает `build-bundle.ps1`. Deprecation-заголовок в шапке есть |
| `scripts/build-image-wsl.sh` | старый способ сборки образа в WSL; `build-bundle.ps1` его не вызывает |
| `scripts/verify-image*.sh`, `scripts/check-tar-stream.py` | разовые проверки из WSL с зашитыми путями старого пайплайна |
| `scripts/run-locally.md` | памятка про ручную проверку на телефоне; актуальна, но описывает ручной флоу, а не пайплайн. Сборка и установка — этот документ |
| `scripts/storage-diagnose.sh` | разовая диагностика `/data` на устройстве; applicationId в ней уже `dev.mshq.harness` |
| `build-cache/*.sh`, `build-cache/device-check/` | черновые пробы на телефоне, не продукт |

Раньше в `scripts/` лежали CDP-пробы `inspect-webview.mjs`, `inspect-skin.mjs` и
`inspect-drawer.mjs`; в текущем дереве их **нет**. Вместо них: в debug-сборке
WebView remote debugging включён (`BuildConfig.DEBUG` →
`WebView.setWebContentsDebuggingEnabled(true)`), поэтому раскладку снимают
вручную — `chrome://inspect` на машине с подключённым по adb телефоном (или
`adb forward tcp:9222 localabstract:webview_devtools_remote_<pid>` и
`http://127.0.0.1:9222`).

## Быстрый чек-лист

1. `scripts\build-bundle.ps1` → в `assets/bootstrap` появились `rootfs.bin`,
   `proot-aarch64.bin`, `manifest.json`.
2. `Get-FileHash` совпадает с `manifest.json` (иначе `-Clean` и повторить).
3. `node scripts/find-missing-deps.mjs build-cache/dsh-tree` → `packages present:
   310`, `missing: 8` и все 8 — optional-платформенные; иначе бандл сломан.
4. `jniLibs\arm64-v8a\` содержит `libproot.so`, `libtalloc.so`,
   `libandroid-shmem.so` (иначе proot-путь получит 126).
5. `build.ps1 -Task clean assembleDebug` (clean обязателен после замены ассетов)
   → APK ~143,8 МиБ (`150 782 711 Б` на 9 ноября, 22:24); сверить с
   `app\build\outputs\apk\debug\build-info.json`.
6. `scripts\device-check.ps1 -Package dev.mshq.harness` → код 0 и
   `state: running …` (или `dsh web: http://…`) в теге `HarnessBus`.
7. Если код 4 — смотреть [TROUBLESHOOTING.md](TROUBLESHOOTING.md), разделы про
   proot/chroot, код 126 и pending-плагины.