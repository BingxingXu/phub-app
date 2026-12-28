"""Offline packaging checks. Run against the same pack as embed.sh."""
import os
import unittest
from pathlib import Path
from build import check_pack as verify, HERE
from review import engine_entry


def check_pack(data):
    verify(data, engine_entry("Godot")["bundle"])


class TrustBoundary(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        pack = Path(os.getenv("PHUB_GODOT_PACK", HERE.parents[4] / "artifacts/flutter-host/bundled/godot/orbit-tap.pck"))
        cls.pack = pack.read_bytes()

    def test_official(self):
        check_pack(self.pack)

    def test_wrong_magic(self):
        with self.assertRaisesRegex(ValueError, 'GDPC'):
            check_pack(b"ZIP!" + self.pack[4:])

    def test_wrong_engine(self):
        with self.assertRaisesRegex(ValueError, '4.4.1'):
            check_pack(self.pack[:16] + bytes(4) + self.pack[20:])

    def test_modified_script(self):
        with self.assertRaisesRegex(ValueError, 'reviewed'):
            check_pack(self.pack[:-1] + bytes([self.pack[-1] ^ 1]))


if __name__ == "__main__":
    unittest.main()
