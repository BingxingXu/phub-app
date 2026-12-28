# Runs against a reviewed pack. This script is signed with the host,
# separate from the original PCK. _init runs before Phub's autoload _ready.
extends SceneTree

class Bridge:
    extends RefCounted
    signal host_event(raw: String)
    signal agent_context_v1
    signal public_state_v2
    signal recent_progress_v1
    signal published(state: Dictionary)

    func publish(raw: String) -> void:
        if raw.to_utf16_buffer().size() > 32768:
            return
        var state = JSON.parse_string(raw)
        if state is Dictionary:
            if state.has("publicStateVersion"):
                if state.publicStateVersion != 2 or state.get("actions") != []:
                    return
                state.erase("publicStateVersion")
            print("PHUB_PUBLISH ", raw)
            published.emit(state)

    func agent_context(raw: String) -> void:
        if raw.to_utf16_buffer().size() <= 32768:
            print("PHUB_AGENT ", raw)

var bridge := Bridge.new()
var sdk: Node
var started := false
var hidden := false
var suspended := false
var unfocused := false
var input := ""
var closing := false
var initialized := false

func _init():
    Engine.register_singleton("PhubGame", bridge)

func _initialize():
    start.call_deferred()

func start():
    var version := Engine.get_version_info()
    if version.major != 4 or version.minor != 4 or version.patch != 1:
        quit(13)
        return
    sdk = root.get_node("Phub")
    if not sdk.agent_supports_context():
        quit(10)
        return
    sdk.agent_result.connect(receipt)
    bridge.published.connect(snapshot)
    root.focus_exited.connect(focus_changed.bind(false))
    root.focus_entered.connect(focus_changed.bind(true))
    var entry = ProjectSettings.get_setting("application/run/main_scene", "")
    if entry is String and entry.begins_with("uid://"):
        var uid := ResourceUID.text_to_id(entry)
        entry = ResourceUID.get_id_path(uid) if ResourceUID.has_id(uid) else ""
    if (not entry is String or not entry.begins_with("res://") or "\\" in entry
            or ".." in entry.split("/") or entry.get_extension() not in ["tscn", "scn"]
            or change_scene_to_file(entry) != OK):
        quit(11)

func focus_changed(foreground: bool) -> void:
    unfocused = not foreground
    sync_visibility()

func sync_visibility() -> void:
    var next := suspended or unfocused
    if not started or closing or next == hidden:
        return
    hidden = next
    bridge.host_event.emit(JSON.stringify({"type": "pause" if hidden else "resume"}))

# Only the published application fields enter the SDK context.
func snapshot(state: Dictionary) -> void:
    if not started:
        started = true
        if OS.get_name() == "Windows":
            RenderingServer.frame_post_draw.connect(report_frame, CONNECT_ONE_SHOT)
        sync_visibility.call_deferred()
    if hidden or closing or state.get("paused") != false:
        return
    if not initialized:
        initialized = true
        sdk.agent_init({"version": 1, "description": ProjectSettings.get_setting("application/config/name", "Game")})
    var context := state.duplicate()
    for key in ["seq", "paused", "actions"]:
        context.erase(key)
    sdk.agent_update_context(context)

func report_frame() -> void:
    print("PHUB_FRAME 4.4.1")

func receipt(id: int, status: String) -> void:
    print("PHUB_RECEIPT ", JSON.stringify({"id": id, "status": status}))

# Windows 4.4.1 returns the requested buffer size even on a short read.
# A nonblocking one-byte read avoids treating padding as input.
func read_commands() -> PackedByteArray:
    if OS.get_name() != "Windows":
        return OS.read_buffer_from_stdin(4096)
    var bytes := PackedByteArray()
    for i in 512:
        var byte := OS.read_buffer_from_stdin(1)
        if byte.is_empty():
            break
        bytes.append(byte[0])
    return bytes

# Native parent makes the read side nonblocking before launch. The SceneTree
# callback still runs while the play scene is paused. Only the parent writes.
func _process(_delta: float) -> bool:
    if not started:
        return false
    var chunk := read_commands()
    if chunk.is_empty():
        return false
    input += chunk.get_string_from_ascii()
    if input.length() > 8192:
        quit(12)
        return false
    var end := input.find("\n")
    while end >= 0:
        var line := input.left(end)
        input = input.substr(end + 1)
        match line:
            "pause", "resume":
                suspended = line == "pause"
                sync_visibility()
            "close":
                closing = true
                return true
            _:
                var event = JSON.parse_string(line)
                if event is Dictionary and event.get("type") == "agent_result":
                    bridge.host_event.emit(line)
        end = input.find("\n")
    return false

func _finalize():
    closing = true
    Engine.unregister_singleton("PhubGame")
