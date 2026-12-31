"""Run the SDK and unmodified pack with a verified template or a local test editor."""
import os
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory

from build import HERE, prepare, prepare_resources, configured_packs


def run(folder):
    from fixture import install
    install(folder / "Frameworks")
    app = folder / "Helpers/Test.app"
    archive = Path(os.getenv("PHUB_GODOT_MAC_ZIP", HERE / "out/macos.zip"))
    pack = Path(os.getenv("PHUB_GODOT_PACK", HERE.parents[4] / "artifacts/flutter-host/bundled/godot/orbit-tap.pck"))
    engine = app / "Contents/Helpers/orbit-tap.app/Contents"
    game = engine / "MacOS/PHubEngine"
    if editor := os.getenv("PHUB_TEST_EDITOR"):
        entry, data = configured_packs(pack)[0]
        prepare_resources(engine, entry, data, folder / "Frameworks")
        shutil.copy2(editor, game)
    else:
        prepare(app, archive, pack)
    subprocess.run(["codesign", "--force", "--sign", "-", engine.parent], check=True)
    for suite in ["ContextTests", "TurnTests"]:
        subprocess.run(["xcrun", "clang++", "-std=c++17", "-fobjc-arc", "-framework", "Foundation",
                        "-L", folder / "Frameworks", "-lPHubRig", "-Wl,-rpath,@executable_path/Frameworks",
                        HERE / f"{suite}.mm", "-o", folder / suite], check=True)
    subprocess.run([folder / "ContextTests", HERE.parents[3] / "shared/fixtures/agent/context-v1.json"], check=True)
    reader, writer = os.pipe()
    os.set_blocking(reader, False)
    os.set_blocking(writer, False)
    args = [game, "--headless", "--main-pack", engine / "Resources/game.pck",
            "--script", HERE / "TestTurn.gd", "--quit-after", "300", "--max-fps", "60"]
    with subprocess.Popen(args, cwd=folder, stdin=reader, stdout=subprocess.PIPE,
                          env={"HOME": str(folder)}) as child:
        os.close(reader)
        try:
            result = subprocess.run([folder / "TurnTests", str(writer)], stdin=child.stdout,
                                    pass_fds=(writer,), capture_output=True, timeout=12)
            code = child.wait(timeout=3)
        finally:
            os.close(writer)
            if child.poll() is None:
                child.kill()
        lines = result.stdout.decode().splitlines()
        assert code == 0 and result.returncode == 0, (code, lines, result.stderr)
        assert lines == ["PHUB bridge published", "PHUB published", "PHUB contextReady",
                         "PHUB contextUpdated", "PHUB contextPaused", "PHUB contextResumed",
                         "PHUB contextUpdated"] + [
                             line for i in [1, 2, 3, 4, 5, 0]
                             for line in ("PHUB published", "PHUB contextUpdated")
                         ], lines
        assert not list(folder.rglob("godot*.log")), "Godot should not persist IPC to its file log"
        print("Orbit Tap passed: pause, rejected tap + context write, resume, 0→5→0, SDK receipts")


if __name__ == "__main__":
    with TemporaryDirectory() as directory:
        run(Path(directory))
