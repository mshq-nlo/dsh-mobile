# Изменения

Формат — «как есть»: одна секция на выпуск, самое важное сверху. Технические
подробности — в `docs/`, точные байты и хэши сборки — в
`app/build/outputs/apk/debug/build-info.json`.

## 1.0.0 — 2026-11-28

Первый публичный выпуск: `dev.mshq.harness`, versionCode 3, собрано под arm64-v8a,
Android 8.0+.

### Скин

* мобильный чат-скин поверх штатного React-клиента: одна колонка сообщений,
  сайдбар уезжает в выдвижной «ящик», плавающая кнопка, полоса статистики;
* светлая тема, согласованная с системными цветами (темы и палитры в
  `res/values`/`res/values-night`), плюс моушен: тап-фидбек, появление новых
  сообщений, анимации кнопок композера;
* полноэкранный просмотр кода и картинок внутри приложения: модуль `viewer` в
  `mobile-chat.js` и `.hx-viewer` в `mobile-chat.css` — блок кода открывается
  с подсветкой и копированием, изображение — с зумом, не уходя во внешний
  браузер;
* мост со страницей переехал с `@JavascriptInterface` на `WebMessagePort`-канал:
  открывается только на доверенном origin, каждый вызов несёт токен текущей
  страницы (ротация на каждую загрузку, constant-time сравнение), allow-list из
  9 методов;
* в debug-сборке включён WebView remote debugging (`chrome://inspect` через
  `adb forward`) — только для отладки, в обычной сборке выключен.

### Sandbox и root

* основной лаунчер — `su -c "exec unshare -m -p -f -- …"` + `chroot`; proot из
  `nativeLibraryDir` остался fallback'ом;
* приватный `/dev` в образе: tmpfs 2 МиБ, `mknod` для `null/zero/full/random/
  urandom/tty`, свои `devpts` и `/dev/shm`, хостовый `/dev` не биндится;
* приватный procfs: при поддержке ядра `unshare -p -f`, иначе `dsh-plan:
  proc-ns=host` и предупреждение;
* приватность монтирований: само-бинд корня образа + `--make-rslave` гостевым
  util-linux (toybox-mount propagation-опций не умеет), статусы `dsh-plan:
  mount-propagation=rslave|already-private|unavailable|failed`;
* маски и привязки внутри образа, read-only — отдельным проходом через гостевой
  `mount --bind -o ro`; пять режимов области видимости (`docs/SCOPES.md`);
* bootstrap: распаковка в `rootfs.tmp` → проверка → атомарная подмена, прежняя
  генерация остаётся как `rootfs.bak-<ts>`; проверка свободного места и хэшей
  образа до распаковки.

### Плагины

* в образ добавлен pnpm 11.28.5 (`/opt/pnpm` + шимы `/usr/local/bin/pnpm`,
  `pnpx`): раньше любая установка плагина падала с `pnpm was not found`
  (код 127);
* `dsh plugin add/remove` ставит плагины в `$DSH_HOME/profiles/<profile>` —
  постоянный каталог вне образа, поэтому плагины переживают обновление
  rootfs; кэш пакетов — `/home/dsh/.local/share/pnpm/store/v11`;
* в `manifest.json` появилось поле `pnpmVersion`, сборка проверяет, что pnpm
  совместим с Node из образа.

### Сборка, тесты, документация

* **186 юнит-тестов** (`testDebugUnitTest`), `lintDebug` — 0 ошибок;
* один источник пинов — `version.properties` (`versionCode`/`versionName`,
  версии dsh/node); `app/build.gradle.kts` и `build.ps1` читают только его;
* `build.ps1` после сборки проверяет размер/`versionCode`/sha256 APK
  (включая `-ExpectSha256`), сверяет `rootfs.bin`/`proot-aarch64.bin` с
  `manifest.json` и пишет `build-info.json`; релизный keystore берётся только
  из переменных окружения, debug-ключ release не подписывает;
* CI-гейт `.github/workflows/build.yml`: `lintDebug testDebugUnitTest` +
  `assembleDebug`, когда образ доступен, и сверка хэшей с `manifest.json`;
* лицензионная атрибуция в APK (`assets/licenses/NOTICE.md` + тексты GPL-2.0,
  LGPL-3.0, BSD-3-Clause, MIT для Node и pnpm), `LICENSE` (MIT), `SECURITY.md`,
  `docs/GITHUB-PUBLISH.md`;
* идентичность приведена к одному имени: namespace и applicationId —
  `dev.mshq.harness`, Kotlin-пакеты `dev.mshq.harness.*`.

### Известные ограничения 1.0.0

* проверено на одном устройстве (NX769J, Android 16, KernelSU, arm64); другие
  прошивки и Android 8–15 не проверялись;
* запуск без root не проверялся: на проверенном ядре proot не может `execve`
  внутри образа;
* APK подписан debug-ключом; release-подпись настраивается, но в поставке не
  используется;
* в Google Play приложение не публикуется.