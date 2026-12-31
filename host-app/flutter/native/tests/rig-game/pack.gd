# godot --headless --script /absolute/path/to/pack.gd -- /absolute/path/to/godot/rig-test.pck
extends SceneTree

func _init():
    var base := get_script().resource_path.get_base_dir() as String
    base = ProjectSettings.globalize_path(base)
    var pack := PCKPacker.new()
    var status := pack.pck_start(OS.get_cmdline_user_args()[0])
    for file in ["project.godot", "main.gd", "main.tscn", "../../../../../sdk/godot/phub.gd"]:
        if status == OK:
            status = pack.add_file("res://" + file.get_file(), base.path_join(file).simplify_path())
    quit(pack.flush() if status == OK else status)
