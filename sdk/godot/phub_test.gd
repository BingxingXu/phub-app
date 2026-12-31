# Run in a temporary Godot project with phub.gd next to this file.
extends SceneTree

class StudioHost extends Node:
	signal image_studio_v1
	signal rig_v1
	func rig(raw: String):
		request = {"op":"authorize"} if raw=="authorize" else JSON.parse_string(raw)
	var request := {}
	func open_image_studio(raw: String):
		request = JSON.parse_string(raw)

# Replace the extension boundary only. The SDK still owns framing and correlation.
class RigHarness extends "phub.gd":
	var response := ""
	var requests := []
	var states := []
	var closed := false
	func _exchange(frame: String) -> String:
		if closed:
			return "closed"
		var payload = JSON.parse_string(frame.substr(frame.find(" ") + 1))
		if frame.begins_with("PHUB_PUBLISH "):
			states.append(payload)
			return "ok"
		if frame.begins_with("PHUB_AGENT "):
			requests.append(payload)
			return "ok"
		assert(frame.begins_with("PHUB_RIG "))
		var packet = {"op":"authorize"} if payload.raw == "authorizeAgent" else JSON.parse_string(payload.raw.substr(3))
		var reply := {"ok":true}
		match packet.op:
			"authorize": reply.granted = true
			"run": reply.task = "test"
			"read":
				reply.data = Marshalls.raw_to_base64("中文".to_utf8_buffer())
				reply.end = true
			"resolve": response = packet.result
			"poll":
				reply.events = [{"type":"call","name":"test","call":"a","args":{"x":"hello"}}] if response.is_empty() else [{"type":"done","text":response,"artifacts":[]}]
		_receive(JSON.stringify({"type":"rig_v3","id":payload.id,"result":reply}))
		return "ok"

class WindowHost extends Node:
	signal window_info_v1
	signal companion_areas_v1
	var areas := []
	func set_companion_areas(raw: String):
		areas = JSON.parse_string(raw)

	var automatic := false
	func observe_window(enable: bool):
		automatic = enable

class DebugContextHost extends Node:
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
	var sdk := RigHarness.new()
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
	check((await sdk.rig_request({"op":"authorize"})).error == "unsupported", "editor without extension")
	var live := RigHarness.new()
	root.add_child(live)
	live._rig_available = true
	check((await live.rig_request({"op":"authorize"})).granted,"authorize Rig agent")
	check((await live.rig_read("id","SKILL.md")).text == "中文","read by id")
	var result = await live.rig_request({"op":"run"})
	var answer = await live.rig_wait(result.task,{"test":func(args): return args.x})
	check(answer.text == "hello" and live._rig_pending.is_empty(),"tool result returned")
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
	sdk._host = null
	var absent: int = sdk.set_recent_progress({"percent":10})
	check(not sdk.publish_state({"weather":"rain"}), "no extension, no state")
	sdk._rig_available = true
	var snapshots := []
	sdk.published.connect(func(state): snapshots.append(state))
	check(sdk.publish_state({"weather":"rain","open":false}), "scoreless publication")
	check(sdk.states == [{"publicStateVersion":2.0,"seq":2.0,"paused":false,"actions":[],"weather":"rain","open":false}], "no invented score or phase")
	var choices_v2 := [{"id":"wait","label":"等候","private":"omit"}]
	for bad in [{"seq":4},{"paused":true},{"actions":1},{"publicStateVersion":1},{"nested":[]},{"__proto__":"x"},{"key":"a".repeat(129)}]:
		check(not sdk.publish_state(bad), "invalid public state")
	check(not sdk.publish_state({},choices_v2), "observation required for actions")
	check(not sdk.publish_state({"observation":"rain"},choices_v2+choices_v2), "duplicate action")
	check(sdk.publish_state({"observation":"rain"},choices_v2), "public action")
	check(sdk.states[1].seq==3 and sdk.states[1].actions==[{"id":"wait","label":"等候"}], "no private action metadata")
	check(snapshots.size()==2, "only accepted states reach the scene tree")
	sdk.closed = true
	check(not sdk.publish_state({"weather":"rain"}) and snapshots.size()==2, "closed queue rejects publication")
	var dropped := sdk.agent_update_context({"hp":2})
	await process_frame
	check(receipts.get(dropped)=="closed", "failed exchange settles immediately")
	sdk.closed = false
	var no_pull: Callable = sdk.agent_on_get_context(func(): return {"hp": 1})
	no_pull.call()
	check(sdk.agent_supports_context() and sdk.requests.is_empty(), "debug pull is opt-in")
	var refused: int = sdk.set_recent_progress({"percent":33, "private":"x"})
	var progress_id: int = sdk.set_recent_progress({"current":0,"total":10})
	check(sdk.requests.size()==1 and sdk.requests[0].op=="setRecentProgress" and
		sdk.requests[0].data.total==10 and sdk.requests[0].data.current==0,"recent progress packet")
	sdk._receive(JSON.stringify({"type":"agent_result","id":progress_id,"status":"ok"}))
	await process_frame
	check(receipts.get(absent)=="unsupported" and receipts.get(refused)=="invalid_argument" and
		receipts.get(progress_id)=="ok","progress capability and receipts")
	sdk.requests.clear()
	var host := DebugContextHost.new()
	root.add_child(host)
	sdk._host = host
	check(sdk.agent_supports_context(), "context marker is detected")
	var first: int = sdk.agent_init({"version": 1, "description": "game"})
	var second: int = sdk.agent_update_context({"hp": 1, "playing": true})
	var third: int = sdk.agent_emit("finished", {"context": {"score": 2}, "silent": false})
	check(sdk.requests.size() == 3 and sdk.requests[0].id == first and sdk.requests[1].id == second and
		sdk.requests[2].id == third and sdk.requests[2].data.context.score == 2, "ordered business packets")
	var invalid: int = sdk.agent_update_context({"hp": Vector2.ZERO})
	var nonfinite: int = sdk.agent_emit("bad", {"context": {"hp": NAN}})
	var wrong_key: int = sdk.agent_emit("bad", {&"context": {"hp": 1}})
	var wrong_type: int = sdk.agent_init([])
	var unknown: int = sdk.agent_emit("bad", {"event": "wrong"})
	var too_large: int = sdk.agent_init({"version": 1, "description": "🙂".repeat(9000)})
	check(sdk.requests.size() == 3, "invalid variants and oversized packets never reach plugin")

	sdk._receive(JSON.stringify({"type": "agent_result", "id": third, "status": "accepted"}))
	sdk._receive(JSON.stringify({"type": "agent_result", "id": first, "status": "ok"}))
	sdk._receive(JSON.stringify({"type": "agent_result", "id": third, "status": "busy"}))
	sdk._receive(JSON.stringify({"type": "agent_result", "id": third + 0.5, "status": "busy"}))
	await process_frame
	check(receipts.get(first) == "ok" and receipts.get(third) == "accepted", "match out-of-order receipts once")
	check(receipts.get(invalid) == "invalid_argument" and receipts.get(nonfinite) == "invalid_argument" and
		receipts.get(wrong_key) == "invalid_argument" and receipts.get(wrong_type) == "invalid_argument" and
		receipts.get(unknown) == "invalid_argument" and
		receipts.get(too_large) == "too_large", "invalid requests receive SDK errors")

	sdk._receive('{"type":"pause"}')
	check(paused and receipts.get(second) == "closed", "pause clears pending requests")
	var hidden: int = sdk.agent_emit("hidden")
	check(sdk.requests.size() == 3, "hidden event does not reach host")
	sdk.publish("playing", 2, "paused", [{"id": "flap"}, {"id": "wait"}])
	var seq: int = sdk.states.back().seq
	check(sdk.states.back().paused, "publish acknowledges pause")
	sdk._receive(JSON.stringify({"type": "act", "seq": seq - 1, "id": "wait"}))
	sdk._receive(JSON.stringify({"type": "act", "seq": seq, "id": "unknown"}))
	sdk._receive(JSON.stringify({"type": "act", "seq": seq, "id": "flap"}))
	sdk._receive(JSON.stringify({"type": "act", "seq": seq, "id": "wait"}))
	check(choices.is_empty(), "action waits for resume")
	sdk._receive('{"type":"resume"}')
	check(not paused and choices == ["flap"], "only the first current legal action executes")
	sdk._receive(JSON.stringify({"type": "agent_result", "id": second, "status": "ok"}))
	await process_frame
	check(receipts.get(second) == "closed" and receipts.get(hidden) == "closed", "late receipts and hidden requests stay closed")
	var cancel_old: Callable = sdk.agent_on_get_context(func(): return {"hp": 1})
	var cancel: Callable = sdk.agent_on_get_context(func(): return {"hp": 2})
	cancel_old.call()
	sdk._receive('{"type":"agentContextPullV1","seq":9}')
	await process_frame
	check(sdk.requests.back().op == "pullResult" and sdk.requests.back().data.requestId == 9 and
		sdk.requests.back().data.context.hp == 2, "only the latest provider handles a pull")
	cancel.call()
	check(sdk.requests.back().op == "registerPull" and not sdk.requests.back().data.enabled, "unregister")
	var unanswered: int = sdk.agent_emit("unanswered")
	await create_timer(5.1, true, false, true).timeout
	check(receipts.get(unanswered) == "timeout", "missing acknowledgement settles")
	if not failed:
		print("Phub Godot SDK tests passed")
	quit(int(failed))
