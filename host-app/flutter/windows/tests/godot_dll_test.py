"""Validate artifact identity without loading code into the test process."""
from pathlib import Path
from struct import pack_into
from tempfile import TemporaryDirectory
import runpy
import unittest

verify = runpy.run_path(str(Path(__file__).resolve().parents[1] / 'helpers/godot_dll.py'))['verify']


class GodotDll(unittest.TestCase):
    def test_extension(self):
        with TemporaryDirectory() as temporary:
            folder = Path(temporary)
            descriptor = folder / 'PhubRig.gdextension'
            dll = folder / 'phub_rig_runtime.dll'
            config = ('[configuration]\nentry_symbol = "phub_godot_init"\n'
                      '[libraries]\nwindows.x86_64 = "phub_rig_runtime.dll"\n')
            descriptor.write_text(config)
            data = bytearray(1024)
            data[:2] = b'MZ'
            pack_into('<I', data, 0x3c, 0x80)
            pack_into('<4sHHIIIHH', data, 0x80, b'PE\0\0', 0x8664, 1, 0, 0, 0, 240, 0x2000)
            pack_into('<H', data, 0x98, 0x20b)
            pack_into('<II', data, 0x98 + 112, 0x1000, 0x80)
            pack_into('<IIII', data, 0x98 + 240 + 8, 512, 0x1000, 512, 512)
            pack_into('<IIIII', data, 512 + 20, 1, 1, 0x1030, 0x1034, 0x1038)
            pack_into('<IIH', data, 512 + 0x30, 0x1100, 0x1040, 0)
            pack_into('<16s', data, 512 + 0x40, b'phub_godot_init')
            dll.write_bytes(data)
            verify(descriptor, dll)
            for offset in [0x84, 0x97, 512 + 0x40]:
                tampered = data.copy()
                tampered[offset] = 0
                dll.write_bytes(tampered)
                with self.assertRaises(ValueError):
                    verify(descriptor, dll)
            dll.write_bytes(data)
            descriptor.write_text(config.replace('phub_rig_runtime.dll', 'other.dll'))
            with self.assertRaises(ValueError):
                verify(descriptor, dll)
