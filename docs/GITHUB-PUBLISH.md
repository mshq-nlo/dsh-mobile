# Публикация на GitHub

Чек-лист для выкладки `dsh-mobile` версии 1.0.0 в публичный репозиторий
`mshq/dsh-mobile`. Ничего автоматического здесь нет: команды выполняются руками,
по шагам, с проверкой после каждого.

## 1. Что попадает в git, а что нет

**В репозиторий:** исходники `app/src/main/{java,res,jniLibs}`, скин
(`assets/skin`), `assets/bootstrap/manifest.json`, `assets/licenses`,
`scripts/`, gradle-обёртка (`gradlew`, `gradlew.bat`, `gradle/wrapper/`),
`build.ps1`, `build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`,
`version.properties`, `.github/workflows/build.yml`, `docs/`, `README.md`,
`README-ASSETS.md`, `LICENSE`, `CHANGELOG.md`, `SECURITY.md`.

**В git не попадает** (и это закреплено `.gitignore`):

| Что | Почему | Куда девать |
|---|---|---|
| `app/src/main/assets/bootstrap/rootfs.bin` (138 МиБ) | генерируется `scripts/build-bundle.ps1`, git не для бинарей | release asset |
| `app/src/main/assets/bootstrap/proot-aarch64.bin` | то же (маленький, но генерируемый) | release asset |
| `*.apk`, `build/`, `app/build/`, `.gradle/`, `.kotlin/`, `build-cache/`, `build-logs/`, `*.log` | артефакты сборки | никуда, только релиз |
| `build-info.json` | генерируется `build.ps1` рядом с APK | приложить к релизу отдельным файлом |
| `local.properties` | машинно-зависимый путь к Android SDK | никогда |
| `*.jks`, `*.keystore`, `*.p12`, `*.pem`, `*.key`, `keystore.properties` | ключи подписи | только вне репозитория |
| `.dsh/` | состояние агента/ключи | никогда |

> **Внимание, известное расхождение.** `proot-aarch64.bin` уже отслеживается git
> (`git ls-files` его показывает), поэтому шаблон в `.gitignore` на него не
> действует: ignore не отменяет отслеживание. Чтобы убрать файл из истории
> будущих коммитов, нужно один раз выполнить `git rm --cached
> app/src/main/assets/bootstrap/proot-aarch64.bin` и закоммитить это — решение за
> владельцем репозитория, здесь ничего не удаляется. Пока файл в git, свежий клон
> получает proot, но не образ, и `build.ps1` всё равно откажется собирать APK без
> `rootfs.bin`.

`README-ASSETS.md` объясняет, как получить оба файла (собрать скриптом или
достать из APK) и как проверить их по `manifest.json`.

## 2. Предполётная проверка

Выполнить в корне проекта до первого `git add`:

```powershell
# 1. Идентичность: в рабочем дереве не должно остаться старого имени автора
#    (прежний префикс пакета / прежнее имя правообладателя). Подставьте его сами:
$old = "<старое-имя>"
Get-ChildItem -Recurse -File -Force |
    Where-Object { $_.FullName -notmatch '\\\.git\\|\\build-cache\\|\\app\\build\\' } |
    Select-String -Pattern $old -SimpleMatch -ErrorAction SilentlyContinue

# 2. Секреты и ключи в рабочем дереве
Get-ChildItem -Recurse -Force -Include *.jks,*.keystore,*.p12,*.pem,*.key,keystore.properties |
    Where-Object { $_.FullName -notmatch '\\\.git\\|\\build\\|\\\.gradle\\' }

# 3. Большие файлы (в git не должно быть ничего тяжелее пары мегабайт)
git ls-files | ForEach-Object { Get-Item $_ -ErrorAction SilentlyContinue } |
    Where-Object { $_.Length -gt 2MB } | Select-Object FullName, Length

# 4. Что реально уйдёт в коммит
git add -A --dry-run
git status --porcelain
```

> **История коммитов.** В рабочем дереве старого имени нет, но в истории
> коммитов оно встречается (`git log -S"<старое-имя>"`). Публичный push отдаёт
> историю целиком, поэтому если старое имя не должно быть видно, историю надо
> переписать (`git filter-repo`) или начать публикацию с одного чистого коммита
> (`git checkout --orphan`). Это решение владельца; в этом чек-листе история не
> переписывается.

Ожидаемо: `libproot.so` (259 КБ) — самый крупный файл; никаких `.apk`, `.bin`
(кроме, возможно, `proot-aarch64.bin`, см. выше), логов и `local.properties`.

Переменные окружения подписи (`DSH_KEYSTORE`, `DSH_KEY_ALIAS`,
`DSH_KEYSTORE_PASSWORD`, `DSH_KEY_PASSWORD`) в файлы не пишутся и в репозиторий
не попадают. Проверить, что в дереве нет случайно закоммиченного keystore:
`git grep -l "PRIVATE KEY"` должен быть пустым.

## 3. Первый коммит и тег

```powershell
cd <путь к dsh-mobile>

# Если репозиторий ещё не инициализирован (сейчас он уже под git — шаг пропустить)
git init -b main

git add -A
git status --porcelain          # глазами: ничего лишнего
git commit -m "dsh-mobile 1.0.0"

# Тег строго после зелёной сборки и проверки APK на телефоне
git tag -a v1.0.0 -m "dsh-mobile 1.0.0"
```

`version.properties` на момент тега: `versionCode=3`, `versionName=1.0.0`.
Каждый следующий выпуск — `versionCode + 1` и новый тег (`v1.0.1`, …); Android
не установит обновление с меньшим или равным `versionCode`.

## 4. Публикация

```powershell
git remote add origin https://github.com/mshq/dsh-mobile.git
git push -u origin main
git push --tags
```

Если репозиторий на GitHub ещё не создан — создать пустой (без README и
`.gitignore`, они уже есть в проекте), затем пушить. При первом push GitHub
попросит токен или настроенный SSH-ключ; пароль от аккаунта не подходит.

## 5. GitHub Release

Тег `v1.0.0` → Releases → Draft a new release → выбрать тег. Приложить файлами:

* `app-debug.apk` — собранный из этого тега (`build.ps1 -Task clean assembleDebug`);
* `rootfs.bin`, `proot-aarch64.bin` — ровно те, что проверены `manifest.json`
  этого тега;
* `build-info.json` — из `app/build/outputs/apk/debug/` (в git его нет, но к
  релизу он относится: там байты, sha256, версии тулчейна и пины рантайма).

В описании релиза указать: `sha256` APK (из `build-info.json`), что APK подписан
debug-ключом, что нужен arm64 + Android 8+, и что установка — только вручную
(`adb install -r`). Текст можно взять из `CHANGELOG.md`.

Проверка скачанных ассетов у пользователя:

```powershell
Get-FileHash .\rootfs.bin -Algorithm SHA256        # сверить с manifest.json
Get-FileHash .\app-debug.apk -Algorithm SHA256     # сверить с build-info.json
```

## 6. CI

`.github/workflows/build.yml` — один job на `windows-latest`:

* проверяет, что `version.properties` согласован с `manifest.json`
  (`versionCode`/`versionName`/`dshVersion`/`nodeVersion`);
* сверяет `rootfs.bin`/`proot-aarch64.bin` с `manifest.json` по размеру и sha256
  **если они есть в checkout**; отсутствие `rootfs.bin` — не ошибка, а пропуск
  сборки APK (в git образа нет);
* запускает `lintDebug testDebugUnitTest` и, при наличии образа,
  `assembleDebug`;
* загружает отчёты lint/тестов и `build-info.json` артефактами.

После первого push job запустится на `windows-latest` и должен быть зелёным на
шагах lint/тестов. Сборка APK в CI останется пропущенной, пока образ не
подкладывается (например, из release assets отдельным шагом) — это ожидаемо и
описано в шапке workflow. Если добавляете шаг скачивания образа, обновите пути:
`app/src/main/assets/bootstrap/rootfs.bin` и `proot-aarch64.bin`.

## 7. После публикации

* проверить, что в репозитории не появилось `local.properties`, `build-info.json`,
  `*.apk`, `build-logs/` (`git ls-files | Select-String "local.properties|build-info|\.apk$"`);
* в `README.md` заменить относительные ссылки на абсолютные, если они понадобятся
  для GitHub-страницы релиза (сейчас все ссылки относительные и работают);
* `SECURITY.md` включает приватный канал GitHub Security Advisories — он
  появляется автоматически после первого push в публичный репозиторий;
* при смене владельца/имени репозитория обновить `git remote` и ссылки в
  `README.md` (сейчас — `mshq/dsh-mobile`).