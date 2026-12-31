"""Run the current Godot SDK and desktop bootstrap against the Mac native bridge."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory

HERE = Path(__file__).resolve().parent


def run(engine, folder):
    from fixture import stage_editor
    engine = stage_editor(engine, folder)
    shutil.copyfile(HERE.parents[3] / "sdk/godot/phub.gd", folder / "phub.gd")
    shutil.copyfile(HERE / "PhubGame.gd", folder / "PhubGame.gd")
    (folder / "project.godot").write_text('''config_version=5
[application]
config/name="Progress"
run/main_scene="res://test.tscn"
[autoload]
Phub="*res://phub.gd"
''')
    (folder / "test.tscn").write_text('''[gd_scene load_steps=2 format=3]
[ext_resource path="res://test.gd" type="Script" id="1"]
[node name="Test" type="Node"]
script = ExtResource("1")
''')
    (folder / "test.gd").write_text('''extends Node

func _ready():
    if Engine.has_singleton("PhubGame") or not ClassDB.class_exists("PhubRig"):
        get_tree().quit(20)
        return
    Phub.agent_result.connect(result)
    if not Phub.publish_state({"room":"garden"}):
        get_tree().quit(21)
        return
    Phub.set_recent_progress({"percent":0})
    Phub.set_recent_progress({"current":2,"total":12})
    Phub.set_recent_progress({"clear":true})

func result(id, status):
    if status != "ok":
        get_tree().quit(22)
    elif id == 5:
        print("PHUB_TEST progress")
        get_tree().quit()
''')
    harness = folder / "TurnTests"
    subprocess.run(["xcrun", "clang++", "-std=c++17", "-fobjc-arc", "-framework",
                    "Foundation", "-L", folder / "Resources", "-lPHubRig",
                    "-Wl,-rpath,@executable_path/Resources", HERE / "TurnTests.mm", "-o", harness], check=True)
    reader, writer = os.pipe()
    os.set_blocking(reader, False)
    os.set_blocking(writer, False)
    args = [engine, "--headless", "--script", "res://PhubGame.gd", "--quit-after", "240", "--max-fps", "60"]
    try:
        with subprocess.Popen(args, cwd=folder, env={"HOME": str(folder)}, stdin=reader,
                              stdout=subprocess.PIPE) as child:
            try:
                result = subprocess.run([harness, str(writer), "--progress"], stdin=child.stdout,
                                        pass_fds=(writer,), capture_output=True, timeout=10, check=True)
                assert child.wait(timeout=3) == 0
            finally:
                if child.poll() is None:
                    child.kill()
    finally:
        os.close(reader)
        os.close(writer)
    lines = result.stdout.decode().splitlines()
    assert lines == ["PHUB bridge published", "PHUB published", "PHUB progress p0",
                     "PHUB progress r2/12", "PHUB progress c", "PHUB contextReady",
                     "PHUB contextUpdated"], lines
    print("PASS Godot SDK progress, native validation, receipts and unchanged context")


if __name__ == "__main__":
    with TemporaryDirectory() as directory:
        run(Path(sys.argv[1]).resolve(), Path(directory))
