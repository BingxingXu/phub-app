import io
import tempfile
import unittest
import zipfile
from pathlib import Path

import publish_host as host


class ReleaseTest(unittest.TestCase):
    def setUp(self):
        self.run = dict(event="push", head_branch="v1.1.37", conclusion="success",
                        path=".github/workflows/host.yml", head_sha="a" * 40,
                        head_repository={"full_name": host.REPO})

    def test_only_successful_tag_build(self):
        self.assertEqual(host.source(self.run), ("v1.1.37", "a" * 40))
        for key, value in (("event", "workflow_dispatch"), ("conclusion", "failure"),
                           ("path", "verify.yml"), ("head_branch", "main"),
                           ("head_branch", "v1.1.37-rc"), ("head_repository", {"full_name": "fork"})):
            with self.subTest(key=key), self.assertRaises(ValueError):
                host.source({**self.run, key: value})

    def test_three_platform_release(self):
        self.assertEqual(host.PACKAGES, {
            "android-arm64": "phub-latest.apk",
            "macos-arm64": "PHub-macos-arm64.zip",
            "windows-x64": "PHub-windows-x64.zip",
        })

    def test_signed_only(self):
        item = dict(name="PHub-android-arm64-sha", expired=False)
        unsigned = dict(item, name="unsigned-for-signing-sha")
        self.assertIs(host.artifact([unsigned, item], item["name"]), item)
        for entries in [[unsigned], [dict(item, expired=True)], [item, item]]:
            with self.assertRaises(ValueError):
                host.artifact(entries, item["name"])

    def test_only_expected_files(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as archive:
            archive.writestr("phub-latest.apk", b"fixture")
            archive.writestr("../other", b"x")
        with tempfile.TemporaryDirectory() as folder, zipfile.ZipFile(buf) as archive:
            with self.assertRaises(ValueError):
                host.unpack(archive, Path(folder) / "phub-latest.apk")

    def test_version_and_architecture(self):
        data = "package: name='com.mydeepdesign.phub' versionCode='2063' versionName='1.1.37'\nnative-code: 'arm64-v8a'\n"
        self.assertEqual(host.version_code(data, "v1.1.37"), 2063)
        for bad in [data.replace("37", "36"), data.replace("arm64-v8a", "x86"), data + "application-debuggable\n"]:
            with self.assertRaises(ValueError):
                host.version_code(bad, "v1.1.37")

    def test_retry_and_downgrade(self):
        old = dict(tag_name="v1.1.9", draft=False, prerelease=False)
        match = dict(old, tag_name="v1.1.37")
        self.assertIsNone(host.existing([old], "v1.1.37"))
        self.assertEqual(host.existing([match], "v1.1.37"), match)
        with self.assertRaises(ValueError):
            host.existing([match], "v1.1.9")
