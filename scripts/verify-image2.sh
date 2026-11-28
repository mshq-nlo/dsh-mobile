#!/usr/bin/env bash
A=/mnt/c/dsh-build/mobile/app/src/main/assets/bootstrap/rootfs.tar.gz
tar -tzvf "$A" 2>/dev/null > /tmp/img-list.txt
echo "total lines: $(wc -l < /tmp/img-list.txt)"
for pat in 'usr/bin/sh' 'ld-linux' 'usr/bin/dash' 'usr/bin/bash' 'usr/bin/env' 'usr/lib/aarch64-linux-gnu/libstdc' 'usr/lib/aarch64-linux-gnu/libgcc_s' 'etc/os-release' 'opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js'; do
  echo "--- $pat"
  grep -F "$pat" /tmp/img-list.txt | head -4
done
echo '--- top-level entries'
awk '{print $NF}' /tmp/img-list.txt | grep -E '^\./[^/]+$' | head -30