extends Node

signal window_resized(info: Dictionary)
signal published(state: Dictionary)
signal paused
signal resumed
signal action(id: String)
signal rig_status(status: String)
signal image_studio_closed(status: String)
signal agent_result(id: int, status: String)

var _window := {}
var _last_window := {}
var _host
var _rig_available := false
var _seq := 0
var _hidden := false
var _was_paused := false
var _pending := ""
var _choices := []
var _agent_id := 0
var _agent_pending := {}
var _provider := Callable()
var _registration := 0
var _advice_forbidden := RegEx.create_from_string("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")
var _advice_tag := RegEx.create_from_string("^[a-z]{2,3}(-[A-Za-z0-9]{2,8}){0,2}\\z")

func _ready():
	process_mode = PROCESS_MODE_ALWAYS
	_rig_available = ClassDB.class_exists("PhubRig")
	# On desktop and iOS the host SceneTree drains the queue.
	set_process(_rig_available and OS.get_name() == "Android")
	if Engine.has_singleton("PhubGame"):
		_host = Engine.get_singleton("PhubGame")
		_host.connect("host_event", _receive)

	get_viewport().size_changed.connect(_notify_window)
	if _has_window_bridge():
		_host.observe_window(false)

# Poll the Rust command queue even when the scene tree is paused.
func _process(_delta: float):
	for i in 64:
		var raw := _exchange("")
		if raw.is_empty():
			return
		if raw == "close":
			set_process(false)
			return
		_receive(raw)

# The host owns the picker and displays the result. No local URI or image is returned.
func open_image_studio(analysis: String, edit: String) -> bool:
	if not _host or not _host.has_signal("image_studio_v1"):
		return false
	for text in [analysis, edit]:
		if text.strip_edges().is_empty() or text.to_utf16_buffer().size() > 4000:
			return false
	_host.open_image_studio(JSON.stringify({"version":1, "analysis":analysis, "edit":edit}))
	return true

# Rig v3. Authorize once at entry. Keep the returned task ID for cancellation.
class RigPending:
	signal resolved(value: Dictionary)

var _rig_pending := {}
var _rig_sequence := 0

func _rig_finish(id: String, value: Dictionary):
	var pending = _rig_pending.get(id)
	if pending:
		_rig_pending.erase(id)
		pending.resolved.emit(value)

func rig_request(request: Dictionary) -> Dictionary:
	if not _rig_available:
		return {"ok":false,"error":"unsupported"}
	var grant: bool = request.get("op") == "authorize"
	var raw := "authorizeAgent" if grant else "v3:" + JSON.stringify(request)
	if raw.to_utf8_buffer().size() > 65539:
		return {"ok":false,"error":"too_large"}
	_rig_sequence += 1
	var id := str(_rig_sequence)
	var pending := RigPending.new()
	_rig_pending[id] = pending
	get_tree().create_timer(120.0 if grant else 15.0, true, false, true).timeout.connect(
		_rig_finish.bind(id, {"ok":false,"error":"timeout"}))
	var frame := "PHUB_RIG " + JSON.stringify({"id":id,"raw":raw})
	if frame.to_utf8_buffer().size() >= 65536:
		_rig_pending.erase(id)
		return {"ok":false,"error":"too_large"}
	if _exchange(frame) != "ok":
		_rig_pending.erase(id)
		return {"ok":false,"error":"closed"}
	return await pending.resolved

func rig_upload(bytes: PackedByteArray, skill_id := "") -> Dictionary:
	if bytes.is_empty():
		return {"ok":false,"error":"empty"}
	var upload := "gd_" + str(Time.get_ticks_usec())
	for start in range(0,bytes.size(),24576):
		var end: int = mini(start+24576,bytes.size())
		var result := await rig_request({"op":"upload","upload":upload,"id":skill_id,
			"kind":"image" if skill_id.is_empty() else "skill","offset":start,
			"data":Marshalls.raw_to_base64(bytes.slice(start,end)),"end":end == bytes.size()})
		if not result.get("ok",false):
			await rig_request({"op":"discard","upload":upload})
			return result
		if end == bytes.size():
			return result
	return {"ok":false,"error":"incomplete"}

func rig_read(id: String, path := "") -> Dictionary:
	var data := PackedByteArray()
	while true:
		var reply := await rig_request({"op":"asset" if path.is_empty() else "read","id":id,"path":path,"offset":data.size()})
		if not reply.get("ok",false):
			return reply
		var chunk := Marshalls.base64_to_raw(reply.data)
		if chunk.is_empty() and not reply.end:
			return {"ok":false,"error":"invalid_data"}
		data.append_array(chunk)
		if reply.end:
			return {"ok":true,"bytes":data} if path.is_empty() else {"ok":true,"text":data.get_string_from_utf8()}
	return {"ok":false,"error":"incomplete"}

func _rig_respond(task: String, event: Dictionary, handler: Callable):
	var reply := {"op":"resolve","task":task,"call":event.call}
	if handler.is_valid():
		reply.result = await handler.call(event.args)
		if reply.result == null:
			reply.result = {}
	else:
		reply.failed = true
	await rig_request(reply)

# The callback map contains only local Callables. Schemas and allowed names
# travel separately in the run request. Pass "mcp" for the JSON-RPC transport.
func rig_wait(task: String, callbacks := {}, progress := Callable()) -> Dictionary:
	while is_inside_tree():
		var batch := await rig_request({"op":"poll","task":task})
		if not batch.get("ok",false):
			return batch
		for event in batch.events:
			if progress.is_valid():
				progress.call(event)
			match event.type:
				"call": _rig_respond(task,event,callbacks.get(event.name,Callable()))
				"error": return {"ok":false,"error":event.code}
				"done": return {"ok":true,"text":event.text,"artifacts":event.artifacts}
		await get_tree().create_timer(0.16,true,false,true).timeout
	return {"ok":false,"error":"closed"}

func authorize_rig() -> bool:
	if not _host or not _host.has_signal("rig_v1"):
		return false
	_host.rig("authorize")
	return true

func run_rig_skill(id: String, files: Dictionary, prompt: String, edit: String = "") -> bool:
	if not _host or not _host.has_signal("rig_v1"):
		return false
	if id.is_empty() or not files.has("SKILL.md") or prompt.strip_edges().is_empty():
		return false
	var raw := JSON.stringify({"version":2,"skill":{"id":id,"files":files},"analysis":prompt,"edit":edit})
	if raw.to_utf8_buffer().size() > 65536:
		return false
	_host.rig(raw)
	return true

func _has_window_bridge() -> bool:
	return _host != null and _host.has_signal("window_info_v1")

# Explicit opt-in. Older projects keep their manifest orientation.
func enable_auto_rotation() -> void:
	if _has_window_bridge():
		_host.observe_window(true)
	elif OS.get_name() in ["Android","iOS"]:
		DisplayServer.screen_set_orientation(DisplayServer.SCREEN_SENSOR)

# Optional overlay placement, in the same logical coordinates as safe_area.
# An empty list releases constraints. Legacy hosts keep their default overlay.
func set_companion_areas(areas: Array) -> bool:
	if _host == null or not _host.has_signal("companion_areas_v1") or areas.size() > 8:
		return false
	var view := get_viewport().get_visible_rect()
	var safe: Rect2 = get_system_info().safe_area
	var zones := []
	for area in areas:
		if not area is Rect2 or not area.is_finite() or not area.has_area():
			return false
		var rect: Rect2 = safe.intersection(area)
		if not rect.has_area():
			return false
		var start := (rect.position-view.position)/view.size
		var end := (rect.end-view.position)/view.size
		zones.append([start.x,start.y,minf(1,end.x),minf(1,end.y)])
	_host.set_companion_areas(JSON.stringify(zones))
	return true

func _window_rect(key: String, view: Rect2, fallback: Rect2) -> Rect2:
	var raw = _window.get(key)
	if not raw is Array or raw.size() != 4:
		return fallback
	for n in raw:
		if typeof(n) not in [TYPE_INT,TYPE_FLOAT] or not is_finite(n):
			return fallback
	var rect := Rect2(view.position + view.size * Vector2(raw[0],raw[1]),
		view.size * Vector2(raw[2],raw[3]))
	if not rect.has_area() or not rect.intersects(view):
		return fallback
	return rect.intersection(view)

# All positions and sizes share the logical viewport coordinates of InputEvent.
func get_system_info() -> Dictionary:
	var view := get_viewport().get_visible_rect()
	var platform := OS.get_name()
	var mobile := platform in ["Android","iOS"]
	var ratio := DisplayServer.screen_get_scale() if DisplayServer.get_name() != "headless" else 1.0
	var density = _window.get("pixel_ratio")
	if typeof(density) in [TYPE_INT,TYPE_FLOAT] and is_finite(density) and density > 0:
		ratio = density
	var device = _window.get("device_type")
	if device not in ["phone","tablet","desktop"]:
		device = "phone" if mobile else "desktop"
	return {"platform":platform, "device_type":device, "pixel_ratio":ratio,
		"window_width":view.size.x,"window_height":view.size.y,
		"safe_area":_window_rect("safe",view,view),
		"companion_rect":_window_rect("companion",view,Rect2()),
		"orientation":"landscape" if view.size.x > view.size.y else "portrait",
		"input_type":"touch" if mobile else "mouse"}

func _notify_window() -> void:
	var info := get_system_info()
	if info != _last_window:
		_last_window = info.duplicate()
		window_resized.emit(info)

func _exchange(frame: String) -> String:
	return ClassDB.class_call_static("PhubRig", "exchange", frame)

func _rig_publication(state: Dictionary) -> bool:
	var raw := JSON.stringify(state, "", false, true)
	if raw.to_utf16_buffer().size() > 32768 or _exchange("PHUB_PUBLISH " + raw) != "ok":
		return false
	published.emit(state)
	return true

func _rig_context(raw: String) -> bool:
	return _exchange("PHUB_AGENT " + raw) == "ok"

# Only wire fields cross the bridge. Local scoring and aiming metadata stay in the game.
func _wire_actions(actions: Array) -> Array:
	var result := []
	for option in actions:
		result.append({"id":option.id,"label":option.get("label", option.id)})
	return result

func publish(phase: String, score: int, observation: String, actions: Array):
	_seq += 1
	_pending = ""
	_choices = actions.map(func(option): return option.id)
	if _rig_available:
		_rig_publication({"phase": phase, "score": score, "seq": _seq,
			"observation": observation, "actions": _wire_actions(actions), "paused": _hidden})

# V2 is opt-in. Do not synthesize a stage, a score or a model event.
func publish_state(fields: Dictionary, actions: Array = []) -> bool:
	if not _rig_available:
		return false
	if fields.is_empty() or fields.size() > 20 or not _scalar_dictionary(fields):
		return false
	for key in fields:
		if key.is_empty() or key.length() > 32 or key in ["publicStateVersion", "seq", "actions", "paused", "__proto__", "constructor", "prototype"]:
			return false
		if fields[key] is String and fields[key].length() > 128:
			return false
	if JSON.stringify(fields, "", false, true).length() > 1024 or actions.size() > 12:
		return false
	var choices := []
	if not actions.is_empty():
		if not fields.get("observation") is String or fields.observation.strip_edges().is_empty():
			return false
		var valid_id := RegEx.create_from_string("^[A-Za-z0-9_-]{1,40}\\z")
		for option in actions:
			if not option is Dictionary or not option.get("id") is String or not valid_id.search(option.id) or option.id in choices:
				return false
			var label = option.get("label", option.id)
			if not label is String or label.strip_edges().is_empty() or label.length() > 50:
				return false
			choices.append(option.id)
	var state := fields.duplicate()
	state.merge({"publicStateVersion":2, "seq":_seq + 1, "paused":_hidden, "actions":_wire_actions(actions)})
	_seq += 1
	_pending = ""
	_choices = choices
	return _rig_publication(state)

func agent_supports_context() -> bool:
	return _rig_available

func agent_on_get_context(provider: Callable) -> Callable:
	if not agent_supports_context() or not _host or not _host.has_signal("agent_context_pull_v1_ready"):
		return func(): pass
	_registration += 1
	var token := _registration
	_provider = provider
	_pull_packet("registerPull", {"enabled": true})
	return func():
		if token == _registration:
			_registration += 1
			_provider = Callable()
			_pull_packet("registerPull", {"enabled": false})

# Control messages share the page sequence, but have no public agent_result.
func _pull_packet(op: String, data: Dictionary):
	_agent_id += 1
	var raw := JSON.stringify({"v": 1, "op": op, "id": _agent_id, "data": data}, "", false, true)
	if raw.to_utf16_buffer().size() <= 32768:
		_rig_context(raw)

func _answer_pull(request_id: int):
	if _hidden or request_id <= 0:
		return
	var token := _registration
	var value = _provider.call() if _provider.is_valid() else null
	if token == _registration:
		_pull_packet("pullResult", {"requestId": request_id, "context": value if _scalar_dictionary(value) else null})

func agent_init(config: Variant) -> int:
	return _agent_request("init", config, _scalar_dictionary(config))

# Optional read-only choices for the current AgentContext v1 event.
func agent_advice_fields(locale: String, first: String, second: String) -> Dictionary:
	if first.strip_edges() == second.strip_edges():
		return {}
	if _advice_tag.search(locale) == null:
		return {}
	for text in [first, second]:
		if text.strip_edges().is_empty() or text.length() > 80 or _advice_forbidden.search(text) != null:
			return {}
	return {"phubAdviceV1":locale, "phubTip1":first, "phubTip2":second}

# Explicit local progress, independent of agent context, role or game rules.
func set_recent_progress(data: Dictionary) -> int:
	if not _rig_available:
		_agent_id += 1
		_agent_pending[_agent_id] = true
		_finish_agent.call_deferred(_agent_id, "unsupported")
		return _agent_id
	var valid := false
	if data.size() == 1:
		valid = (data.get("clear") is bool and data.get("clear") == true) or (
			data.get("percent") is int and data.percent >= 0 and data.percent <= 100)
	elif data.size() == 2 and data.get("current") is int and data.get("total") is int:
		valid = data.total > 0 and data.total <= 2147483647 and data.current >= 0 and data.current <= data.total
	return _agent_request("setRecentProgress", data, valid and _scalar_dictionary(data))

func agent_update_context(snapshot: Variant) -> int:
	return _agent_request("updateContext", snapshot, _scalar_dictionary(snapshot))

func agent_emit(event: Variant, options: Variant = {}) -> int:
	if not event is String or not options is Dictionary or options.has("event"):
		return _agent_request("emit", {}, false)
	for key in options:
		if not key is String:
			return _agent_request("emit", {}, false)
	var data: Dictionary = options.duplicate()
	var context = data.get("context", {})
	data.erase("context")
	var valid := _scalar_dictionary(data) and _scalar_dictionary(context)
	data["event"] = event
	if options.has("context"):
		data["context"] = context
	return _agent_request("emit", data, valid)

# Godot JSON.stringify coerces unsupported Variants, including non-string dictionary
# keys. Reject them before serialization. The shared host checks the business schema.
func _scalar_dictionary(value: Variant) -> bool:
	if not value is Dictionary:
		return false
	for key in value:
		if not key is String:
			return false
		match typeof(value[key]):
			TYPE_BOOL, TYPE_INT, TYPE_STRING:
				pass
			TYPE_FLOAT:
				if not is_finite(value[key]):
					return false
			_:
				return false
	return true

func _agent_request(op: String, data: Variant, valid: bool) -> int:
	_agent_id += 1
	var id := _agent_id
	_agent_pending[id] = true
	if not agent_supports_context():
		_finish_agent.call_deferred(id, "unsupported")
	elif _hidden:
		_finish_agent.call_deferred(id, "closed")
	elif not valid:
		_finish_agent.call_deferred(id, "invalid_argument")
	else:
		var raw := JSON.stringify({"v": 1, "op": op, "id": id, "data": data}, "", false, true)
		if raw.to_utf16_buffer().size() > 32768:
			_finish_agent.call_deferred(id, "too_large")
		elif not _rig_context(raw):
			_finish_agent.call_deferred(id, "closed")
		else:
			get_tree().create_timer(5.0, true, false, true).timeout.connect(_finish_agent.bind(id, "timeout"))
	return id

func _finish_agent(id: int, status: String):
	if _agent_pending.erase(id):
		agent_result.emit(id, status)

func _receive(raw: String):
	var data = JSON.parse_string(raw)
	if not data is Dictionary:
		return
	match data.get("type"):
		"rig_v3":
			var reply = data.get("result")
			if reply is Dictionary:
				_rig_finish.call_deferred(str(data.id),reply)
		"rig_v1":
			if data.get("id") in ["granted","denied","completed","cancelled","unavailable"]:
				rig_status.emit(data.id)
		"image_studio_v1":
			if data.get("id") in ["completed", "cancelled", "unavailable"]:
				image_studio_closed.emit(data.id)
		"window_info_v1":
			if _has_window_bridge():
				_window = data
				_notify_window()
		"agentContextPullV1":
			var request = data.get("seq")
			if (request is int or request is float) and request == floor(request):
				_answer_pull.call_deferred(int(request))
		"agent_result":
			var id = data.get("id")
			var status = data.get("status")
			if (id is int or id is float) and id >= 1 and id <= _agent_id and id == floor(id) and status in [
				"ok", "stored", "accepted", "inactive", "busy", "rate_limited", "invalid_argument", "too_large", "closed", "unsupported"
			]:
				_finish_agent.call_deferred(int(id), status)
		"pause":
			if _hidden:
				return
			_hidden = true
			_was_paused = get_tree().paused
			get_tree().paused = true
			for id in _agent_pending.keys():
				_finish_agent(id, "closed")
			paused.emit()
		"act":
			if _hidden and _pending.is_empty() and data.get("seq") == _seq and data.get("id") in _choices:
				_pending = data.id
		"resume":
			if not _hidden:
				return
			_hidden = false
			get_tree().paused = _was_paused
			if not _pending.is_empty():
				var choice = _pending
				_pending = ""
				action.emit(choice)
			resumed.emit()
