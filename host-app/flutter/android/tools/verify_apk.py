"""Check the split APK contents, JNI alignment, and release-only exclusions."""
import argparse
import runpy
import re
import json
import hashlib
import os
from pathlib import Path
import subprocess
import sys
from zipfile import ZipFile

REQUIRED = {
    "assets/licenses/ltvox/LICENSE", "assets/licenses/ltvox/NOTICE",
    "assets/licenses/ltvox/licenses/PYPINYIN.txt", "assets/licenses/ltvox/licenses/CMUdict.txt",
    "assets/tts/neutts/lin.mtv", "assets/tts/neutts/neutts-data/zh_g2p.bin",
    "assets/licenses/neutts/LICENSE", "assets/licenses/neutts/THIRD_PARTY_NOTICES.md",
    *(f"assets/tts/neutts/neutts-data/{lang}/acronyms.txt" for lang in
      ("base", "english", "french", "german", "korean", "portuguese", "spanish")),

}


def check_build_paths(name, data):
    # Compiler diagnostics can retain source paths in stripped native libraries.
    # Report the library only. Never echo a developer's home directory in CI.
    if re.search(rb"/(?:home|Users|(?:private/)?tmp)/[^/\x00\r\n]{1,128}/", data):
        raise ValueError(f"Local compiler path found in {name}, rebuild the library")


def check_godot_bridge(dex_files, release):
    # Match complete short ASCII DEX strings, including their one-byte ULEB128
    # length. The independent debug pull marker starts with "agent_context".
    required = {b"PHUB_PUBLISH ", b"PHUB_AGENT ", b"PHUB_RIG ", b"rig_v3",
                b"observe_window", b"set_companion_areas", b"open_image_studio"}
    retired = {b"rig_request", b"agent_context", b"agent_context_v1", b"public_state_v2",
               b"public_actions_v1", b"recent_progress_v1", b"agent_context_pull_v1"}
    for dex in dex_files:
        if release and b"Lcom/tiktok/sparkling/debugtool/SparklingDebugTool;" in dex:
            raise ValueError("Unexpected debug tool in release")
        for name in required | retired:
            if bytes([len(name)]) + name + b"\x00" in dex:
                if name in retired:
                    raise ValueError(f"Retired Godot bridge in APK: {name.decode()}")
                required.remove(name)
    if required:
        raise ValueError(f"Missing Godot bridge strings: {sorted(required)}")


def check_lynx_constructors(path, dexdump):
    # Lynx uses the exact class name and Class.newInstance(), not a direct DEX call.
    required = {
        b"Lcom/lynx/tasm/behavior/ui/LynxFlattenUI$$PropsSetter;",
        b"Lcom/mydeepdesign/phub/HostWebUI$$PropsSetter;",
        b"Lcom/mydeepdesign/phub/HostVideoUI$$PropsSetter;",
        b"Lcom/mydeepdesign/phub/HostVideoUI$$MethodInvoker;",
        b"Lcom/mydeepdesign/phub/GameCanvasUI$$PropsSetter;",
    }
    found = set()
    current = None
    with subprocess.Popen([dexdump, path], stdout=subprocess.PIPE) as process:
        for line in process.stdout:
            if line.startswith(b"  Class descriptor"):
                name = line.split(b"'")[1]
                current = name if name.endswith((b"$$PropsSetter;", b"$$MethodInvoker;")) else None
                if current:
                    required.add(current)
                    constructor = no_args = False
            elif current:
                field = line.strip()
                if field.startswith(b"name "):
                    constructor = field.endswith(b"'<init>'")
                    no_args = False
                elif field.startswith(b"type "):
                    no_args = field.endswith(b"'()V'")
                elif field.startswith(b"access ") and constructor and no_args and b"PUBLIC" in field:
                    found.add(current)
                    current = None
        if process.wait():
            raise ValueError(f"Cannot read Lynx classes in {path.name}")
    missing = sorted(name.decode() for name in required - found)
    if missing:
        raise ValueError(f"{path.name}: missing Lynx public no-arg constructors: {missing}")
    print(f"PASS {path.name} {len(found)} Lynx constructors")


def check_fresco_calls(path, dexdump):
    # R8 can produce a valid APK even when a prebuilt Lynx AAR calls the
    # Fresco 3 interface as a class. Check the final instructions on disk.
    target = b"Lcom/facebook/imagepipeline/image/CloseableBitmap;.getUnderlyingBitmap:"
    found = False
    with subprocess.Popen([dexdump, "-d", path], stdout=subprocess.PIPE) as process:
        for line in process.stdout:
            if target not in line or b"invoke-" not in line:
                continue
            if b"invoke-interface" not in line:
                process.kill()
                raise ValueError(f"Incompatible Fresco bitmap call in {path.name}: {line.strip()!r}")
            found = True
        if process.wait() or not found:
            raise ValueError(f"Cannot verify Fresco bitmap calls in {path.name}")
    print(f"PASS {path.name} Fresco bitmap interface calls")


def check_service(apk, names, community, release):
    if any(name.startswith("assets/portraits/") for name in names):
        raise ValueError("Role portraits must come from the market")
    if any(name.lower().startswith("assets/skg/") or
           name.rsplit("/", 1)[-1].lower() in {"device-service.json", "device-defines.json"}
           for name in names):
        raise ValueError("Device packages must come from the service market")
    if community and any(name in names for name in ("assets/vf.lynx.bundle", "assets/media-session.lynx.bundle")):
        raise ValueError("Private assets found in community APK")
    def is_demo(name):
        return name.replace("\\", "/").lower().startswith(("assets/example-service/", "assets/example-miniapp/"))

    if release or not community:
        if any(map(is_demo, names)):
            raise ValueError("Debug example found outside communityDebug")
        return
    lock = Path(__file__).resolve().parents[4] / "shared/fixtures/android.sha256.json"
    pins = json.loads(lock.read_text())
    expected = {"example-miniapp/main.lynx.bundle", "example-miniapp/service-dependencies.json",
                "example-service/manifest.json", "example-service/api.json", "example-service/service.js"}
    entries = [name for name in apk.namelist() if is_demo(name)]
    if set(pins) != expected or sorted(entries) != sorted("assets/" + name for name in expected):
        raise ValueError("Unexpected, missing or duplicated demo asset")
    for path, digest in pins.items():
        if hashlib.sha256(apk.read("assets/" + path)).hexdigest() != digest:
            raise ValueError("Unpinned demo asset " + path)
    prefix = "assets/example-service/"
    dependencies = json.loads(apk.read("assets/example-miniapp/service-dependencies.json"))
    if dependencies["schemaVersion"] != 1 or len(dependencies["dependencies"]) != 1:
        raise ValueError("Unexpected demo dependencies")
    dependency = dependencies["dependencies"][0]
    manifest = json.loads(apk.read(prefix + "manifest.json"))
    files = {"service.js", "api.json"}
    if (manifest["serviceId"] != dependency["serviceId"] or manifest["runtime"]["abi"] != "phub-service-js-v1"
            or manifest["apiVersion"] != dependency["apiVersion"]
            or dependency["digest"] != pins["example-service/api.json"]):
        raise ValueError("Unexpected bundled service")
    if sorted(item["path"] for item in manifest["files"]) != sorted(files):
        raise ValueError("Unexpected service file list")
    for item in manifest["files"]:
        data = apk.read(prefix + item["path"])
        if not data or len(data) != item["bytes"] or hashlib.sha256(data).hexdigest() != item["sha256"]:
            raise ValueError("Invalid bundled service artifact")


def check_review(apk, reviewed):
    key = "canvas-review-key.txt"
    if "public-phaser.json" in apk.namelist():
        raise ValueError("Static Phaser approvals are forbidden in the host")
    if apk.namelist().count(key) != int(reviewed) or (reviewed and not re.fullmatch(
            rb"3059301306072a8648ce3d020106082a8648ce3d03010703420004[a-f0-9]{128}", apk.read(key).strip())):
        raise ValueError("Missing, unexpected or invalid Canvas review key")


def check(path, release, community=False, distribution=None):
    boundary = runpy.run_path(str(Path(__file__).resolve().parents[4] / "tools/host_boundary.py"))
    if community and release:
        blocked = boundary["inspect_package"](path)
        if blocked:
            raise ValueError(f"Unexpected preview or build input in community release: {blocked}")
    with ZipFile(path) as apk:
        names = set(apk.namelist())
        if any(boundary["BUILD_INPUT"].search(name.replace("\\", "/")) for name in names):
            raise ValueError("Unexpected local build input in APK")
        if any(name.startswith("assets/builtins/") for name in names):
            raise ValueError("Unexpected bundled MiniApp assets")
        check_service(apk, names, community, release)
        reviewed = release and not community
        check_review(apk, reviewed)
        key = (distribution or Path(__file__).resolve().parents[5] / "workbench/shared") / "canvas-review-key.txt"
        if reviewed and (not key.is_file() or apk.read(key.name) != key.read_bytes()):
            raise ValueError("Canvas review key differs from distribution input")
        abis = {entry.split("/")[1] for entry in names if entry.startswith("lib/") and entry.endswith(".so")}
        if len(abis) != 1:
            raise ValueError(f"Expected exactly one ABI per split, found {abis}")
        abi = abis.pop()
        required = REQUIRED | {f"lib/{abi}/{lib}.so" for lib in (
            "libphub_ltvox", "libphub_tinymix", "libphub_service_runtime", "libsherpa-onnx-jni", "libonnxruntime",
        )}
        required.add("assets/miniservices/avatar/api.json")
        required.add(f"lib/{abi}/libflutter.so")
        if release:
            required.add(f"lib/{abi}/libphub_tinyasr.so")
            required.add("assets/flutter_assets/native/tinyasr/LICENSE")
            required.update("assets/flutter_assets/native/tinyasr/models/"+name
                            for name in ("zh.tzf.gz", "en-ru-uk.tzf.gz", "silero_vad.onnx.gz"))
        required.add(f"lib/{abi}/libapp.so" if release else "assets/flutter_assets/kernel_blob.bin")
        if not release:
            classes = [apk.read(n) for n in names if n.endswith(".dex")]
            for name in ("NativeHomeActivity", "DebugWorkbenchHome", "HostProfileScreen", "HostChatScreen"):
                if any(f"Lcom/mydeepdesign/phub/{name};".encode() in dex for dex in classes):
                    raise ValueError(f"Legacy host UI still packaged: {name}")
            if not any(b"Lcom/mydeepdesign/phub/HostFlutterActivity;" in dex for dex in classes):
                raise ValueError("Missing Flutter host Activity")
        if any(name.lower().endswith(".moc3") or "slimemodel" in name.lower() for name in names):
            raise ValueError("Avatar models must be provisioned separately")
        if abi == "arm64-v8a":
            required.update({"lib/arm64-v8a/libneutts.so", "lib/arm64-v8a/libphub_neutts.so",
                             "lib/arm64-v8a/libphub_clear_key.so", "lib/arm64-v8a/libphub_avatar.so", "lib/arm64-v8a/libayatsuri_capi.so",
                             "assets/licenses/ayatsuri/LICENSE", "assets/licenses/ayatsuri/LICENSE-MIT",
                             "assets/licenses/ayatsuri/THIRD-PARTY.md"})
            required.update({"lib/arm64-v8a/libphub_llm.so", "assets/licenses/llama.cpp.txt",
                             "lib/arm64-v8a/libphub_rig.so", "lib/arm64-v8a/libphub_rig_runtime.so"})
        required.update("assets/tinymix/" + name for name in ("zh.dict", "en.dict", "symbols", "rules", "terms", "fixes"))
        if release:
            required.add("assets/dexopt/baseline.prof")
            if not community and abi == "arm64-v8a":
                required.update(f"lib/{abi}/{lib}.so" for lib in (
                    "libphub_phaser", "libgodot_android",
                ))
                required.update("assets/phaser-runtime/" + name for name in (
                    "phaser.min.js", "environment.js", "host.js", "adapter.js",
                    "LICENSE-Canvas", "LICENSE-QuickJS", "LICENSE-Skia", "LICENSE.md",
                ))
        missing = sorted(name for name in required if name not in names or not apk.getinfo(name).file_size)
        if missing:
            raise ValueError(f"Missing assets or runtime libraries: {missing}")
        if abi == "arm64-v8a":
            renderer = apk.read("lib/arm64-v8a/libphub_avatar.so")
            if b"\x00libayatsuri_capi.so\x00" not in renderer or b"/libayatsuri_capi.so\x00" in renderer:
                raise ValueError("Avatar JNI must link the packaged runtime by library name")
        models = Path(__file__).resolve().parents[1] / "app/src/main/cpp/ltvox/models"
        library = apk.read(f"lib/{abi}/libphub_ltvox.so")
        for blob in ("u16/acoustic16.bin", "u16/vocoder16.bin", "speech16.lex"):
            data = (models / blob).read_bytes()
            if not data or data not in library:
                raise ValueError(f"Missing or stale bundled LtVox data: {blob}")
        if any(name.startswith(("assets/tts/", "assets/audio-tagging/")) or name.endswith(("libphubruntime.so", "libonnxruntime4j_jni.so")) or "kokoro" in name.lower() or name.endswith(("voices.bin", ".onnx", ".npy", "flowlm_shared.data", ".keystore", ".jks"))
               for name in names if name not in REQUIRED):
            raise ValueError("Unexpected voice pack or signing files")
        if abi == "arm64-v8a":
            if apk.read("assets/phub-rig.gdextension") != (Path(__file__).resolve().parents[1] /
                    "app/src/main/assets/phub-rig.gdextension").read_bytes():
                raise ValueError("Unexpected Godot extension descriptor")
            for library_name, symbols in {
                "libphub_rig_runtime.so": ("phub_godot_init", "phub_godot_request", "phub_godot_serve",
                                           "phub_godot_poll", "phub_godot_command", "phub_provider",
                                           "phub_game_run", "phub_skill_start", "phub_task_call", "phub_task_free"),
                "libphub_rig.so": ("RigGamePipe_serve", "RigGamePipe_request", "RigGamePipe_command",
                                   "RigGamePipe_watch", "RigGamePipe_shutdown", "RigGamePipe_poll",
                                   "RigGameProvider_transform", "RigTaskNative_call"),
            }.items():
                library = apk.read(f"lib/{abi}/{library_name}")
                for symbol in symbols:
                    if symbol.encode() + b"\0" not in library:
                        raise ValueError(f"Missing Rig binding {symbol} in {library_name}")
        if release:
            for library_name in ("libphub_llm.so", "libphub_rig.so", "libphub_rig_runtime.so"):
                entry = f"lib/{abi}/{library_name}"
                if entry in names:
                    check_build_paths(library_name, apk.read(entry))
        check_godot_bridge((apk.read(name) for name in names if name.endswith(".dex")), release)
        print(f"PASS {path.name} {abi}, {path.stat().st_size / 1048576:.1f} MiB")
    checker = Path(__file__).resolve().parents[3] / "tests/check-apk-pages.py"
    subprocess.run([sys.executable, str(checker), str(path)], check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--flutter-kernel", type=Path, help="Compiled Flutter debug kernel for this APK")
    parser.add_argument("--distribution", type=Path, help="Same reviewed directory as -PphubDistributionDir")
    parser.add_argument("--community", action="store_true")
    parser.add_argument("--release", action="store_true")
    parser.add_argument("--dexdump", type=Path, help="Android build-tools dexdump for Lynx and Fresco ABI checks")
    parser.add_argument("apks", type=Path, nargs="+")
    args = parser.parse_args()
    if args.release and not args.dexdump:
        sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
        if sdk:
            args.dexdump = Path(sdk) / "build-tools/37.0.0/dexdump"
        if not args.dexdump or not args.dexdump.is_file():
            parser.error("Release checks require --dexdump or Android SDK Build Tools 37.0.0")
    for apk in args.apks:
        if args.flutter_kernel:
            asset = "assets/flutter_assets/kernel_blob.bin"
            with ZipFile(apk) as package:
                if args.flutter_kernel.read_bytes() != package.read(asset):
                    raise SystemExit(f"{apk} contains a different Flutter kernel than {args.flutter_kernel}")
        if args.dexdump:
            check_lynx_constructors(apk, args.dexdump)
            check_fresco_calls(apk, args.dexdump)
        check(apk, args.release, args.community, args.distribution)
