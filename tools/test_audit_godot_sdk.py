import io
import json
import struct
import tempfile
import unittest
from contextlib import redirect_stdout
from ctypes.util import find_library
from pathlib import Path

from audit_godot_sdk import inspect_pack, main, tokens


MARKERS = b'PhubRig PHUB_AGENT PHUB_PUBLISH PHUB_RIG '


def pck(script, name=b'res://phub.gd', count=1):
    entry = struct.pack('<I', len(name)) + name + struct.pack('<QQ16xI', 0, len(script), 0)
    header = struct.pack('<4sI12xIQ64xI', b'GDPC', 2, 0, 100 + count * len(entry), count)
    return header + entry * count + script


class AuditTest(unittest.TestCase):
    def test_only_scan_sdk(self):
        self.assertEqual(inspect_pack(pck(MARKERS, b'main.gd')), {'sdk': 'unknown'})
        self.assertFalse(inspect_pack(pck(b'legacy'))['direct'])
        partial = inspect_pack(pck(MARKERS[:-9]))
        self.assertTrue(partial['direct'])
        self.assertFalse(partial['task'])

    def test_bad_bounds_and_duplicate(self):
        for data in (b'GDPC', pck(b'abc')[:-1], pck(MARKERS, count=2)):
            with self.assertRaises(ValueError):
                inspect_pack(data)
        for data in (b'GDSC', b'GDSC' + bytes(4) + b'\xff' * 4):
            with self.assertRaises(ValueError):
                tokens(data)

    @unittest.skipUnless(find_library('zstd'), 'libzstd unavailable')
    def test_compressed_tokens(self):
        # Single Zstandard frame containing one raw block.
        frame = b'\x28\xb5\x2f\xfd\x20' + bytes([len(MARKERS)])
        frame += (len(MARKERS) * 8 + 1).to_bytes(3, 'little') + MARKERS
        script = struct.pack('<4sII', b'GDSC', 100, len(MARKERS)) + frame
        info = inspect_pack(pck(script, b'phub.gdc\0'))
        self.assertTrue(info['direct'] and info['task'])
        with self.assertRaises(ValueError):
            tokens(script[:-1])

    def test_match_compiled_reference_even_when_both_have_direct_markers(self):
        with tempfile.TemporaryDirectory() as directory, redirect_stdout(io.StringIO()):
            path = Path(directory) / 'game.pck'
            path.write_bytes(pck(MARKERS))
            args = ['--require-direct', '--sdk-sha256', inspect_pack(pck(MARKERS))['sdk'], str(path)]
            self.assertEqual(main(args), 0)
            path.write_bytes(pck(MARKERS + b'other version'))
            self.assertEqual(main(args), 1)

    def test_gate_reports_every_pack(self):
        with tempfile.TemporaryDirectory() as directory, redirect_stdout(io.StringIO()) as out:
            path = Path(directory) / 'game.pck'
            path.write_bytes(pck(MARKERS))
            self.assertEqual(main(['--require-direct', str(path)]), 0)
            path.write_bytes(pck(b'legacy'))
            self.assertEqual(main([str(path)]), 0)
            self.assertEqual(main(['--require-direct', str(path) + '.missing', str(path)]), 1)
            result = [json.loads(line) for line in out.getvalue().splitlines()]
            self.assertIn('error', result[-2])
            self.assertFalse(result[-1]['direct'])
