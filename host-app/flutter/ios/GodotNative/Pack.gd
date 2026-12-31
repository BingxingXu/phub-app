# Reproducible PCK v2 with reviewed UTF-8 sources. GDC bytecode is version specific.
extends SceneTree

func _initialize():
    var pack := PCKPacker.new()
    if pack.pck_start(OS.get_cmdline_user_args()[0]) != OK:
        quit(1)
        return
    for item in ["project.godot", "phub.gd", "main.gd", "main.tscn"]:
        if pack.add_file("res://" + item, "res://" + item) != OK:
            quit(2)
            return
    if pack.add_file("res://.godot/global_script_class_cache.cfg", "res://cache.cfg") != OK:
        quit(3)
        return
    quit(pack.flush())
