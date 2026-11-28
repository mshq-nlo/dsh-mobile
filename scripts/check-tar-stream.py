#!/usr/bin/env python3
"""Check the appended-tar trick did not leave interior end-of-archive markers."""
import gzip
import sys

path = "/mnt/c/dsh-build/mobile/app/src/main/assets/bootstrap/rootfs.bin"
total = 0
tail = b""
# scan the raw tar stream for 1024-byte runs of zeros and remember their offsets
run = 0
run_start = None
interior = []
EOF = b"\0" * 512

with gzip.open(path, "rb") as f:
    while True:
        chunk = f.read(1 << 20)
        if not chunk:
            break
        for i in range(0, len(chunk), 512):
            block = chunk[i:i + 512]
            if len(block) < 512:
                block = block + b"\0" * (512 - len(block))
            if block == EOF:
                if run == 0:
                    run_start = total + i
                run += 1
            else:
                if run >= 2:
                    interior.append((run_start, run))
                run = 0
        total += len(chunk)
        tail = (tail + chunk)[-2048:]

if run >= 2:
    interior.append((run_start, run))

print("tar stream bytes:", total)
print("blocks:", total // 512)
print("interior zero-block runs of >=2 blocks:", len(interior))
for off, n in interior[:10]:
    print("   offset", off, "blocks", n)
print("trailing 1024 bytes all zero:", tail[-1024:] == b"\0" * 1024)
print("last block zero:", tail[-512:] == b"\0" * 512)