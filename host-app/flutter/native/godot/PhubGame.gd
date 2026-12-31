# Runs against a reviewed pack. This script is signed with the host,
# separate from the original PCK. _init runs before Phub's autoload _ready.
extends SceneTree

var sdk: Node
var started := false
var hidden := false
var suspended := false
var unfocused := false
var connected := false
var closing := false
var initialized := false

func _init():
    var file := OS.get_executable_path().get_base_dir().path_join("PhubRig.gdextension")
    if OS.get_name() == "macOS":
        file = OS.get_executable_path().get_base_dir().path_join("../Resources/PhubRig.gdextension").simplify_path()
    if GDExtensionManager.load_extension(file) != GDExtensionManager.LOAD_STATUS_OK or not ClassDB.class_exists("PhubRig"):
        quit(14)
        return
    connected = true

func _initialize():
    if connected:
        start.call_deferred()

func start():
    var version := Engine.get_version_info()
    if version.major != 4 or version.minor != 4 or version.patch != 1:
        quit(13)
        return
    sdk = root.get_node("Phub")
    if not sdk.has_signal("published") or not sdk.agent_supports_context():
        quit(10)
        return
    sdk.agent_result.connect(receipt)
    sdk.published.connect(snapshot)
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
    sdk._receive(JSON.stringify({"type": "pause" if hidden else "resume"}))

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
    for key in ["publicStateVersion", "seq", "paused", "actions"]:
        context.erase(key)
    sdk.agent_update_context(context)

func report_frame() -> void:
    ClassDB.class_call_static("PhubRig", "exchange", "PHUB_FRAME 4.4.1")

func receipt(id: int, status: String) -> void:
    ClassDB.class_call_static("PhubRig", "exchange", "PHUB_RECEIPT " + JSON.stringify({"id": id, "status": status}))

# Rust owns partial reads and framing. This callback runs even while paused.
func _process(_delta: float) -> bool:
    if not started:
        return false
    for i in 64:
        var line: String = ClassDB.class_call_static("PhubRig", "exchange", "")
        if line.is_empty():
            break
        match line:
            "pause", "resume":
                suspended = line == "pause"
                sync_visibility()
            "close":
                closing = true
                return true
            _:
                var event = JSON.parse_string(line)
                if event is Dictionary and event.get("type") == "act":
                    # The SDK rechecks the paused publication's seq and consumes
                    # the choice only when the host resumes this exact game.
                    if hidden and suspended and not unfocused and not closing:
                        sdk._receive(line)
                elif event is Dictionary and event.get("type") in ["agent_result","rig_v3"]:
                    sdk._receive(line)
    return false

func _finalize():
    closing = true
