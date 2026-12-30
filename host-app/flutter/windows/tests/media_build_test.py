"""Local regression tests of the MSVC Release verification checks."""
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "helpers/media"))
import verify_windows as verify


class MediaBuild(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)

    def project(self, name, release, debug=""):
        path = self.root / (name + ".vcxproj")
        path.parent.mkdir(parents=True, exist_ok=True)
        groups = []
        for config, flags in [("Debug", debug), ("Release", release)]:
            groups.append(f"""<ItemDefinitionGroup Condition="'$(Configuration)|$(Platform)'=='{config}|x64'">
                <ClCompile><PreprocessorDefinitions>{flags};%(PreprocessorDefinitions)</PreprocessorDefinitions>
                </ClCompile></ItemDefinitionGroup>""")
        path.write_text('<Project xmlns="http://schemas.microsoft.com/developer/msbuild/2003">' +
                        "".join(groups) + "</Project>", encoding="utf-8-sig")
        return path

    @patch.object(verify, "verify_native_assets")
    def test_isolated_media_library_requires_local_pins_and_no_preview(self, assets):
        bundle = self.root / "runner/Release"
        pins = self.root / "runner/pins/Release/runtime_pins.h"
        pins.parent.mkdir(parents=True)
        for name in ("phub_desktop.exe", "flutter_windows.dll", "data/app.so", "data/icudtl.dat",
                     "data/flutter_assets/AssetManifest.bin", "PHubLocal.exe", "lynx.dll",
                     "lynx_core.js", "lynx-data/icudtl.dat"):
            (bundle / name).parent.mkdir(parents=True, exist_ok=True)
            (bundle / name).write_bytes(b"test")
        sha = verify.digest(bundle / "PHubLocal.exe")
        local = "".join(f'#define PHUB_{key}_PIN "{sha}"\n'
                        for key in ("LOCAL_LYNX", "LYNX_DLL", "LYNX_JS", "LYNX_ICU"))
        pins.write_text(local + '#define PHUB_MEDIA_PIN ""\n')
        self.project("helpers/business/phub_windows_business", "PHUB_VIDEO_LIBRARY=1;PHUB_VIDEO_HOOKS=1")
        self.project("helpers/business/phub_ltvox", "PHUB_VIDEO_PREP=1")
        self.project("runner/phub_desktop", "", "PHUB_MEDIA_PREVIEW=1")
        verify.verify_bundle(self.root, preview=False)
        assets.assert_called_once_with(self.root, bundle)
        business = "helpers/business/phub_windows_business"
        offline = "PHUB_VIDEO_LIBRARY=1;PHUB_VIDEO_HOOKS=1"
        self.project(business, offline + ";PHUB_MEDIA_PREVIEW=1")
        with self.assertRaisesRegex(SystemExit, "preview"):
            verify.verify_bundle(self.root, preview=False)
        self.project(business, offline)
        self.project("runner/phub_desktop", "PHUB_MEDIA_PREVIEW=1")
        with self.assertRaisesRegex(SystemExit, "preview"):
            verify.verify_bundle(self.root, preview=False)
        self.project("runner/phub_desktop", "")
        (bundle / "PHubMedia.exe").write_bytes(b"test")
        with self.assertRaisesRegex(SystemExit, "preview"):
            verify.verify_bundle(self.root, preview=False)
        pins.write_text(local + f'#define PHUB_MEDIA_PIN "{sha}"\n')
        self.project("helpers/lynx/PHubMedia", "PHUB_WINDOWS_MEDIA;PHUB_MEDIA_PREVIEW=1")
        with self.assertRaisesRegex(SystemExit, "PHUB_MEDIA_PREVIEW"):
            verify.verify_bundle(self.root)
        self.project("runner/phub_desktop", "PHUB_MEDIA_PREVIEW=1")
        with self.assertRaisesRegex(SystemExit, "PHUB_MEDIA_PREVIEW"):
            verify.verify_bundle(self.root)
        self.project(business, offline + ";PHUB_MEDIA_PREVIEW=1")
        verify.verify_bundle(self.root)
        (bundle / "PHubLocal.exe").write_bytes(b"wrong helper")
        with self.assertRaisesRegex(SystemExit, "PHubLocal"):
            verify.verify_bundle(self.root)

    @patch.object(verify.subprocess, "run")
    @patch.object(verify, "verify_test_targets")
    @patch.object(verify, "verify_bundle")
    @patch.object(verify, "verify_test_results", create=True)
    def test_package_path_and_preview_are_scoped_to_separate_builds(self, results, bundle, targets, run):
        flutter = self.root / "flutter"
        rig = self.root / "native/rig-runtime/out/windows/phub_rig_runtime.lib"
        llama = self.root / "llama/include/llama.h"
        hooks = self.root / "video.lib"
        for file in [rig, llama, hooks]:
            file.parent.mkdir(parents=True, exist_ok=True)
            file.touch()
        packages = self.root / "reviewed packages"
        with patch.object(verify, "FLUTTER", flutter), patch.object(verify.sys, "platform", "win32"), \
             patch.object(verify.shutil, "which", return_value="flutter"), \
             patch.dict(verify.os.environ, LLAMA_SRC=str(llama.parents[1]), PHUB_VIDEO_HOOKS_LIB=str(hooks)):
            for path, name, preview in [(packages, "windows-media", "ON"),
                                        (None, "windows-media-library", "OFF")]:
                root = flutter / "build" / name
                run.reset_mock()
                verify.build_windows(path)
                bundle.assert_called_with(root / "x64", preview=bool(path))
                targets.assert_called_with(root / "test")
                commands = [call.args[0] for call in run.call_args_list]
                configure = [cmd for cmd in commands if cmd[:2] == ("cmake", "-S")]
                self.assertEqual(len(configure), 2)
                self.assertIn("-DPHUB_BUILD_WINDOWS_MEDIA=ON", configure[0])
                self.assertIn("-DPHUB_WINDOWS_MEDIA_PREVIEW=" + preview, configure[0])
                for cmd in configure:
                    self.assertIn("-DPHUB_MEDIA_PACKAGES_DIR:PATH=" + (path.as_posix() if path else ""), cmd)
                self.assertEqual(commands[-1][:3], ("ctest", "--test-dir", root / "test"))
                self.assertIn("--no-tests=error", commands[-1])
                self.assertEqual(commands[-1][-2:], ("--output-junit", root / "test/results.xml"))
                results.assert_called_with(root / "test/results.xml")

    @patch.object(verify.shutil, "which", return_value=None)
    def test_dumpbin_on_a_runner_without_developer_prompt(self, _which):
        tool = self.root / "Microsoft Visual Studio/2022/Enterprise/VC/Tools/MSVC/14.41/bin/Hostx64/x64/dumpbin.exe"
        tool.parent.mkdir(parents=True)
        tool.touch()
        with patch.dict(verify.os.environ, {"ProgramFiles": str(self.root)}):
            self.assertEqual(verify.find_dumpbin("CMAKE_LINKER:STRING=link.exe"), tool)
            selected = self.root / "pinned/dumpbin.exe"
            selected.parent.mkdir()
            selected.touch()
            for kind in ("STRING", "FILEPATH"):
                self.assertEqual(verify.find_dumpbin(f"CMAKE_LINKER:{kind}={selected.with_name('link.exe')}"), selected)

    def test_debug_only_and_partial_flags_rejected(self):
        project = self.project("business", "PHUB_VIDEO_LIBRARY=1;PHUB_VIDEO_HOOKS=10", "PHUB_VIDEO_HOOKS=1")
        verify.require_release_defines(project, "PHUB_VIDEO_LIBRARY=1")
        with self.assertRaisesRegex(SystemExit, "PHUB_VIDEO_HOOKS=1"):
            verify.require_release_defines(project, "PHUB_VIDEO_HOOKS=1")

    @patch.object(verify.subprocess, "check_output")
    def test_unavailable_native_tests_rejected(self, output):
        self.project("media_watch_test", "PHUB_TEST_RIG=1")
        self.project("media_authorized_test", "PHUB_MEDIA_FLUTTER_CODEC=1")
        self.project("media_timeline_test", "PHUB_VIDEO_HOOKS=1")
        cases = [{"name": name, "command": [name + ".exe"]} for name in (
            "media_routes", "media_hls", "media_danmaku", "media_watch", "media_timeline",
            "media_authorized", "network_media_contract", "media_native_smoke", "media_native_decode")]
        output.return_value = json.dumps({"tests": cases})
        verify.verify_test_targets(self.root)
        for case in cases:
            rest = [row for row in cases if row != case]
            disabled = dict(case, properties=[{"name": "DISABLED", "value": True}])
            for rows in (rest, rest + [disabled], rest + [dict(case, command=[])]):
                output.return_value = json.dumps({"tests": rows})
                with self.assertRaisesRegex(SystemExit, case["name"]):
                    verify.verify_test_targets(self.root)

    def test_skip_and_missing_decode_evidence_are_rejected_even_when_ctest_returns_zero(self):
        report = self.root / "results.xml"
        others = "".join(f'<testcase name="{name}" status="run"/>'
                         for name in ("media_routes", "media_hls", "media_danmaku", "media_watch",
                                      "media_timeline", "media_authorized", "network_media_contract"))
        others += ('<testcase name="media_native_smoke" status="run">'
                   '<system-out>Native registration and DPAPI smoke PASS</system-out></testcase>')
        decode = ('<testcase name="media_native_decode" status="run">'
                  '<system-out>Windows native decode PASS</system-out></testcase>')

        def check(row):
            report.write_text(f'<testsuite tests="9">{others}{row}</testsuite>')
            verify.verify_test_results(report)

        check(decode)
        for row in ("", decode + decode, decode.replace("PASS", "failed"),
                    decode.replace('status="run"', 'status="notrun"'),
                    decode.replace('status="run"', 'status="disabled"'),
                    *(decode.replace("<system-out>", f"<{tag}/><system-out>")
                      for tag in ["skipped", "failure", "error"])):
            with self.assertRaisesRegex(SystemExit, "media_native_decode"):
                check(row)

    @patch.object(verify.subprocess, "check_output")
    def test_missing_native_symbol_rejected(self, output):
        output.return_value = b"    1   0 0000ABCD tinyasr_load_file\r\n    2   1 00001234 tinyasr_file_push_pcm16\r\n"
        verify.require_exports("dumpbin", "test.dll", ["tinyasr_load_file"])
        with self.assertRaisesRegex(SystemExit, "tinyasr_file_push"):
            verify.require_exports("dumpbin", "test.dll", ["tinyasr_file_push"])


if __name__ == "__main__":
    unittest.main()
