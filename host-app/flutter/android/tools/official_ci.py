"""Build the website flavor with approved client inputs, without signing credentials."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile


ANDROID = Path(__file__).resolve().parents[1]
APK = Path("app/build/outputs/apk/official/release/app-official-arm64-v8a-release-unsigned.apk")
CLIENT = {"WORKBENCH_RELEASE_ORIGIN", "WORKBENCH_AUTH_ORIGIN", "WORKBENCH_AUTH_KEY", "GOOGLE_WEB_CLIENT_ID"}
FILES = {"device-profiles.sha256", "canvas-review-key.txt", "legacy-storage/legacy-storage.json"}


def prepare(data, directory):
    client = data["client"]
    if set(client) != CLIENT or not all(client[name] for name in CLIENT - {"GOOGLE_WEB_CLIENT_ID"}):
        raise ValueError("Expected official client configuration")
    files = data["files"]
    if set(files) != FILES:
        raise ValueError("Unexpected distribution files")
    for name, content in files.items():
        target = directory / name
        target.parent.mkdir(exist_ok=True)
        target.write_bytes(content.encode("utf-8"))
    # The Android Gradle project validates publishable keys, IDs and the Canvas review public key.
    return client, [
        "-Ptarget-platform=android-arm64", "-PphaserReviewedRelease", "-PphubAlignedGodot",
        f"-PphubRigRoot={ANDROID.parents[1] / 'native/rig-runtime/out/jniLibs'}",
        "-PphubRetiredDeviceId=" + data["retiredDeviceId"],
        f"-PphubDistributionDir={directory}",
        f"-PphubDeviceProfiles={directory / 'device-profiles.sha256'}",
    ]


def verify_identity(badging, pubspec):
    version = re.search(r"^version:\s*(\d+\.\d+\.\d+)\+(\d+)\s*$", pubspec, re.M)
    if not version:
        raise ValueError("Expected a version and build number in pubspec.yaml")
    # Flutter's split-per-abi offsets the arm64 APK by 2000.
    expected = (f"package: name='com.mydeepdesign.phub' versionCode='{2000 + int(version[2])}' "
                f"versionName='{version[1]}'")
    if (not badging.startswith(expected) or not re.search(r"^native-code: 'arm64-v8a'\s*$", badging, re.M)
            or re.search(r"^application-debuggable", badging, re.M)):
        raise ValueError(f"Expected non-debuggable arm64 {expected}")
    print(expected)


def main():
    os.chdir(ANDROID)
    sdk = Path(os.environ["ANDROID_HOME"]) / "build-tools/37.0.0"
    raw = os.environ.pop("PHUB_ANDROID_INPUTS", "")
    if not raw:
        sys.exit("Missing PHUB_ANDROID_INPUTS in android-build")
    with tempfile.TemporaryDirectory() as tmp:
        client, flags = prepare(json.loads(raw), Path(tmp))
        subprocess.run([
            "./gradlew", "--no-daemon", "--max-workers=2",
            "-Pkotlin.compiler.execution.strategy=in-process",
            "-Dorg.gradle.jvmargs=-Xmx4096m -XX:ActiveProcessorCount=2 -Dfile.encoding=UTF-8",
            *flags, ":app:testOfficialDebugUnitTest", ":app:assembleOfficialRelease",
        ], env={**os.environ, **client}, check=True)
        verify_identity(subprocess.check_output([sdk / "aapt", "dump", "badging", APK], text=True),
                        Path("../pubspec.yaml").read_text())
        subprocess.run([sdk / "zipalign", "-c", "-P", "16", "4", APK], check=True)
        subprocess.run([sys.executable, "tools/verify_apk.py", "--release", "--distribution", tmp,
                        "--dexdump", sdk / "dexdump", APK], check=True)


if __name__ == "__main__":
    main()
