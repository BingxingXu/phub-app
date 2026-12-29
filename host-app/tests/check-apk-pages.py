"""Check 64-bit Android ELF segments and direct-from-APK loading offsets."""
import argparse
import struct
from zipfile import ZIP_STORED, ZipFile

PAGE = 16384


def check_library(apk, entry):
    if entry.compress_type == ZIP_STORED:
        # The local ZIP extra field can differ from the central directory.
        apk.fp.seek(entry.header_offset + 26)
        name_size, extra_size = struct.unpack("<HH", apk.fp.read(4))
        if (entry.header_offset + 30 + name_size + extra_size) % PAGE:
            yield "unaligned APK offset"

    with apk.open(entry) as lib:
        yield from check_elf(lib)


def check_elf(lib):
    header = lib.read(64)
    if len(header) != 64 or header[:6] != b"\x7fELF\x02\x01":
        yield "expected little-endian ELF64"
        return
    offset, = struct.unpack_from("<Q", header, 32)
    size, count = struct.unpack_from("<HH", header, 54)
    lib.seek(offset)
    loads = 0
    for _ in range(count):
        entry = lib.read(size)
        if len(entry) != 56:
            yield "invalid ELF64 program header"
            return
        kind, _, file_offset, address, _, _, _, alignment = struct.unpack("<II6Q", entry)
        if kind != 1:  # PT_LOAD
            continue
        loads += 1
        if alignment < PAGE or (file_offset - address) % PAGE:
            yield "unaligned PT_LOAD segment"
            return
    if not loads:
        yield "missing PT_LOAD segments"


def check(path):
    with ZipFile(path) as apk:
        libs = [item for item in apk.infolist() if item.filename.endswith(".so")
                and item.filename.startswith(("lib/arm64-v8a/", "lib/x86_64/"))]
        errors = [f"{item.filename}: {error}" for item in libs for error in check_library(apk, item)]
        if errors:
            raise SystemExit(f"{path} failed 16 KiB checks\n" + "\n".join(errors))
        if libs:
            print(f"{path}: {len(libs)} libraries passed 16 KiB checks")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--elf", action="store_true", help="check unpacked shared libraries instead of APKs")
    parser.add_argument("paths", nargs="+")
    args = parser.parse_args()
    for path in args.paths:
        if args.elf:
            with open(path, "rb") as lib:
                for error in check_elf(lib):
                    raise SystemExit(f"{path} failed 16 KiB checks: {error}")
            print(f"{path}: passed 16 KiB checks")
        else:
            check(path)
