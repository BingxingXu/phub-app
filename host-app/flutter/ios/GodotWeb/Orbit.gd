# The native host supplies only the pinned PCK and this signed bootstrap.
extends SceneTree

class Bridge:
    extends RefCounted
    signal host_event(raw: String)
    signal agent_context_v1
    signal public_state_v2
    signal recent_progress_v1
    signal published(state: Dictionary)

    func publish(raw: String) -> void:
        if raw.to_utf8_buffer().size() > 16384:
            return
        var state = JSON.parse_string(raw)
        if state is Dictionary:
            if state.has("publicStateVersion"):
                if state.publicStateVersion != 2 or state.get("actions") != []:
                    return
                state.erase("publicStateVersion")
            JavaScriptBridge.get_interface("PHOrbit").publish(raw)
            published.emit(state)

    func agent_context(raw: String) -> void:
        if raw.to_utf8_buffer().size() <= 16384:
            JavaScriptBridge.get_interface("PHOrbit").agent(raw)

var bridge := Bridge.new()
var sdk: Node
var host
var started := false
var hidden := false
var initialized := false

func _init():
    Engine.register_singleton("PhubGame", bridge)

func _initialize():
    host = JavaScriptBridge.get_interface("PHOrbit")
    start.call_deferred()

func start():
    var version := Engine.get_version_info()
    if not host or version.major != 4 or version.minor != 4 or version.patch != 1:
        quit(10)
        return
    sdk = root.get_node("Phub")
    if not sdk.agent_supports_context():
        quit(11)
        return
    sdk.agent_result.connect(receipt)
    bridge.published.connect(snapshot)
    var entry = ProjectSettings.get_setting("application/run/main_scene", "")
    if entry is String and entry.begins_with("uid://"):
        var uid := ResourceUID.text_to_id(entry)
        entry = ResourceUID.get_id_path(uid) if ResourceUID.has_id(uid) else ""
    if (not entry is String or not entry.begins_with("res://") or "\\" in entry
            or ".." in entry.split("/") or entry.get_extension() not in ["tscn", "scn"]
            or change_scene_to_file(entry) != OK):
        quit(12)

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
    for key in ["seq", "paused", "actions"]:
        context.erase(key)
    sdk.agent_update_context(context)

func first_frame():
    host.rendered()

func receipt(id: int, status: String) -> void:
    host.receipt(JSON.stringify({"id": id, "status": status}))

func _process(_delta: float) -> bool:
    if not started:
        return false
    if host.closed:
        return true
    if hidden != host.hidden:
        hidden = host.hidden
        bridge.host_event.emit(JSON.stringify({"type": "pause" if hidden else "resume"}))
    var message = host.take()
    if message is String and not message.is_empty():
        bridge.host_event.emit(message)
    return false

func _finalize():
    Engine.unregister_singleton("PhubGame")
