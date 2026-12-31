"""Stage a native extension next to a disposable copy of the test engine."""
import os
from pathlib import Path
import shutil
import subprocess
import sys

HERE = Path(__file__).resolve().parent


def install(frameworks):
    runtime = HERE.parents[2] / "native/rig-runtime"
    archive = os.getenv("PHUB_RIG_LIB")
    if not archive:
        subprocess.run(["cargo", "build", "--locked", "--manifest-path", runtime / "Cargo.toml",
                        "--target-dir", runtime / "target"], check=True)
        archive = runtime / "target/debug/libphub_rig_runtime.a"
    frameworks.mkdir(exist_ok=True, parents=True)
    subprocess.run(["bash", runtime / "agent-dylib.sh", archive, frameworks / "libPHubRig.dylib"], check=True)


def stage_editor(editor, folder):
    if sys.platform != "darwin":
        raise RuntimeError("This test stages the macOS GDExtension. Run on macOS arm64.")
    engine = folder / "MacOS" / "Godot"
    engine.parent.mkdir()
    shutil.copy2(editor, engine)
    subprocess.run(["codesign", "--force", "--sign", "-", engine], check=True)
    resources = folder / "Resources"
    install(resources)
    shutil.copyfile(HERE / "PhubRig.gdextension", resources / "PhubRig.gdextension")
    return engine
