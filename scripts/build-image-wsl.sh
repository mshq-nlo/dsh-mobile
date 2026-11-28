#!/usr/bin/env bash
# Assemble the self-contained Debian arm64 image for the Android app.
#
# Runs inside WSL (GNU tar), NOT on Windows: the Windows bsdtar drops the
# usrmerge symlinks (/bin -> usr/bin, /lib -> usr/lib, /sbin -> usr/sbin),
# which would leave a rootfs where the glibc loader cannot be found.
#
# Inputs (already downloaded + hash-verified on the Windows side):
#   build-cache/debian-bookworm-slim-arm64.tar.gz
#   build-cache/node-v24.21.0-linux-arm64.tar.xz
#   build-cache/dsh-tree/node_modules          (npm install --os=linux --cpu=arm64)
#
# Output:
#   app/src/main/assets/bootstrap/rootfs.tar.gz
set -euo pipefail

WIN=/mnt/c/dsh-build/mobile
CACHE="$WIN/build-cache"
OUT="$WIN/app/src/main/assets/bootstrap/rootfs.tar.gz"
IMG=/tmp/dsh-img
WORK=/tmp/dsh-work

log() { printf '[image] %s\n' "$*"; }

rm -rf "$IMG" "$WORK"
mkdir -p "$IMG" "$WORK"

log "extracting Debian rootfs"
tar -xzf "$CACHE/debian-bookworm-slim-arm64.tar.gz" -C "$IMG"

log "extracting node arm64"
tar -xJf "$CACHE/node-v24.21.0-linux-arm64.tar.xz" -C "$WORK"
mkdir -p "$IMG/usr/local"
rm -rf "$IMG/usr/local/node"
mv "$WORK/node-v24.21.0-linux-arm64" "$IMG/usr/local/node"

log "copying dsh tree"
rm -rf "$IMG/opt/dsh"
mkdir -p "$IMG/opt/dsh"
( cd "$CACHE/dsh-tree" && tar -cf - node_modules ) | ( cd "$IMG/opt/dsh" && tar -xf - )

log "runtime dirs + resolver"
mkdir -p "$IMG/dev" "$IMG/proc" "$IMG/sys" "$IMG/run" "$IMG/tmp" "$IMG/home/harness" "$IMG/root"
chmod 1777 "$IMG/tmp"
printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\nnameserver 9.9.9.9\n' > "$IMG/etc/resolv.conf"
chmod 0644 "$IMG/etc/resolv.conf"
: > "$IMG/etc/hostname"
printf '127.0.0.1 localhost\n::1 localhost\n' > "$IMG/etc/hosts"

log "verifying sanity"
for p in etc/os-release bin/sh usr/bin/sh lib/ld-linux-aarch64.so.1 \
         usr/local/node/bin/node opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js \
         usr/bin/bash usr/bin/tar; do
  if [ -e "$IMG/$p" ]; then
    log "  ok   $p"
  else
    log "  MISS $p"
  fi
done
log "symlinks in tree: $(find "$IMG" -type l | wc -l)"
log "node_modules size: $(du -sh "$IMG/opt/dsh/node_modules" | cut -f1)"
log "image size:        $(du -sh "$IMG" | cut -f1)"

log "creating rootfs.tar.gz"
tar --numeric-owner --owner=0 --group=0 -czf /tmp/rootfs.tar.gz -C "$IMG" .

log "copying to assets"
mkdir -p "$(dirname "$OUT")"
cp /tmp/rootfs.tar.gz "$OUT"

BYTES=$(stat -c%s "$OUT")
SHA=$(sha256sum "$OUT" | cut -d' ' -f1)
ENTRIES=$(tar -tzf "$OUT" | wc -l)
LINKS=$(tar -tzvf "$OUT" | grep -c ' -> ' || true)
log "rootfs.tar.gz bytes=$BYTES sha256=$SHA entries=$ENTRIES symlinks=$LINKS"

log "key paths inside the archive:"
tar -tzf "$OUT" | grep -E '(^|/)(etc/os-release|bin/sh|lib/ld-linux-aarch64\.so\.1|usr/local/node/bin/node|opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin\.js)$' | sed 's/^/  /'

printf '{"rootfs":{"bytes":%s,"sha256":"%s","entries":%s,"symlinks":%s}}\n' \
  "$BYTES" "$SHA" "$ENTRIES" "$LINKS" > "$CACHE/rootfs-asset-stamp.json"
cat "$CACHE/rootfs-asset-stamp.json"
log done