"""Exercise the APK policy without building or installing any packages."""
import unittest

from verify_apk import check_service


class BuildPathTest(unittest.TestCase):
    def test_first_party_libraries_do_not_expose_compiler_paths(self):
        from verify_apk import check_build_paths
        for name in ("libphub_llm.so", "libphub_rig.so"):
            for path in (b"/home/dev/.cargo/registry/src/worker.rs", b"/Users/test/Desktop/llama.cpp/src/model.cpp",
                         b"/tmp/build-123/llama.cpp/ggml/src/cpu.c", b"/private/tmp/build-123/src/lib.rs"):
                with self.subTest(name=name, path=path), self.assertRaises(ValueError):
                    check_build_paths(name, b"prefix\x00" + path + b"\x00")
            check_build_paths(name, b"cargo/registry/src/model.rs\x00llama.cpp/ggml/src/cpu.c")
            check_build_paths(name, b"https://host.invalid/home/settings\x00")

class DemoTest(unittest.TestCase):
    def test_community_release_verifier_rejects_embedded_demo_before_runtime_checks(self):
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from zipfile import ZipFile
        from verify_apk import check
        root = Path(__file__).resolve().parents[4] / "shared/fixtures/android"
        with TemporaryDirectory() as directory:
            path = Path(directory) / "community.apk"
            with ZipFile(path, "w") as apk:
                apk.writestr("lib/arm64-v8a/libworker.so", b"header" + (root/"example-service/service.js").read_bytes())
            with self.assertRaisesRegex(ValueError, "Unexpected preview"):
                check(path, release=True, community=True)

    def test_build_inputs_are_rejected_in_noncommunity_apks_too(self):
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from zipfile import ZipFile
        from verify_apk import check
        with TemporaryDirectory() as directory:
            path = Path(directory) / "host.apk"
            with ZipFile(path, "w") as apk:
                apk.writestr("assets/dev/client.env", "harmless")
            for community, release in ((False, True), (False, False), (True, False)):
                with self.subTest(community=community, release=release), self.assertRaisesRegex(ValueError, "build input"):
                    check(path, release=release, community=community)

    def test_community_debug_only_accepts_each_pinned_file_once(self):
        from io import BytesIO
        from pathlib import Path
        from zipfile import ZipFile
        import warnings
        import json
        fixtures = Path(__file__).resolve().parents[4] / "shared/fixtures"
        files = json.loads((fixtures / "android.sha256.json").read_text())
        for extra in (None, "example-service/notes.txt", "example-miniapp/build.log",
                      "example-service/service.js", "EXAMPLE-MINIAPP/backup.txt"):
            with self.subTest(extra=extra), ZipFile(BytesIO(), "w") as apk:
                if extra:
                    apk.writestr("assets/" + extra, b"not part of the demo")
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore", UserWarning)
                    for name in files:
                        apk.write(fixtures/"android"/name, "assets/" + name)
                if extra:
                    with self.assertRaises(ValueError):
                        check_service(apk, set(apk.namelist()), community=True, release=False)
                else:
                    check_service(apk, set(apk.namelist()), community=True, release=False)

    def test_demo_resources_excluded_outside_community_debug(self):
        for name in ("assets/EXAMPLE-SERVICE/api.json", "assets/example-miniapp/page"):
            for community, release in ((True, True), (False, True), (False, False)):
                with self.subTest(name=name, community=community, release=release), self.assertRaises(ValueError):
                    check_service(None, {name}, community=community, release=release)


class MediaPreviewTest(unittest.TestCase):
    def test_local_device_files_never_ship(self):
        for name in ("assets/skg/service.js", "assets/device-service.json", "assets/flutter_assets/device-defines.json"):
            for community in (True, False):
                with self.subTest(name=name, community=community), self.assertRaises(ValueError):
                    check_service(None, {name}, community=community, release=True)

    def test_community_excludes_both_preview_asset_names(self):
        for name in ("assets/vf.lynx.bundle", "assets/media-session.lynx.bundle"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                check_service(None, {name}, community=True, release=True)

    def test_official_allows_explicit_preview_without_requiring_it(self):
        for names in (set(), {"assets/media-session.lynx.bundle"}):
            check_service(None, names, community=False, release=True)

class ReviewTest(unittest.TestCase):
    def test_official_requires_only_one_public_key_and_no_static_games(self):
        from verify_apk import check_review
        from io import BytesIO
        from zipfile import ZipFile
        key = '3059301306072a8648ce3d020106082a8648ce3d03010703420004' + '12'*64
        for value in (None, key, '1234', key + '00'):
            for reviewed in (False, True):
                with ZipFile(BytesIO(), 'w') as apk:
                    if value is not None:
                        apk.writestr('canvas-review-key.txt', value)
                    if value == (key if reviewed else None):
                        check_review(apk, reviewed)
                    else:
                        with self.assertRaises(ValueError):
                            check_review(apk, reviewed)
                    apk.writestr('public-phaser.json', '{}')
                    with self.assertRaises(ValueError):
                        check_review(apk, reviewed)
