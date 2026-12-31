"""Read SDK markers in a 4.4 PCK without loading the project or executing scripts.

Usage: python3 tools/audit_godot_sdk.py pack.pck [other.pck ...]
A marker is evidence for migration planning only. It never grants capabilities.
"""
import argparse
import hashlib
import json
import mmap
from pathlib import Path
import struct


def read_sdk(pack):
    if len(pack) < 100 or pack[:4] != b'GDPC' or struct.unpack_from('<I', pack, 4)[0] != 2:
        raise ValueError('unsupported pack format')
    flags, base = struct.unpack_from('<IQ', pack, 20)
    count, = struct.unpack_from('<I', pack, 96)
    if flags & 1 or count > 50000 or base > len(pack):
        raise ValueError('unsupported directory')
    cursor = 100
    sdk = None
    for _ in range(count):
        if cursor + 4 > base:
            raise ValueError('truncated directory')
        n, = struct.unpack_from('<I', pack, cursor)
        cursor += 4
        if n > 4096 or cursor + n + 36 > base:
            raise ValueError('invalid entry')
        name = pack[cursor:cursor + n].rstrip(b'\0').removeprefix(b'res://')
        cursor += n
        offset, size, entry_flags = struct.unpack_from('<QQ16xI', pack, cursor)
        cursor += 36
        if name not in (b'phub.gd', b'phub.gdc'):
            continue
        start = base + offset
        if sdk is not None or entry_flags or size > 1048576 or start + size > len(pack):
            raise ValueError('ambiguous or invalid SDK')
        sdk = pack[start:start + size]
    return sdk


def tokens(sdk):
    if not sdk.startswith(b'GDSC'):
        return sdk
    if len(sdk) < 12:
        raise ValueError('truncated GDScript')
    size, = struct.unpack_from('<I', sdk, 8)
    if not size:
        return sdk[12:]
    if size > 4194304:
        raise ValueError('script too large')
    # Godot's compressed token stream uses Zstandard. Bound the output before
    # decoding, including when a malformed stream lies about the output size.
    import ctypes as c
    from ctypes.util import find_library
    lib = find_library('zstd')
    if not lib:
        raise ValueError('libzstd required to inspect compressed GDScript')
    decompress = c.CDLL(lib).ZSTD_decompress
    decompress.argtypes = [c.c_void_p, c.c_size_t, c.c_void_p, c.c_size_t]
    decompress.restype = c.c_size_t
    result = c.create_string_buffer(size)
    if decompress(result, size, sdk[12:], len(sdk) - 12) != size:
        raise ValueError('invalid token stream')
    return result.raw


def inspect_pack(pack):
    sdk = read_sdk(pack)
    if not sdk:
        return {'sdk': 'unknown'}
    stream = tokens(sdk)
    return {
        'sdk': hashlib.sha256(sdk).hexdigest(),
        'direct': all(marker in stream for marker in (b'PhubRig', b'PHUB_AGENT ', b'PHUB_PUBLISH ')),
        'task': b'PHUB_RIG ' in stream,
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk-sha256', help='require the compiled SDK digest from a trusted reference export')
    parser.add_argument('--require-direct', action='store_true',
                        help='fail if any SDK lacks the Android game or task channel')
    parser.add_argument('packs', nargs='+', type=Path)
    args = parser.parse_args(argv)
    failed = False
    for path in args.packs:
        try:
            with path.open('rb') as file, mmap.mmap(file.fileno(), 0, access=mmap.ACCESS_READ) as pack:
                info = inspect_pack(pack)
            if args.sdk_sha256 is not None:
                info['match'] = info.get('sdk') not in (None, 'unknown') and info['sdk'] == args.sdk_sha256
                if not info['match']:
                    failed = True
            if args.require_direct and not (info.get('direct') and info.get('task')):
                failed = True
        except (OSError, ValueError) as exc:
            failed = True
            info = {'error': str(exc)}
        print(json.dumps(dict(pack=str(path), **info)))
    return int(failed)


if __name__ == '__main__':
    raise SystemExit(main())
