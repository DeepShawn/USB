"""Run from images.sh in its private directory of synthetic, regular files."""
import hashlib
from pathlib import Path
import struct
import subprocess
import sys
import tempfile

from FATtools import Volume


def set_length(image, name, valid, checksum=True):
    """Change one short-named fixture entry in the first root directory sector."""
    with image.open("r+b") as disk:
        boot = disk.read(512)
        heap, _, root = struct.unpack_from("<III", boot, 88)
        at = (heap + (root - 2) * (1 << boot[109])) * (1 << boot[108])
        disk.seek(at)
        data = bytearray(disk.read(1 << boot[108]))
        start, = (i for i in range(0, len(data), 32) if data[i] == 0x85
                  and data[i + 66:i + 66 + 2 * data[i + 35]] == name.encode("utf-16-le"))
        end = start + (1 + data[start + 1]) * 32
        struct.pack_into("<Q", data, start + 40, valid)
        if checksum:
            total = 0
            for i, b in enumerate(data[start:end]):
                if i not in (2, 3):
                    total = (((total >> 1) | (total << 15)) + b) & 65535
            struct.pack_into("<H", data, start + 2, total)
        disk.seek(at)
        disk.write(data)


def inspect(image, path, expected, success=True):
    run = subprocess.run([sys.argv[1], image, "512", path], text=True,
                         stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if (run.returncode == 0) != success or expected not in run.stdout:
        raise RuntimeError(f"{image.name} {path}: expected {expected}, got {run.stdout}")
    print(f"{image.name} {path} OK ({expected})")


def digest(image):
    sha = hashlib.sha256()
    with image.open("rb") as disk:
        for chunk in iter(lambda: disk.read(1 << 20), b""):
            sha.update(chunk)
    return sha.digest()


def exercise(image):
    # Write nonzero bytes to disk even in the tail. Cross both the 32 KiB JNI
    # buffer and the 1 MiB transfer boundary, then read a wholly uninitialized range.
    with image.open("xb") as disk:
        disk.truncate(96 << 20)
    subprocess.run(["mkfs.exfat", image], check=True)
    size = (2 << 20) + 55
    valid = (1 << 20) + 123
    volume = Volume.vopen(str(image), "r+b")
    volume.mkdir("folder")
    for name, data in (("partial.bin", b"\xa5" * size), ("zero.bin", b"\x66" * 4097), ("普通.txt", b"ok")):
        f = volume.create(name)
        f.write(bytearray(data))
        f.close()
    Volume.vclose(volume)
    set_length(image, "partial.bin", valid)
    set_length(image, "zero.bin", 0)
    subprocess.run(["fsck.exfat", "-n", image], check=True)
    before = digest(image)
    inspect(image, "/", f"{size}\tpartial.bin")
    inspect(image, "/partial.bin", hashlib.sha256(b"\xa5" * valid + bytes(size - valid)).hexdigest())
    inspect(image, "/zero.bin", hashlib.sha256(bytes(4097)).hexdigest())
    inspect(image, "/普通.txt", hashlib.sha256(b"ok").hexdigest())
    if digest(image) != before:
        raise RuntimeError("read changed exFAT image")

    # Corruption must still fail, even when the entry set checksum is correct.
    error = "FatFs: invalid directory entry or chain"
    set_length(image, "partial.bin", valid - 1, checksum=False)
    inspect(image, "/", error, success=False)
    for value in (size + 1, (1 << 32) + valid):
        set_length(image, "partial.bin", value)
        inspect(image, "/", error, success=False)
    set_length(image, "partial.bin", valid)
    inspect(image, "/", f"{size}\tpartial.bin")
    set_length(image, "folder", 0)
    inspect(image, "/", error, success=False)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as folder:
        exercise(Path(folder) / "partial.img")
