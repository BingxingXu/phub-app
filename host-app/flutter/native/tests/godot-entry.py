"""Run with the Godot 4.4.1 editor. Uses only a temporary project and pack."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory

flutter = Path(__file__).resolve().parents[2]
sdk = flutter.parents[1] / "sdk/godot"
desktop = flutter / "native/godot/PhubGame.gd"
ios = flutter / "ios/GodotNative/Orbit.gd"
editor = Path(sys.argv[1]).resolve()

with TemporaryDirectory() as tmp:
    root = Path(tmp)
    sys.path.insert(0, str(desktop.parent))
    from fixture import stage_editor
    editor = stage_editor(editor, root)
    def run(*args, expected=0):
        result = subprocess.run([editor,"--headless","--quit-after","1200",*args],
            cwd=root, env={**os.environ,"HOME":tmp}, stdin=subprocess.DEVNULL,
            text=True,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,timeout=20)
        assert result.returncode == expected and "SCRIPT ERROR" not in result.stdout, result.stdout
        return result.stdout

    for file in ["phub.gd","phub_test.gd"]:
        shutil.copyfile(sdk/file,root/file)
    project = root/"project.godot"
    project.write_text('config_version=5\n[application]\nconfig/name="Test"\n')
    (root/"pack.gd").write_text("""extends SceneTree
func _initialize():
    var pack = PCKPacker.new()
    assert(pack.pck_start("sample.pck")==OK)
    for file in ["project.godot","phub.gd","world/first.tscn","sample.gd"]:
        assert(pack.add_file("res://"+file,file)==OK)
    assert(pack.flush()==OK)
    quit()
""")
    (root/"world").mkdir()
    (root/"world/first.tscn").write_text("""[gd_scene load_steps=2 format=3]
[ext_resource path="res://sample.gd" type="Script" id="1"]
[node name="Sample" type="Node"]
script = ExtResource("1")
""")
    (root/"sample.gd").write_text("""extends Node
func _ready():
    if not Phub.publish_state({"weather":"rain","lit":false}):
        get_tree().quit(19)
    else:
        get_tree().quit()
""")
    def pack(entry):
        project.write_text('config_version=5\n[application]\nconfig/name="Probe"\nrun/main_scene="'+entry+
                           '"\n[autoload]\nPhub="*res://phub.gd"\n')
        run("--script","res://pack.gd")
    pack("res://world/first.tscn")
    output=run("--main-pack","sample.pck","--script",desktop)
    def messages(prefix):
        return [json.loads(line[len(prefix):]) for line in output.splitlines() if line.startswith(prefix)]
    assert messages("PHUB_PUBLISH ") == [dict(publicStateVersion=2,seq=1,paused=False,actions=[],weather="rain",lit=False)],output
    assert type(messages("PHUB_PUBLISH ")[0]["seq"]) is int, output
    assert messages("PHUB_AGENT ")[-1]["data"] == dict(weather="rain",lit=False),output
    for bad in ["user://first.tscn","res://../other.tscn","res://sample.gd"]:
        pack(bad)
        run("--main-pack","sample.pck","--script",desktop,expected=11)
    run("--check-only","--script",ios)
    project.write_text('config_version=5\n[application]\nconfig/name="Test"\n')
    sdk_output=run("--script","res://phub_test.gd")
    assert "Phub Godot SDK tests passed" in sdk_output,sdk_output
    print("PASS custom packaged entry, scoreless state, invalid paths, iOS parser and Godot SDK")
