# The native host supplies only the pinned PCK and this signed bootstrap.
extends SceneTree

var sdk: Node
var started := false
var hidden := false
var initialized := false
var opened := false

func _initialize():
    var version := Engine.get_version_info()
    if version.major != 4 or version.minor != 7 or version.patch != 3 or not ClassDB.class_exists("PhubRig"):
        quit(10)
        return

func open_task():
    sdk = root.get_node("Phub")
    if not sdk.has_signal("published") or not sdk.agent_supports_context() or opened:
        quit(11)
        return
    opened = true
    sdk.published.connect(snapshot)
    sdk.agent_result.connect(receipt)
    var entry = ProjectSettings.get_setting("application/run/main_scene", "")
    if (not entry is String or not entry.begins_with("res://") or "\\" in entry
            or ".." in entry.split("/") or entry.get_extension() not in ["tscn", "scn"]
            or change_scene_to_file(entry) != OK):
        quit(12)

func close_task():
    if not opened:
        return
    opened = false
    if RenderingServer.frame_post_draw.is_connected(first_frame):
        RenderingServer.frame_post_draw.disconnect(first_frame)
    unload_current_scene()
    paused = false
    hidden = false
    started = false
    initialized = false
    # Keep the autoload object referenced by the Phub global. Replace its
    # script instance, disconnecting even outstanding agent timeout signals.
    for connection in sdk.get_incoming_connections():
        connection.signal.disconnect(connection.callable)
    sdk.published.disconnect(snapshot)
    sdk.agent_result.disconnect(receipt)
    var source = sdk.get_script()
    sdk.set_script(null)
    sdk.set_script(source)
    sdk._ready()

func snapshot(state: Dictionary) -> void:
    if not started:
        started = true
        RenderingServer.frame_post_draw.connect(first_frame, CONNECT_ONE_SHOT)
    if hidden or state.get("paused") != false:
        return
    if not initialized:
        initialized = true
        sdk.agent_init({"version": 1, "description": ProjectSettings.get_setting("application/config/name", "Game")})
    var context := state.duplicate()
    for key in ["publicStateVersion", "seq", "paused", "actions"]:
        context.erase(key)
    sdk.agent_update_context(context)

func first_frame():
    ClassDB.class_call_static("PhubRig", "exchange", "PHUB_FRAME 4.7.3")

func receipt(id: int, status: String) -> void:
    ClassDB.class_call_static("PhubRig", "exchange", "PHUB_RECEIPT " + JSON.stringify({"id": id, "status": status}))

func _process(_delta: float) -> bool:
    for _i in 128:
        var command = ClassDB.class_call_static("PhubRig", "exchange", "")
        if not command is String:
            return true
        if command.is_empty():
            break
        if command == "close":
            close_task()
        elif command == "open":
            open_task()
        elif started and command in ["pause", "resume"]:
            var suspend: bool = command == "pause"
            if hidden != suspend:
                hidden = suspend
                sdk._receive(JSON.stringify({"type": command}))
        elif started:
            var event = JSON.parse_string(command)
            if event is Dictionary and (event.get("type") in ["agent_result", "rig_v3"] or (hidden and event.get("type") == "act")):
                sdk._receive(command)
    return false
