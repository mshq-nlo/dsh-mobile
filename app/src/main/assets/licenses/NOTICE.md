# Сторонние компоненты и лицензии

Приложение распространяет внутри APK готовые бинарные сборки. Ниже — что именно лежит
внутри, под какой лицензией и где взять исходники. Тексты лицензий, которые мы обязаны
приложить, лежат в этом же каталоге; тексты пакетов Debian — внутри образа
(`/usr/share/doc/<пакет>/copyright`).

| Компонент | Что это | Версия / файл | Лицензия | Исходники |
|---|---|---|---|---|
| PRoot | userspace `chroot` через ptrace, не-root режим | `bootstrap/proot-aarch64.bin` (135 389 Б, sha256 `51bb404d…7cf76ee1`) | GPL-2.0-or-later — `proot-COPYING.txt`, `GPL-2.0.txt` | https://github.com/termux/proot |
| libandroid-shmem | разделяемая память для proot под bionic | `proot/lib/libandroid-shmem.so` | BSD-3-Clause — `BSD-3-Clause-libandroid-shmem.txt` | https://github.com/termux/libandroid-shmem |
| talloc (Samba) | аллокатор, нужен proot | `proot/lib/libtalloc.so.2` | LGPL-3.0-or-later — `LGPL-3.0.txt` | https://github.com/samba-team/samba (lib/talloc) |
| Node.js | рантайм харнесса | 24.21.0 | MIT + лицензии встроенных библиотек — `MIT-nodejs.txt` | https://github.com/nodejs/node |
| pnpm | пакетный менеджер внутри образа: через него `dsh plugin add/remove` ставит плагины | 11.28.5, `/opt/pnpm` внутри `rootfs.bin` (исходный npm-тарбол 5 736 887 Б, sha256 `1ef4e447…dbf8ee`) | MIT — `MIT-pnpm.txt` | https://github.com/pnpm/pnpm |
| Debian GNU/Linux 12.15 (bookworm) | userland образа | `bootstrap/rootfs.bin` (144 813 842 Б, sha256 `1687c661…c79f71`) | каждый пакет под своей лицензией (GPL/LGPL/MIT/BSD/Apache/…), полные тексты внутри образа | https://www.debian.org/ + `deb-src` для каждого пакета |
| DeepSeek Harness `@deepseek-ai/dsh` | сам агент | 0.2.1-rc.5 | лицензия правообладателя DSH | — |

## Что это значит на практике

1. **Debian-пакеты.** Образ собран из неизменённых пакетов Debian 12.15: они
   распространяются как есть, исходники любого пакета доступны по стандартным каналам
   Debian (`apt-get source <пакет>`) и на https://sources.debian.org/. Полный текст
   лицензии каждого пакета лежит в образе, в `/usr/share/doc/<пакет>/copyright`;
   посмотреть его можно из приложения: тот же file-доступ, что и у харнесса.
2. **PRoot (GPL-2.0).** Мы распространяем неизменённый бинарник Termux-сборки; его
   исходники — по ссылке выше и приложены текстом лицензии. Сам бинарник запускается
   отдельным процессом и с кодом приложения не линкуется, но GPL-2 всё равно требует
   отдать текст лицензии и указать источник — это и сделано.
3. **Node.js (MIT).** Приложен `MIT-nodejs.txt`, включая лицензии встроенных в Node
   библиотек (тот файл, что поставляется вместе с Node).
4. **Тексты в APK.** Каталог `assets/licenses/` попадает в APK целиком; сборка не
   выкидывает `.txt` (см. `packaging.resources.excludes` в `app/build.gradle.kts` —
   исключаются только метаданные Kotlin и AL2/LGPL2.1 из Maven-зависимостей).

Если какой-то из файлов выше отсутствует в конкретной сборке — это дефект сборки, а не
«так и задумано»: пересоберите APK через `build.ps1` (он проверяет наличие ассетов) и
сверьте `assets/licenses/` с этой таблицей.