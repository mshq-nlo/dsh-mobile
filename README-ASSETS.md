# Ассеты сборки: что нужно, чтобы пересобрать APK

APK не собирается из одного исходного кода: внутрь него упакован готовый
рантайм-бандл. Этот файл описывает бандл, его контрольные суммы и то, как его
получить. Ссылаются на него `HANDOFF.md` и `build/SHA256SUMS.txt` передачи.

**Без файлов из таблицы APK не пересобрать.** Сами файлы лежат в
`app/src/main/assets/bootstrap/`.

| Файл | Байт | sha256 | В исходниках передачи |
|---|---|---|---|
| `rootfs.bin` | 144 813 842 | `1687c661018dcd68c4a3122456b22d64ca178e981747fe7728393e8837c79f71` | **нет** (с 09.11.2026 снова исключён: передача везёт APK, а не 145 МБ ассетов) |
| `proot-aarch64.bin` | 135 389 | `a05af1868181c56ecdadb798f539383bde0f1709bc022b2710a97c1f840adb33` | **нет** (бит-в-бит лежит внутри APK) |
| `manifest.json` | 354 | — (генерируется) | да |

Все три файла лежат в `app\src\main\assets\bootstrap\` и попадают в APK. С
09.11.2026 `rootfs.bin` и `proot-aarch64.bin` **не** входят в передачу исходника:
сам бандл лежит внутри `app-debug.apk` без сжатия, и его можно достать оттуда
(`unzip app-debug.apk assets/bootstrap/rootfs.bin`) либо собрать заново скриптом
`scripts/build-bundle.ps1`. Так передача остаётся размером с APK, а не с APK плюс
два дубликата архива. **Бит-в-бит воспроизводимость сборки образа пока не
гарантируется** (mtime/uid/gid/`SOURCE_DATE_EPOCH` не нормализованы).

## Что это такое

**`rootfs.bin`** — gzip-сжатый tar-образ Debian 12 bookworm-slim arm64, внутрь
которого добавлены Node.js, дерево `@deepseek-ai/dsh` и pnpm:

* 43 421 tar-запись, ~520 МБ в распакованном виде;
* `usr/local/node/bin/node` 24.21.0 (glibc, arm64, 122 893 672 Б);
* `/opt/dsh/node_modules/@deepseek-ai/…` — 33 859 файлов, 309,7 МБ, 310 пакетов
  (после прунинга, см. `docs/BUILD.md`);
* `/opt/pnpm` — pnpm 11.28.5 (452 файла, 21,2 МБ) плюс шимы
  `/usr/local/bin/pnpm` и `/usr/local/bin/pnpx`, которые запускают его тем же
  node из образа. Нужен потому, что `dsh plugin add/remove` ставит плагины не
  сам, а вызывает `pnpm` в каталоге профиля: без него установка плагина падала
  с «pnpm was not found» (код 127);
* ничего не скачивается на телефоне: приложение только распаковывает этот файл.
  Исключение — установка плагина: pnpm идёт в реестр по явной команде
  `dsh plugin add`.

**`proot-aarch64.bin`** — gzip-сжатый tar с Termux-сборкой proot 5.1.107.102
(aarch64) и его библиотеками `libtalloc.so.2`, `libandroid-shmem.so`. При
установке приложение раскладывает его в `<filesDir>/proot` (fallback-лаунчер).
Копия proot как нативных библиотек (`app/src/main/jniLibs/arm64-v8a/`) — это
отдельные файлы, они уже лежат в исходниках и в APK; их не нужно собирать из
этого архива.

**`manifest.json`** — единственный контракт между бандлом и приложением:
`format`, `arch`, `rootfs{file,bytes,sha256}`, `proot{file,bytes,sha256}`,
`nodeVersion`, `dshVersion`, `pnpmVersion` и необязательный `rootfs.unpackedBytes`
(распакованный размер образа; в шипнутом сейчас манифесте поля ещё нет, и тогда
приложение считает 800 МБ). Генерируется из фактических файлов,
руками не правится: расхождение любой цифры — ошибка установки на устройстве.

## Как получить бандл

Штатный способ — скрипт сборки образа (Windows PowerShell 5.1):

```
powershell -ExecutionPolicy Bypass -File .\scripts\build-bundle.ps1
powershell -ExecutionPolicy Bypass -File .\scripts\build-bundle.ps1 -SkipDownload
powershell -ExecutionPolicy Bypass -File .\scripts\build-bundle.ps1 -Clean
powershell -ExecutionPolicy Bypass -File .\scripts\build-bundle.ps1 -OutDir D:\bundle
```

| Флаг | Смысл |
|---|---|
| без флагов | докачать недостающее из официальных источников и собрать |
| `-SkipDownload` | оффлайн: брать всё из `build-cache/`, каждый артефакт проверять по sha256 |
| `-Clean` | удалить `build-cache/` и собрать с нуля (нужна сеть) |
| `-OutDir` | куда положить результат (по умолчанию `app\src\main\assets\bootstrap`) |

Что нужно: сеть (кроме `-SkipDownload`), node + npm, curl, bsdtar (в Windows 10+
это `tar.exe`), ~4 ГБ под `build-cache/`. Полное описание флагов, источников и
кодов выхода (`0` — готово, `2` — нет места, `3` — upstream/хеш, `1` — прочее) —
в [docs/BUILD.md](docs/BUILD.md).

### Если `rootfs.bin` уже есть в готовом APK

Из собранного APK файл можно достать обратно: он лежит там без сжатия
(`noCompress += listOf("bin", "xz")`), поэтому байты совпадают с исходными.

```powershell
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::OpenRead("app-debug.apk")
$e = $zip.Entries | Where-Object { $_.FullName -eq "assets/bootstrap/rootfs.bin" }
[System.IO.Compression.ZipFileExtensions]::ExtractToFile(
    $e, "app\src\main\assets\bootstrap\rootfs.bin", $true)
$zip.Dispose()
```

После этого `Get-FileHash` должен совпасть с таблицей выше, иначе APK был собран
не с этим бандлом (или файл повреждён при передаче).

## Как проверить

1. Размер и sha256 против `manifest.json` (и против таблицы в начале файла):

```
Get-FileHash app\src\main\assets\bootstrap\rootfs.bin -Algorithm SHA256
Get-FileHash app\src\main\assets\bootstrap\proot-aarch64.bin -Algorithm SHA256
Get-Content app\src\main\assets\bootstrap\manifest.json
```

2. `scripts\build-bundle.ps1` пересобирает `manifest.json` из фактических файлов
   и сам падает с кодом `3`, если upstream-артефакт не сошёлся по хешу.
3. Внутри APK размер и sha256 проверяет приложение при первом запуске — тем же
   `manifest.json`. Несовпадение = отказ установки, рабочий образ не трогается.

## Чего в бандле нет

* CDP-скрипты `scripts/inspect-*.mjs` (`inspect-webview.mjs`, `inspect-skin.mjs`,
  `inspect-drawer.mjs`) лежат в исходниках, но **в сборку не попадают** и на
  устройстве не запускаются сами: это ручные пробы GUI, а отладочный CDP в APK
  включается только переменной `DSH_WEBVIEW_DEBUG=1` при сборке (см.
  [docs/BUILD.md](docs/BUILD.md)).
* Подписи release-ключом: поставка подписана локальным debug-ключом. Release-вариант
  теперь **есть**, но собирается только с ключом из окружения
  (`DSH_KEYSTORE`, `DSH_KEYSTORE_PASSWORD`, `DSH_KEY_ALIAS`, `DSH_KEY_PASSWORD`):
  без любой из этих переменных `assembleRelease`/`packageRelease` падают на этапе
  конфигурации, а release-keystore в репозитории нет (`.gitignore` закрывает
  `*.keystore`/`*.jks`). Debug-ключ release не подписывает никогда.
* Лицензионные тексты **есть** в APK: `app/src/main/assets/licenses/` (`NOTICE.md`,
  GPL-2.0, proot COPYING, LGPL-3.0, BSD-3-Clause для libandroid-shmem, MIT для Node
  и pnpm). Лицензии Debian/Node/pnpm/dsh лежат ещё и внутри `rootfs.bin`.