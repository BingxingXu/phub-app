"""Check a Windows Godot extension without loading or executing the DLL."""
import configparser
from pathlib import Path
import struct
import sys


def verify(descriptor: Path, library: Path):
    config = configparser.ConfigParser(interpolation=None)
    config.optionxform = str
    config.read_string(descriptor.read_text(encoding='utf-8'))
    if (config.get('configuration', 'entry_symbol') != '"phub_godot_init"' or
            config.get('libraries', 'windows.x86_64') != '"phub_rig_runtime.dll"'):
        raise ValueError("Unexpected Windows GDExtension binding")

    data = library.read_bytes()
    offset, = struct.unpack_from('<I', data, 0x3c)
    signature, machine, count, _, _, _, size, flags = struct.unpack_from('<4sHHIIIHH', data, offset)
    header = offset + 24
    if (data[:2] != b'MZ' or signature != b'PE\0\0' or machine != 0x8664 or not flags & 0x2000 or
            size < 120 or struct.unpack_from('<H', data, header)[0] != 0x20b):
        raise ValueError("Expected x86_64 Windows DLL")
    sections = [struct.unpack_from('<IIII', data, header + size + i * 40 + 8) for i in range(count)]

    def raw(rva):
        for _, start, length, position in sections:
            if start <= rva < start + length:
                return position + rva - start
        raise ValueError("Invalid DLL export address")

    table, length = struct.unpack_from('<II', data, header + 112)
    functions, names, addresses, pointers, ordinals = struct.unpack_from('<IIIII', data, raw(table) + 20)
    expected = b'phub_godot_init\0'
    names_start = raw(pointers)
    for i in range(names):
        name, = struct.unpack_from('<I', data, names_start + 4 * i)
        if data.startswith(expected, raw(name)):
            index, = struct.unpack_from('<H', data, raw(ordinals) + 2 * i)
            entry, = struct.unpack_from('<I', data, raw(addresses) + 4 * index)
            if index >= functions or not entry or table <= entry < table + length:
                raise ValueError("Invalid or forwarded Godot entry point")
            raw(entry)
            return
    raise ValueError("Missing phub_godot_init export")


if __name__ == '__main__':
    verify(Path(sys.argv[1]), Path(sys.argv[2]))
