"""Exercise release input and APK identity checks without credentials or a build."""
from pathlib import Path
import tempfile
import unittest

from official_ci import CLIENT, FILES, prepare, verify_identity


class OfficialCI(unittest.TestCase):
    def test_inputs(self):
        data = dict(client={name: "example" for name in CLIENT},
                    files={name: "value\r\n" for name in FILES},
                    retiredDeviceId="00000000-0000-0000-0000-000000000000")
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            client, flags = prepare(data, directory)
            self.assertEqual(client, data["client"])
            self.assertIn("-PphaserReviewedRelease", flags)
            self.assertIn("-PphubAlignedGodot", flags)
            rig_root = Path(__file__).resolve().parents[3] / "native/rig-runtime/out/jniLibs"
            self.assertIn(f"-PphubRigRoot={rig_root}", flags)
            self.assertIn(f"-PphubDistributionDir={tmp}", flags)
            for name in FILES:
                self.assertEqual((directory / name).read_bytes(), b"value\r\n")
            for extra in ({"files": {"../outside": "x"}}, {"client": {"PATH": "x"}}):
                field, value = next(iter(extra.items()))
                with self.assertRaises(ValueError):
                    prepare({**data, field: {**data[field], **value}}, directory)

    def test_release_identity(self):
        spec = "version: 1.2.3+4\n"
        info = ("package: name='com.mydeepdesign.phub' versionCode='2004' versionName='1.2.3'\n"
                "native-code: 'arm64-v8a'\n")
        verify_identity(info, spec)
        for bad in (info + "application-debuggable\n", info.replace("phub", "phub.community"),
                    info.replace("2004", "4"), info.replace("1.2.3", "1.2.4"),
                    info.replace("arm64-v8a", "x86_64")):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                verify_identity(bad, spec)


if __name__ == "__main__":
    unittest.main()
