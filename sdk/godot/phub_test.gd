# Run in a temporary Godot project with phub.gd next to this file.
extends SceneTree

class LegacyHost extends Node:
	signal host_event(raw: String)
	var published := []

	func publish(raw: String):
		published.append(JSON.parse_string(raw))

class StateHost extends LegacyHost:
	signal public_state_v2

class ActionHost extends StateHost:
	signal public_actions_v1

class StudioHost extends LegacyHost:
	signal image_studio_v1
	signal rig_v1
	func rig(raw: String):
		request = {"op":"authorize"} if raw=="authorize" else JSON.parse_string(raw)
	var request := {}
	func open_image_studio(raw: String):
		request = JSON.parse_string(raw)

class RigHost extends LegacyHost:
	signal rig_v3
	var response := ""
	func rig_request(id:String,raw:String):
		var reply := {"ok":true,"granted":true}
		if raw != "authorizeAgent":
			var packet = JSON.parse_string(raw.substr(3))
			match packet.op:
				"run": reply.task = "test"
				"read":
					reply.data = Marshalls.raw_to_base64("中文".to_utf8_buffer())
					reply.end = true
				"resolve": response = packet.result
				"poll":
					reply.events = [{"type":"call","name":"test","call":"a","args":{"x":"hello"}}] if response.is_empty() else [{"type":"done","text":response,"artifacts":[]}]
		host_event.emit(JSON.stringify({"type":"rig_v3","id":id,"reply":JSON.stringify(reply)}))

class WindowHost extends LegacyHost:
	signal window_info_v1
	signal companion_areas_v1
	var areas := []
	func set_companion_areas(raw: String):
		areas = JSON.parse_string(raw)

	var automatic := false
	func observe_window(enable: bool):
		automatic = enable

class CapabilityHost extends LegacyHost:
	signal agent_context_v1

class ContextHost extends CapabilityHost:
	var requests := []

	func agent_context(raw: String):
		requests.append(JSON.parse_string(raw))

class ProgressHost extends ContextHost:
	signal recent_progress_v1

class DebugContextHost extends ContextHost:
	signal agent_context_pull_v1_ready

var receipts := {}
var choices := []
var failed := false

func _initialize():
	_run.call_deferred()

func check(value: bool, description: String):
	if not value:
		push_error(description)
		failed = true

func _run():
	var sdk = preload("phub.gd").new()
	root.add_child(sdk)
	sdk.agent_result.connect(func(id, status):
		check(not receipts.has(id), "duplicate receipt")
		receipts[id] = status)
	sdk.action.connect(func(id): choices.append(id))

	check(not sdk.agent_supports_context(), "editor supports no Android plugin")
	var unsupported: int = sdk.agent_init({"version": 1})
	check(not receipts.has(unsupported), "unsupported receipt is deferred until id is returned")
	sdk.publish("menu", 0, "menu", [])
	await process_frame
	check(receipts.get(unsupported) == "unsupported", "missing plugin settles without blocking gameplay")

	var updates := []
	sdk.window_resized.connect(func(info): updates.append(info))
	var viewport := root.get_visible_rect()
	check(sdk.get_system_info().safe_area == viewport,"legacy safe area")
	check(not sdk.set_companion_areas([viewport]), "legacy placement unavailable")
	check(not sdk.open_image_studio("a","b"), "no studio on older hosts")
	var live := RigHost.new()
	root.add_child(live)
	sdk._host = live
	live.host_event.connect(sdk._receive)
	check((await sdk.rig_request({"op":"authorize"})).granted,"authorize Rig agent")
	check((await sdk.rig_read("id","SKILL.md")).text == "中文","read by id")
	var result = await sdk.rig_request({"op":"run"})
	var answer = await sdk.rig_wait(result.task,{"test":func(args): return args.x})
	check(answer.text == "hello","tool result returned")
	live.queue_free()
	var studio := StudioHost.new()
	root.add_child(studio)
	sdk._host = studio
	check(not sdk.open_image_studio("","b"), "reject empty analysis")
	check(sdk.open_image_studio("a","b") and studio.request.edit == "b", "forwards instructions")
	check(sdk.authorize_rig() and studio.request.op == "authorize", "request consent")
	check(not sdk.run_rig_skill("demo", {}, "prompt"), "reject missing document")
	check(sdk.run_rig_skill("demo", {"SKILL.md":"rules"}, "task") and studio.request.skill.id == "demo", "send skill")
	var studio_statuses := []
	sdk.image_studio_closed.connect(func(value): studio_statuses.append(value))
	for status in ["completed", "cancelled", "unavailable", "invalid"]:
		sdk._receive(JSON.stringify({"type":"image_studio_v1","id":status}))
	check(studio_statuses == ["completed","cancelled","unavailable"], "forward only recognized studio results")
	var window := WindowHost.new()
	root.add_child(window)
	sdk._host = window
	sdk.enable_auto_rotation()
	check(window.automatic, "rotation is opt-in")
	var packet := JSON.stringify({"type":"window_info_v1", "device_type":"tablet","pixel_ratio":2.0,
		"safe":[0,0.125,1,0.875], "companion":[0.75,0.5,0.25,0.5]})
	sdk._receive(packet)
	sdk._receive(packet)
	check(updates.size() == 1 and updates[0].device_type == "tablet" and updates[0].pixel_ratio == 2.0,
		"duplicate geometry is silent")
	check(sdk.get_system_info().safe_area.size.y == viewport.size.y*0.875 and
		sdk.get_system_info().companion_rect.size == viewport.size*Vector2(0.25,0.5), "surface-relative bounds")
	check(sdk.set_companion_areas([viewport]) and window.areas == [[0.0,0.125,1.0,1.0]], "clip to safe area")
	check(not sdk.set_companion_areas([Rect2()]) and not window.areas.is_empty(), "reject invalid areas")
	check(sdk.set_companion_areas([]) and window.areas.is_empty(), "reset docking")
	sdk._receive('{"type":"window_info_v1","safe":[1,2],"companion":[]}')
	check(sdk.get_system_info().companion_rect == Rect2() and sdk.get_system_info().safe_area == viewport,
		"hidden avatar clears geometry; malformed safe area falls back")
	window.queue_free()
	var legacy := LegacyHost.new()
	root.add_child(legacy)
	sdk._host = legacy
	check(not sdk.agent_supports_context(), "legacy plugin supports publish only")
	var old: int = sdk.agent_update_context({"hp": 1})
	sdk.publish("playing", 1, "old plugin", [{"id": "wait"}])
	check(sdk._wire_actions([{"id":"a","rank":1,"theta":1.0,"label":"左"},{"id":"wait"}]) == [{"id":"a","label":"左"},{"id":"wait","label":"wait"}], "publish only exposes wire fields")
	await process_frame
	check(receipts.get(old) == "unsupported" and legacy.published.size() == 1, "legacy publish still works")

	check(not sdk.publish_state({"weather":"rain"}), "old plugin must not receive v2")
	var plain := StateHost.new()
	root.add_child(plain)
	sdk._host = plain
	check(sdk.publish_state({"weather":"rain","open":false}), "scoreless publication")
	check(plain.published == [{"publicStateVersion":2.0,"seq":3.0,"paused":false,"actions":[],"weather":"rain","open":false}], "no invented score or phase")
	var choices_v2 := [{"id":"wait","label":"等候","private":"omit"}]
	check(not sdk.publish_state({"observation":"rain"}, choices_v2), "read-only bridge")
	var active := ActionHost.new()
	root.add_child(active)
	sdk._host = active
	for bad in [{"seq":4},{"paused":true},{"actions":1},{"publicStateVersion":1},{"nested":[]},{"__proto__":"x"},{"key":"a".repeat(129)}]:
		check(not sdk.publish_state(bad), "invalid public state")
	check(not sdk.publish_state({},choices_v2), "observation required for actions")
	check(not sdk.publish_state({"observation":"rain"},choices_v2+choices_v2), "duplicate action")
	check(sdk.publish_state({"observation":"rain"},choices_v2), "public action")
	check(active.published[0].seq==4 and active.published[0].actions==[{"id":"wait","label":"等候"}], "no private action metadata")
	plain.queue_free()
	active.queue_free()
	sdk._host = legacy

	# A 4.4 Android plugin has registered signals even when its JNI methods are not
	# visible to Object.has_method. The advertised capability must suffice.
	var advertised := CapabilityHost.new()
	root.add_child(advertised)
	sdk._host = advertised
	check(not advertised.has_method("agent_context") and sdk.agent_supports_context(),
		"registered signal detects context without method reflection")

	var release_host := ContextHost.new()
	root.add_child(release_host)
	sdk._host = release_host
	var no_pull: Callable = sdk.agent_on_get_context(func(): return {"hp": 1})
	no_pull.call()
	check(sdk.agent_supports_context() and release_host.requests.is_empty(),
		"release context plugin does not advertise debug pull")

	var absent: int = sdk.set_recent_progress({"percent":10})
	var progress := ProgressHost.new()
	root.add_child(progress)
	sdk._host = progress
	var refused: int = sdk.set_recent_progress({"percent":33, "private":"x"})
	var progress_id: int = sdk.set_recent_progress({"current":0,"total":10})
	check(progress.requests.size()==1 and progress.requests[0].op=="setRecentProgress" and
		progress.requests[0].data.total==10 and progress.requests[0].data.current==0,"recent progress packet")
	sdk._receive(JSON.stringify({"type":"agent_result","id":progress_id,"status":"ok"}))
	await process_frame
	check(receipts.get(absent)=="unsupported" and receipts.get(refused)=="invalid_argument" and
		receipts.get(progress_id)=="ok","progress capability and receipts")
	progress.queue_free()
	var host := DebugContextHost.new()
	root.add_child(host)
	sdk._host = host
	host.host_event.connect(sdk._receive)
	check(sdk.agent_supports_context(), "context marker is detected")
	var first: int = sdk.agent_init({"version": 1, "description": "game"})
	var second: int = sdk.agent_update_context({"hp": 1, "playing": true})
	var third: int = sdk.agent_emit("finished", {"context": {"score": 2}, "silent": false})
	check(host.requests.size() == 3 and host.requests[0].id == first and host.requests[1].id == second and
		host.requests[2].id == third and host.requests[2].data.context.score == 2, "ordered business packets")
	var invalid: int = sdk.agent_update_context({"hp": Vector2.ZERO})
	var nonfinite: int = sdk.agent_emit("bad", {"context": {"hp": NAN}})
	var wrong_key: int = sdk.agent_emit("bad", {&"context": {"hp": 1}})
	var wrong_type: int = sdk.agent_init([])
	var unknown: int = sdk.agent_emit("bad", {"event": "wrong"})
	var too_large: int = sdk.agent_init({"version": 1, "description": "🙂".repeat(9000)})
	check(host.requests.size() == 3, "invalid variants and oversized packets never reach plugin")

	host.host_event.emit(JSON.stringify({"type": "agent_result", "id": third, "status": "accepted"}))
	host.host_event.emit(JSON.stringify({"type": "agent_result", "id": first, "status": "ok"}))
	host.host_event.emit(JSON.stringify({"type": "agent_result", "id": third, "status": "busy"}))
	host.host_event.emit(JSON.stringify({"type": "agent_result", "id": third + 0.5, "status": "busy"}))
	await process_frame
	check(receipts.get(first) == "ok" and receipts.get(third) == "accepted", "match out-of-order receipts once")
	check(receipts.get(invalid) == "invalid_argument" and receipts.get(nonfinite) == "invalid_argument" and
		receipts.get(wrong_key) == "invalid_argument" and receipts.get(wrong_type) == "invalid_argument" and
		receipts.get(unknown) == "invalid_argument" and
		receipts.get(too_large) == "too_large", "invalid requests receive SDK errors")

	host.host_event.emit('{"type":"pause"}')
	check(paused and receipts.get(second) == "closed", "pause clears pending requests")
	var hidden: int = sdk.agent_emit("hidden")
	check(host.requests.size() == 3, "hidden event does not reach host")
	sdk.publish("playing", 2, "paused", [{"id": "flap"}, {"id": "wait"}])
	var seq: int = host.published.back().seq
	check(host.published.back().paused, "publish acknowledges pause")
	host.host_event.emit(JSON.stringify({"type": "act", "seq": seq - 1, "id": "wait"}))
	host.host_event.emit(JSON.stringify({"type": "act", "seq": seq, "id": "unknown"}))
	host.host_event.emit(JSON.stringify({"type": "act", "seq": seq, "id": "flap"}))
	host.host_event.emit(JSON.stringify({"type": "act", "seq": seq, "id": "wait"}))
	check(choices.is_empty(), "action waits for resume")
	host.host_event.emit('{"type":"resume"}')
	check(not paused and choices == ["flap"], "only the first current legal action executes")
	host.host_event.emit(JSON.stringify({"type": "agent_result", "id": second, "status": "ok"}))
	await process_frame
	check(receipts.get(second) == "closed" and receipts.get(hidden) == "closed", "late receipts and hidden requests stay closed")
	var cancel_old: Callable = sdk.agent_on_get_context(func(): return {"hp": 1})
	var cancel: Callable = sdk.agent_on_get_context(func(): return {"hp": 2})
	cancel_old.call()
	host.host_event.emit('{"type":"agentContextPullV1","seq":9}')
	await process_frame
	check(host.requests.back().op == "pullResult" and host.requests.back().data.requestId == 9 and
		host.requests.back().data.context.hp == 2, "only the latest provider handles a pull")
	cancel.call()
	check(host.requests.back().op == "registerPull" and not host.requests.back().data.enabled, "unregister")
	var unanswered: int = sdk.agent_emit("unanswered")
	await create_timer(5.1, true, false, true).timeout
	check(receipts.get(unanswered) == "timeout", "missing acknowledgement settles")
	if not failed:
		print("Phub Godot SDK tests passed")
	quit(int(failed))
