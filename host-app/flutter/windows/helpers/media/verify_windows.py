"""Offline checks of reviewed media inputs and the Windows x64 Flutter bundle."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

WINDOWS = Path(__file__).resolve().parents[2]
FLUTTER = WINDOWS.parent
REQUIRED_TESTS = {"media_watch", "media_routes", "media_hls", "media_danmaku", "media_authorized",
                  "media_timeline", "network_media_contract", "media_native_smoke", "media_native_decode"}
NATIVE_OUTPUT = {"media_native_smoke": "Native registration and DPAPI smoke PASS",
                 "media_native_decode": "Windows native decode PASS"}


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def check_packages(packages):
    rows = runpy.run_path(str(WINDOWS / "helpers/review.py"))["load"]()
    stage = runpy.run_path(str(WINDOWS / "helpers/lynx/stage_media.py"))["stage"]
    media = [row for row in rows if row.get("role") == "media"]
    if not media:
        raise SystemExit("No reviewed Windows media packages in PHUB_DISTRIBUTION_DIR")
    errors = []
    for row in media:
        root = packages / row["id"]
        for name, field in [("src/app.json", "manifest"), ("resources/windows.json", "windowsPolicy"),
                            ("dist/main.lynx.bundle", "bundle")]:
            path = root / name
            if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= 16777216:
                errors.append(f"Missing or invalid {path}")
            elif digest(path) != row[field]:
                errors.append(f"Unreviewed {path} expected {row[field]}, got {digest(path)}")
        if not errors:
            stage(row["id"], root / "src/app.json", root / "resources/windows.json",
                  row["manifest"], row["windowsPolicy"])
    if errors:
        raise SystemExit("\n".join(errors))
    print("Reviewed Windows media packages:", ", ".join(row["id"] for row in media))


def release_defines(project):
    # CMake writes a separate ItemDefinitionGroup for each VS configuration.
    # A text search can accidentally accept a Debug-only feature.
    defines = set()
    for group in ET.parse(project).findall("{*}ItemDefinitionGroup"):
        if "Release|x64" not in group.get("Condition", ""):
            continue
        for node in group.findall("{*}ClCompile/{*}PreprocessorDefinitions"):
            if "Release|x64" in node.get("Condition", "Release|x64"):
                defines.update((node.text or "").split(";"))
    return defines


def require_release_defines(project, *expected):
    missing = set(expected) - release_defines(project)
    if missing:
        raise SystemExit(f"{project} missing Release|x64 flags {sorted(missing)}")


def require_exports(dumpbin, binary, expected):
    listing = subprocess.check_output([dumpbin, "/nologo", "/exports", binary])
    exports = {name.decode("ascii") for name in re.findall(
        rb"(?m)^\s*\d+\s+[\da-fA-F]+\s+[\da-fA-F]+\s+(\w+)", listing)}
    missing = set(expected) - exports
    if missing:
        raise SystemExit(f"{binary} missing exports {sorted(missing)}")


def find_dumpbin(cache):
    # Prefer the tool paired with the configured linker. GitHub runners may
    # use a VS generator without loading the Developer Command Prompt.
    linker = re.search(r"(?m)^CMAKE_LINKER:(?:FILEPATH|STRING)=(.+)$", cache)
    if linker:
        paired = Path(linker.group(1).strip()).with_name("dumpbin.exe")
        if paired.is_absolute() and paired.is_file():
            return paired
    tool = shutil.which("dumpbin")
    if tool:
        return Path(tool)
    if os.environ.get("ProgramFiles"):
        vs = Path(os.environ["ProgramFiles"]) / "Microsoft Visual Studio/2022"
        for installed in sorted(vs.glob("*/VC/Tools/MSVC/*/bin/Hostx64/x64/dumpbin.exe"), reverse=True):
            if installed.is_file():
                return installed
    raise SystemExit("Run from the VS x64 Developer Command Prompt to inspect PE exports")


def verify_native_assets(build, bundle):
    dumpbin = find_dumpbin((build / "CMakeCache.txt").read_text(encoding="utf-8-sig"))
    require_exports(dumpbin, bundle / "phub_desktop.exe",
                    ["phub_service_open", "phub_service_step", "phub_service_close"])
    bindings = (FLUTTER / "lib/host/services/tiny_asr.dart").read_text(encoding="utf-8")
    symbols = re.findall(r"symbol:\s*'(tinyasr_\w+)'", bindings)
    if not symbols:
        raise SystemExit("Missing TinyASR Dart bindings")
    require_exports(dumpbin, bundle / "phub_tinyasr.dll", symbols)
    for name in ["zh.tzf.gz", "en-ru-uk.tzf.gz", "silero_vad.onnx.gz"]:
        model = Path("native/tinyasr/models") / name
        if digest(bundle / "data/flutter_assets" / model) != digest(FLUTTER / model):
            raise SystemExit(f"Installed TinyASR model differs from {model}")


def verify_test_targets(tests):
    require_release_defines(tests / "media_watch_test.vcxproj", "PHUB_TEST_RIG=1")
    require_release_defines(tests / "media_authorized_test.vcxproj", "PHUB_MEDIA_FLUTTER_CODEC=1")
    require_release_defines(tests / "media_timeline_test.vcxproj", "PHUB_VIDEO_HOOKS=1")
    report = json.loads(subprocess.check_output(
        ["ctest", "--test-dir", tests, "-C", "Release", "--show-only=json-v1"]))
    active = {row["name"] for row in report["tests"] if row.get("command") and not any(
        p["name"] == "DISABLED" and p["value"] for p in row.get("properties", []))}
    missing = REQUIRED_TESTS - active
    if missing:
        raise SystemExit(f"Missing or disabled Windows media tests {sorted(missing)}")


def verify_test_results(report):
    # CTest can exit successfully when a discovered test is skipped at runtime.
    root = ET.parse(report).getroot()
    for name in sorted(REQUIRED_TESTS):
        rows = root.findall(f"./testcase[@name='{name}']")
        if (len(rows) != 1 or rows[0].get("status") != "run"
                or any(rows[0].find(tag) is not None for tag in ("skipped", "error", "failure"))
                or NATIVE_OUTPUT.get(name, "") not in (rows[0].findtext("system-out") or "")):
            raise SystemExit(f"Missing or incomplete Windows media test result for {name}")


def verify_bundle(build, preview=True):
    bundle = build / "runner/Release"
    pins = (build / "runner/pins/Release/runtime_pins.h").read_text()
    runner = build / "runner/phub_desktop.vcxproj"
    business = build / "helpers/business/phub_windows_business.vcxproj"
    helpers = [("PHubLocal.exe", "LOCAL_LYNX"), ("lynx.dll", "LYNX_DLL"),
               ("lynx_core.js", "LYNX_JS"), ("lynx-data/icudtl.dat", "LYNX_ICU")]
    if preview:
        require_release_defines(build / "helpers/lynx/PHubMedia.vcxproj",
                                "PHUB_WINDOWS_MEDIA", "PHUB_MEDIA_PREVIEW=1")
        require_release_defines(runner, "PHUB_MEDIA_PREVIEW=1")
        require_release_defines(business, "PHUB_MEDIA_PREVIEW=1")
        helpers.append(("PHubMedia.exe", "MEDIA"))
    elif ((bundle / "PHubMedia.exe").exists() or '#define PHUB_MEDIA_PIN ""' not in pins or
          any(flag.split("=")[0] == "PHUB_MEDIA_PREVIEW"
              for project in (runner, business) for flag in release_defines(project))):
        raise SystemExit("Unexpected media preview in library-only build")
    for name, key in helpers:
        sha = digest(bundle / name)
        if f'#define PHUB_{key}_PIN "{sha}"' not in pins:
            raise SystemExit(f"Installed {name} does not match the runner's runtime pin")
    for name in ["phub_desktop.exe", "flutter_windows.dll", "data/app.so", "data/icudtl.dat",
                 "data/flutter_assets/AssetManifest.bin"]:
        if not (bundle / name).stat().st_size:
            raise SystemExit(f"Empty {name}")
    require_release_defines(business, "PHUB_VIDEO_LIBRARY=1", "PHUB_VIDEO_HOOKS=1")
    require_release_defines(build / "helpers/business/phub_ltvox.vcxproj", "PHUB_VIDEO_PREP=1")
    verify_native_assets(build, bundle)
    print("Verified the Windows media build and installed helper pins in", bundle)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--packages", type=Path, help="Reviewed media package root")
    mode.add_argument("--library-only", action="store_true", help="Build offline media without online preview")
    parser.add_argument("--check-inputs", action="store_true", help="Validate media packages without building")
    args = parser.parse_args()
    packages = args.packages.resolve() if args.packages else None
    if packages:
        check_packages(packages)
        if args.check_inputs:
            return
    elif args.check_inputs:
        parser.error("--check-inputs requires --packages")
    build_windows(packages)


def build_windows(packages):
    if sys.platform != "win32":
        raise SystemExit("Building the Windows desktop app requires a Windows x64 development host")
    flutter = shutil.which("flutter")
    hooks = Path(os.environ["PHUB_VIDEO_HOOKS_LIB"]).resolve(strict=True)
    rig = (FLUTTER.parent / "native/rig-runtime/out/windows/phub_rig_runtime.lib").resolve(strict=True)
    llama = Path(os.environ["LLAMA_SRC"]).resolve(strict=True)
    if not flutter or not hooks.is_file() or not (llama / "include/llama.h").is_file():
        raise SystemExit("Install Flutter and specify LLAMA_SRC and PHUB_VIDEO_HOOKS_LIB")
    directory = FLUTTER / "build" / ("windows-media" if packages else "windows-media-library")
    build = directory / "x64"
    tests = directory / "test"
    flags = ["-G", "Visual Studio 17 2022", "-A", "x64",
             f"-DPHUB_VIDEO_HOOKS_LIB:FILEPATH={hooks.as_posix()}",
             f"-DPHUB_MEDIA_PACKAGES_DIR:PATH={packages.as_posix() if packages else ''}"]

    def run(*command):
        subprocess.run(command, cwd=FLUTTER, check=True)

    # Let Flutter generate the ephemeral configuration and plugin list. Keep
    # the media override out of the default flutter build windows cache.
    run(flutter, "build", "windows", "--release", "--config-only", "--no-pub")
    run("cmake", "-S", WINDOWS, "-B", build, *flags, "-DFLUTTER_TARGET_PLATFORM=windows-x64",
        "-DPHUB_WINDOWS_LYNX=ON", "-DPHUB_BUILD_WINDOWS_MEDIA=ON",
        f"-DPHUB_WINDOWS_MEDIA_PREVIEW={'ON' if packages else 'OFF'}",
        f"-DPHUB_LLAMA_SOURCE:PATH={llama.as_posix()}", "-DPHUB_MEDIA_PACKAGE_DIR:PATH=")
    run("cmake", "--build", build, "--config", "Release", "--target", "INSTALL")
    verify_bundle(build, preview=bool(packages))
    wrapper = WINDOWS / "flutter/ephemeral/cpp_client_wrapper"
    run("cmake", "-S", WINDOWS / "helpers/media", "-B", tests, *flags,
        f"-DPHUB_TEST_RIG_LIB:FILEPATH={rig.as_posix()}",
        f"-DPHUB_TEST_FLUTTER_WRAPPER:PATH={wrapper.as_posix()}")
    run("cmake", "--build", tests, "--config", "Release")
    verify_test_targets(tests)
    report = tests / "results.xml"
    report.unlink(missing_ok=True)
    run("ctest", "--test-dir", tests, "-C", "Release", "--output-on-failure", "--no-tests=error",
        "--output-junit", report)
    verify_test_results(report)


if __name__ == "__main__":
    main()
