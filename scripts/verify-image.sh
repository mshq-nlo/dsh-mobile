#!/usr/bin/env bash
set -euo pipefail
A=/mnt/c/dsh-build/mobile/app/src/main/assets/bootstrap/rootfs.tar.gz
echo '--- entry types (first char of mode field)'
tar -tzvf "$A" 2>/dev/null | awk '{print substr($1,1,1)}' | sort | uniq -c
echo '--- top-level symlinks'
tar -tzvf "$A" 2>/dev/null | grep -E '^(l|h)' | head -12
echo '--- usr/bin/sh + ld-linux'
tar -tzvf "$A" 2>/dev/null | grep -E 'usr/bin/sh|ld-linux-aarch64\.so\.1' | head -6
echo '--- '/bin' handled'
tar -tzvf "$A" 2>/dev/null | grep -E '(^| )\./bin( |$)' | head -4
echo '--- bash + coreutils present'
tar -tzvf "$A" 2>/dev/null | grep -E '\./usr/bin/(bash|tar|ls|sh)$' | head -6
echo '--- trailing zero blocks check (last 1024 bytes must be zeros)'
python3 - "$A" <<'PY'
import gzip, sys
# stream to the end, remember last 1024 bytes of the *tar* stream
tail = b''
n = 0
with gzip.open(sys.argv[1], 'rb') as f:
    while True:
        b = f.read(1 << 20)
        if not b:
            break
        n += len(b)
        tail = (tail + b)[-1024:]
print('tar stream bytes:', n)
print('tail all zero  :', tail == b'\0' * 1024)
PY