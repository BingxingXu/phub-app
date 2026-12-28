from hashlib import sha256
import json
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest


TOOL = Path(__file__).resolve().parents[1] / 'host-app/flutter/native/services/device_package.py'
ID = '55555555-5555-4555-8555-555555555555'


class DeviceConfig(unittest.TestCase):
    def test_review_only_exports_scoped_digests(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            dst = root / "output"
            files = []
            for name in ("service.js", "api.json", "device-profile.json"):
                data = name.encode()
                (root / name).write_bytes(data)
                files.append(dict(path=name, bytes=len(data), sha256=sha256(data).hexdigest()))
            manifest = dict(serviceId=ID, entrypoint="service.js", apiFile="api.json",
                            deviceProfileFile="device-profile.json", files=files)
            raw = json.dumps(manifest).encode()
            (root / "manifest.json").write_bytes(raw)
            subprocess.run(["python3", TOOL, root, dst], check=True)
            config = dst / "device-defines.json"
            self.assertEqual(list(dst.iterdir()), [config])
            expected = {"PHUB_RETIRED_DEVICE_ID": ID, "PHUB_DEVICE_MANIFEST_SHA256": sha256(raw).hexdigest(),
                        "PHUB_BLE_SERVICE_PROFILES": ID + ":" + files[-1]["sha256"]}
            self.assertEqual(json.loads(config.read_text()), expected)
            def flags():
                return subprocess.run(["python3", TOOL, "--flags", config], capture_output=True, text=True)
            self.assertEqual(set(flags().stdout.splitlines()), {"--dart-define=" + k + "=" + v for k, v in expected.items()})
            legacy = {"PHUB_BLE_PROFILE_SHA256": files[-1]["sha256"], "PHUB_DEVICE_MANIFEST_SHA256": expected["PHUB_DEVICE_MANIFEST_SHA256"]}
            config.write_text(json.dumps(legacy))
            self.assertEqual(flags().returncode, 0)
            for bad in [{**expected, "PHUB_MEDIA": "1"}, {"PHUB_BLE_SERVICE_PROFILES": ID + ":bad"}, {},
                        {"PHUB_DEVICE_MANIFEST_SHA256": "a" * 64}]:
                config.write_text(json.dumps(bad))
                result = flags()
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse(result.stdout)
            (root / "service.js").write_text("altered")
            self.assertNotEqual(subprocess.run(["python3", TOOL, root, dst], capture_output=True).returncode, 0)
