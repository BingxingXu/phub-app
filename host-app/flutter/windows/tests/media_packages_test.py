"""Run with Python, CMake and a C++17 compiler. No Windows SDK required."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest

ROOT = Path(__file__).resolve().parents[1]


def cross_compile(root, build):
    subprocess.run(["cmake", "-DOUT="+str(build/"runtime_pins.h"),
                    "-P", ROOT/"runner/pins.cmake"], check=True)
    sources = ["runner/runtime_manager.cpp", "helpers/lynx/main.cpp"]
    includes = []
    if os.getenv("PHUB_TEST_FFMPEG_ROOT"):
        includes.extend(["-DPHUB_MEDIA_CLEARKEY=1", "-isystem",
                         str(Path(os.environ["PHUB_TEST_FFMPEG_ROOT"])/"include")])
    if os.getenv("FLUTTER_ROOT"):
        platform = Path(os.environ["FLUTTER_ROOT"])/"engine/src/flutter/shell/platform"
        for name in ("windows/client_wrapper/include", "common/client_wrapper/include",
                     "common/client_wrapper/include/flutter", "windows/public", "common/public"):
            includes.extend(["-isystem", str(platform/name)])
        sources.append("runner/flutter_window.cpp")
    for source in sources:
        command = [os.environ["ZIG"], "c++", "-target", "x86_64-windows-gnu",
            "-std=c++17", "-U_WIN32_WINNT", "-D_WIN32_WINNT=0x0A00",
            "-DPHUB_LYNX_UPDATES=1", "-DPHUB_WINDOWS_MEDIA", "-DPHUB_LYNX_GAME=0",
            "-DPHUB_MEDIA_PREVIEW=1", "-DPHUB_LYNX_STORAGE=1", "-DNOMINMAX", "-DUNICODE",
            "-D_UNICODE", "-DBUILDING_NODE_EXTENSION", "-DUSE_WEAK_SUFFIX_NAPI",
            "-Wall", "-Wextra", "-Werror", "-Wno-unused-parameter", "-I", str(root), "-I", str(ROOT), *includes,
            "-I", str(build), "-isystem", os.environ["LYNX_INCLUDE"], "-isystem",
            os.environ["JSON_INCLUDE"], "-c", ROOT/source,
            "-o", build/(Path(source).name+".obj")]
        subprocess.run(command, check=True)
        if source == "helpers/lynx/main.cpp":
            command[command.index("-DPHUB_MEDIA_PREVIEW=1")] = "-DPHUB_IMPORTED=1"
            command.remove("-DPHUB_LYNX_UPDATES=1")
            command[-1] = build / "local-main.cpp.obj"
            subprocess.run(command, check=True)


class MediaPackages(unittest.TestCase):
    def test_reviewed_contract_policy(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            policy = root / "sample-video/resources/windows.json"
            policy.parent.mkdir(parents=True)
            raw = b'{"app":"sample-video"}'
            row = dict(id="sample-video", title="sample", engine="Lynx", role="media", bridge="ready",
                       source="preview", storage=True, onlyKey="items", manifest="a"*64, bundle="b"*64,
                       windowsPolicy=hashlib.sha256(raw).hexdigest())
            review = root / "desktop.json"
            review.write_text(json.dumps([row]))
            output = root / "policy.inc"
            env = dict(os.environ, PHUB_DISTRIBUTION_DIR=str(root))

            def run():
                return subprocess.run([sys.executable, "-B", ROOT / "tests/stage_contract.py", root, output],
                                      env=env, capture_output=True, text=True)

            self.assertIn("invalid media metadata", run().stderr)
            policy.write_bytes(raw)
            self.assertEqual(0, run().returncode)
            self.assertEqual(raw, json.loads(output.read_text()).encode())
            second = root / "sample-series/resources/windows.json"
            second.parent.mkdir(parents=True)
            series = b'{"app":"sample-series"}'
            second.write_bytes(series)
            review.write_text(json.dumps([row,dict(row, id="sample-series", windowsPolicy=hashlib.sha256(series).hexdigest())]))
            self.assertEqual(0, run().returncode)
            self.assertCountEqual([raw.decode(),series.decode()], json.loads("[" + output.read_text() + "]"))
            second.write_bytes(raw)
            review.write_text(json.dumps([row,dict(row, id="sample-series")]))
            self.assertIn("another package", run().stderr)
            review.write_text(json.dumps([row]))
            policy.write_bytes(raw + b" ")
            self.assertIn("unreviewed media metadata", run().stderr)
            review.write_text("[]")
            self.assertIn("Missing reviewed media", run().stderr)

    @unittest.skipUnless(os.getenv("PHUB_TEST_MEDIA_PACKAGES"), "Optional local reviewed media inputs")
    def test_reviewed_resources(self):
        # Use the production review and RC generation. No distribution release,
        # native SDK download, device or untrusted package code is involved.
        packages = Path(os.environ["PHUB_TEST_MEDIA_PACKAGES"]).resolve(strict=True)
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            build = root / "build"
            (root/"CMakeLists.txt").write_text("""cmake_minimum_required(VERSION 3.14)
project(preview LANGUAGES NONE)
include("${helpers}/review.cmake")
include("${helpers}/lynx/media_packages.cmake")
set(resource "${first_bundle}")
configure_file("${helpers}/lynx/bundle.rc.in" PHubMedia.rc @ONLY)
""")
            subprocess.run(["cmake", "-S", root, "-B", build, "-Dhelpers="+(ROOT/"helpers").as_posix(),
                            "-DPHUB_MEDIA_PACKAGES_DIR="+packages.as_posix()], check=True)
            if os.getenv("ZIG") and os.getenv("LYNX_INCLUDE"):
                cross_compile(build/"reviewed", build)
                output = build/"PHubMedia.res"
                resinator = os.getenv("PHUB_TEST_RESINATOR")
                compiler = [resinator] if resinator else [os.environ["ZIG"], "rc"]
                executable = shutil.which(compiler[0])
                self.assertTrue(executable, compiler[0])
                # RC treats an absolute Unix path as a command-line switch.
                subprocess.run([Path(executable).resolve(), *compiler[1:], "--", "PHubMedia.rc",
                                output.name], cwd=build, check=True)
                data = output.read_bytes()
                bundled = list(build.glob("media-*.bundle"))
                self.assertTrue(bundled)
                for bundle in bundled:
                    self.assertTrue(bundle.read_bytes() in data, bundle.name)
                print("Windows preview compiled with reviewed RC inputs", sum(p.stat().st_size for p in bundled))

    def test_resources(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            rows = []
            for app in ("sample-a", "sample-b"):
                def write(path, data):
                    dest = root / app / path
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    dest.write_bytes(data)
                    return hashlib.sha256(data).hexdigest()
                manifest = dict(storage=True, networkHosts=[app+".example.org"], mediaDomains=[],
                                hostCapabilities=dict(required=[], optional=[]))
                rows.append(dict(id=app, title=app, engine="Lynx", role="media", bridge="ready",
                                 source="preview", storage=True, onlyKey="items",
                                 windowsPolicy=write("resources/windows.json", json.dumps(dict(app=app)).encode()),
                                 bundle=write("dist/main.lynx.bundle", app.encode()),
                                 manifest=write("src/app.json", json.dumps(manifest).encode())))
            rows[1].update(marketId="aaaaaaaa-1111-2222-3333-444444444444", updateKey="04"+"12"*64)
            for app in ("east", "west"):
                rows.append(dict(id=app, title=app, engine="Lynx", role="companion", bridge="gameIntro",
                                 source="archive", delegateSeat=app, manifest="a"*64,
                                 bundle=write("dist/main.lynx.bundle", app.encode())))
            for app in ("red","blue"):
                rows.append(dict(id=app, title=app, engine="Lynx", role="table", bridge="ready",
                                 source="table", seats=[app], manifest="a"*64,
                                 bundle=write("dist/main.lynx.bundle", app.encode())))
            review = root / "desktop.json"
            review.write_text(json.dumps(rows))
            preflight = [sys.executable, "-B", ROOT/"helpers/media/verify_windows.py",
                         "--check-inputs", "--packages", root]
            env = dict(os.environ, PHUB_DISTRIBUTION_DIR=str(root))
            subprocess.run(preflight, env=env, check=True)
            subprocess.run([sys.executable, "-B", ROOT/"helpers/review.py", root, review], check=True)
            (root/"CMakeLists.txt").write_text('''cmake_minimum_required(VERSION 3.14)
project(check LANGUAGES CXX)
find_package(Python3 REQUIRED COMPONENTS Interpreter)
include(reviewed.cmake)
set(review_dir "${CMAKE_CURRENT_BINARY_DIR}")
set(PHUB_MEDIA_PACKAGES_DIR "${CMAKE_CURRENT_SOURCE_DIR}" CACHE PATH "")
include("${helpers}/lynx/media_packages.cmake")
set(resource "${first_bundle}")
configure_file("${helpers}/lynx/bundle.rc.in" check.rc @ONLY)
set(PHUB_TEMPLATE_ROOT "${CMAKE_CURRENT_SOURCE_DIR}" CACHE PATH "")
include("${helpers}/lynx/template_packages.cmake")
stage_templates(companion "${REVIEW_COMPANION_IDS}" "")
set(resource "${first_bundle}")
configure_file("${helpers}/lynx/bundle.rc.in" companion.rc @ONLY)
stage_templates(table "${REVIEW_TABLE_IDS}" "")
set(resource "${first_bundle}")
configure_file("${helpers}/lynx/bundle.rc.in" table.rc @ONLY)
add_executable(check main.cpp)
target_compile_features(check PRIVATE cxx_std_17)
target_include_directories(check PRIVATE "${helpers}" "${CMAKE_CURRENT_SOURCE_DIR}" "${CMAKE_CURRENT_BINARY_DIR}")
enable_testing()
add_test(NAME bindings COMMAND check)
''')
            (root/"main.cpp").write_text('''#include "packages.h"
#include "package_manifest.h"
using namespace phub::packages;
bool Pinned(const std::string& id, const std::pair<std::string,int>& entry) {
#include "media_pins.inc"
#include "companion_pins.inc"
  return false;
}
int main() {
  if (SelectTable(nullptr) || SelectTable(L"--app=west") || !SelectTable(L"--app=blue") ||
      SelectTable(L"--app=blue")->seats.front()!="blue" || !Market("red")) return 6;
  const std::string version(32,'a');
  const auto handle=GameHandle("blue",version);
  if (TableForHandle(handle)!=Table("blue") || TableForHandle("game:"+version) ||
      TableForHandle(handle+"0") || TableForHandle(GameHandle("west",version))) return 7;
  if (SelectCompanion(nullptr) || SelectCompanion(L"--app=sample-a") ||
      SelectCompanion(L"--app=west --app=east") || companionProfiles.size()!=2) return 3;
  const auto* west = SelectCompanion(L"--app=west");
  if (!west || west!=&companionProfiles[1] || std::string(west->delegateSeat)!="west" ||
      !Market("east") || !Market("west") || Companion("sample-b")) return 4;
  const std::pair<std::string,int> entry{"WEST_HASH",4};
  if (!Pinned("west",entry) || Pinned("east",entry) || Pinned("west",{entry.first,5})) return 5;
  if (MediaData("missing") || Media("missing") || mediaProfiles.size()!=2) return 1;
  const std::pair<std::string,int> mediaEntry{"MEDIA_HASH",8};
  if (Market("sample-a") || !Market("sample-b") || !Pinned("sample-b",mediaEntry) ||
      Pinned("sample-a",mediaEntry) || Pinned("sample-b",{mediaEntry.first,7})) return 8;
  for (const auto& profile:mediaProfiles) {
    const std::string id=profile.app.id;
    const auto* data=MediaData(id);
    if (!data || std::string(data->manifest).find(id+".example.org")==std::string::npos ||
        std::string(data->policy).find(id)==std::string::npos) return 2;
  }
}
'''.replace('WEST_HASH', rows[3]['bundle']).replace('MEDIA_HASH', rows[1]['bundle']))
            build = root / "build"
            configure = ["cmake", "-S", root, "-B", build, "-Dhelpers="+(ROOT/"helpers").as_posix()]
            subprocess.run(configure, check=True)
            subprocess.run(["cmake", "--build", build], check=True)
            subprocess.run(["ctest", "-C", "Debug", "--output-on-failure"], cwd=build, check=True)
            # Compile the complete preview translation unit with test-only
            # manifests. Never package these fixtures into a distributable.
            if os.getenv("ZIG") and os.getenv("LYNX_INCLUDE"):
                cross_compile(root, build)
                print("Windows x64 media runner and Lynx preview compiled with fixture packages")
            for source, prefix, group in [("check","media",rows[:2]), ("companion","companion",rows[2:4]), ("table","table",rows[4:])]:
                rc = (build/(source+".rc")).read_text()
                for index, row in enumerate(group, 101):
                    name = f"{prefix}-{index}.bundle"
                    self.assertIn(f'{index} RCDATA "{(build/name).as_posix()}"', rc)
                    self.assertEqual((build/name).read_bytes(), row["id"].encode())
            (root/"west/dist/main.lynx.bundle").write_bytes(b"east")
            result = subprocess.run(configure, capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(b"Unreviewed companion template west", result.stderr)
            (root/"west/dist/main.lynx.bundle").write_bytes(b"west")
            (root/"sample-b/dist/main.lynx.bundle").write_bytes(b"sample-a")
            result = subprocess.run(configure, capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(b"Unreviewed media bundle sample-b", result.stderr)
            result = subprocess.run(preflight, env=env, capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(b"Unreviewed", result.stderr)


if __name__ == "__main__":
    unittest.main()
