# Ассеты сборки

Полное описание бандла (`rootfs.bin`, `proot-aarch64.bin`, `manifest.json`),
контрольные суммы, способы пересобрать и проверить — в
[../README-ASSETS.md](../README-ASSETS.md).

Коротко: без этих трёх файлов в `app/src/main/assets/bootstrap/` APK не
пересобрать; `rootfs.bin` в передачу исходника не входит и собирается
`scripts/build-bundle.ps1` (или достаётся из готового APK — он лежит там без
сжатия).