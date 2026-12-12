#!/usr/bin/env bash
# Only create and inspect regular files inside this run's private temporary directory.
set -euo pipefail
cd "$(dirname "$0")/../.."
cmake -S drivers/fat -B drivers/fat/build -G Ninja
cmake --build drivers/fat/build
./gradlew :tools:disk-image:installDist
cli="$PWD/tools/disk-image/build/install/disk-image/bin/disk-image"
export JAVA_OPTS="-Xcheck:jni -Djava.library.path=$PWD/drivers/fat/build"
dir="$(mktemp -d)"
trap 'rm -rf -- "$dir"' EXIT
cd "$dir"
truncate -s 96M fat.img
mkfs.fat --invariant -F 32 -n TEST fat.img
truncate -s 96M exfat.img
mkfs.exfat -L TEST exfat.img
python3 - <<'PY'
from pathlib import Path
from FATtools import Volume
data = bytearray(range(256)) * 10001
Path("original").write_bytes(data)
volume = Volume.vopen("exfat.img", "r+b")
handle = volume.mkdir("资料").create("只读 校验.bin")
handle.write(data)
handle.close()
Volume.vclose(volume)
PY
mmd -i fat.img ::/资料
mcopy -i fat.img original '::/资料/只读 校验.bin'
fsck.fat -n fat.img
fsck.exfat -n exfat.img
sha256sum fat.img exfat.img > before
expected="$(sha256sum original | cut -d ' ' -f1)"
for image in fat.img exfat.img; do
    "$cli" "$image" 512 /资料 | grep '只读 校验.bin'
    "$cli" "$image" 512 '/资料/只读 校验.bin' | grep "$expected"
done
sha256sum -c before
# Damage only the disposable copies, leaving a recognizable signature.
printf '\001' | dd of=exfat.img bs=1 seek=120 conv=notrunc status=none
if "$cli" exfat.img 512 / > failed.log 2>&1; then exit 1; fi
grep 'exFAT 引导区校验失败' failed.log
truncate -s 128M table.img
printf 'label: gpt\nstart=2048,size=196608,type=L\n' | sfdisk table.img
dd if=fat.img of=table.img bs=1M seek=1 conv=notrunc status=none
"$cli" table.img 512 / | grep '资料'
"$cli" table.img | grep 'GPT'

# Cross-check files stored as resident data, extents and direct/indirect blocks.
printf 'USB test\n' > small.txt
for kind in ntfs ext2 ext3 ext4; do
    image="$kind.img"
    truncate -s 64M "$image"
    if [[ $kind = ntfs ]]; then
        mkfs.ntfs -FQ "$image"
        ntfscp "$image" small.txt /small.txt
        ntfscp "$image" original /large.bin
        ntfscat "$image" /large.bin | cmp original -
    else
        "mkfs.$kind" -q -F "$image"
        debugfs -w -R 'write small.txt small.txt' "$image"
        debugfs -w -R 'write original large.bin' "$image"
        debugfs -R 'cat /large.bin' "$image" | cmp original -
    fi
    sha256sum "$image" > before
    "$cli" "$image" 512 /small.txt | grep "$(sha256sum small.txt | cut -d ' ' -f1)"
    "$cli" "$image" 512 /large.bin | grep "$expected"
    sha256sum -c before
done

# Set the Ext needs-recovery bit. Never replay the journal or silently try a fallback.
printf '\006' | dd of=ext3.img bs=1 seek=1120 conv=notrunc status=none
if "$cli" ext3.img 512 / > failed.log 2>&1; then exit 1; fi
grep 'Ext 卷需恢复或检查' failed.log

# A sparse backing file keeps the physical fixture small. Read the complete >4 GiB stream.
truncate -s 5G large.img
mkfs.exfat large.img
python3 - <<'PY'
from FATtools import Volume
v = Volume.vopen("large.img", "r+b")
f = v.create("large.bin")
f.seek((1 << 32) - 3)
f.write(bytearray(b"testing64"))
f.close()
Volume.vclose(v)
PY
fsck.exfat -n large.img
JAVA_OPTS="$JAVA_OPTS -Xmx128m" "$cli" large.img 512 /large.bin |
    grep eb3cacf558f165d2bd8b262299f7e6a1008cbd9c4e01b93e45cdc15daab9fb49

# A valid directory checksum must not make uninitialized exFAT bytes readable.
python3 - <<'PY'
import struct
with open("large.img", "r+b") as disk:
    boot = disk.read(512)
    heap, _, root = struct.unpack_from("<III", boot, 88)
    at = (heap + (root - 2) * (1 << boot[109])) * (1 << boot[108])
    disk.seek(at)
    data = bytearray(disk.read(4096))
    start = next(i for i in range(0, len(data), 32) if data[i] == 0x85)
    end = start + (1 + data[start + 1]) * 32
    struct.pack_into("<Q", data, start + 40, 0)
    total = 0
    for i, b in enumerate(data[start:end]):
        if i not in (2, 3):
            total = (((total >> 1) | (total << 15)) + b) & 65535
    struct.pack_into("<H", data, start + 2, total)
    disk.seek(at)
    disk.write(data)
PY
if "$cli" large.img 512 / > failed.log 2>&1; then exit 1; fi
grep 'FatFs: directory read failed' failed.log
