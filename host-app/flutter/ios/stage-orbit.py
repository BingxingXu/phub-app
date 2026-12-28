"""Stage the optional, offline WebKit engine. Never fetch or re-export a game."""
import hashlib
import io
import os
from pathlib import Path
import re
import shutil
import sys
import zipfile

HERE = Path(__file__).resolve().parent
NATIVE = HERE.parent / "native" / "godot"
sys.path.insert(0, str(NATIVE))
from build import configured_packs
from review import load, default_review


def stage(bundle):
    engine = bundle / "PHubOrbit"
    marker = engine / "version"
    if marker.exists():
        marker.unlink()
    if os.getenv("PHUB_IOS_GODOT_WEB") != "1":
        for row in load(default_review()):
            if row['engine'] == 'Godot':
                (bundle/'PHubApps'/row['id']/(row['id']+'.pck')).unlink(missing_ok=True)
        for path in (engine / name for name in (
                "godot.js", "godot.wasm", "godot.audio.worklet.js",
                "godot.audio.position.worklet.js", "index.html", "launch.js", "Orbit.gd", "LICENSE-Godot.txt")):
            if path.is_file():
                path.unlink()
        return
    packs = configured_packs()
    # Pin the whole archive before extracting a single named release template.
    default = NATIVE / "out" / "Godot_v4.4.1-stable_export_templates.tpz"
    expected = re.search(r"^sum=([a-f0-9]{128})$", (NATIVE / "prepare.sh").read_text(), re.M)
    digest = hashlib.sha512()
    with Path(os.getenv("PHUB_GODOT_TPZ", default)).open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
        if not expected or digest.hexdigest() != expected.group(1):
            raise ValueError("Expected official Godot 4.4.1 release templates")
        with zipfile.ZipFile(source) as archive:
            data = archive.read("templates/web_nothreads_release.zip")
    engine.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(io.BytesIO(data)) as web:
        for name in ("godot.js", "godot.wasm", "godot.audio.worklet.js", "godot.audio.position.worklet.js"):
            if name.endswith("worklet.js") and name not in web.namelist():
                (engine / name).unlink(missing_ok=True)
                continue
            asset = web.read(name)
            if not asset or len(asset) > 64 * 1024 * 1024:
                raise ValueError("Invalid Web template asset")
            if name == "godot.wasm" and not asset.startswith(b"\0asm\1\0\0\0"):
                raise ValueError("Invalid WebAssembly header")
            (engine / name).write_bytes(asset)
    for name in ("Orbit.gd", "index.html", "launch.js"):
        shutil.copyfile(HERE / "GodotWeb" / name, engine / name)
    shutil.copyfile(HERE.parent / "android/app/src/main/assets/licenses/godot-4.4.1.txt",
                    engine / "LICENSE-Godot.txt")
    for row, pack in packs:
        package = bundle / "PHubApps" / row["id"]
        package.mkdir(parents=True, exist_ok=True)
        (package / (row["id"]+".pck")).write_bytes(pack)
    marker.write_bytes(b"4.4.1")


if __name__ == "__main__":
    stage(Path(sys.argv[1]))
