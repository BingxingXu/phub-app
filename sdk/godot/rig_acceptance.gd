extends CenterContainer
# Only the Run button can start a billable request.
const SKILL := "rig-probe"
const DOC := "---\nname: rig-probe\n---\nCall palette once, then use generate_image once with those colors. Finish with a short English caption."
var status := Label.new()
var preview := TextureRect.new()
var run := Button.new()
var palette_calls := 0
var received_text := false
var task := ""

func report(value: String):
	status.text = value
	print("RigProbe ", value)

func _ready():
	var box := VBoxContainer.new()
	box.add_theme_constant_override("separation", 18)
	add_child(box)
	var title := Label.new()
	title.text = "GODOT   /   RIG"
	title.horizontal_alignment = HORIZONTAL_ALIGNMENT_CENTER
	title.add_theme_font_size_override("font_size", 34)
	box.add_child(title)
	preview.custom_minimum_size = Vector2(400,330)
	preview.expand_mode = TextureRect.EXPAND_IGNORE_SIZE
	preview.stretch_mode = TextureRect.STRETCH_KEEP_ASPECT_CENTERED
	box.add_child(preview)
	status.horizontal_alignment = HORIZONTAL_ALIGNMENT_CENTER
	status.add_theme_font_size_override("font_size",22)
	box.add_child(status)
	run.custom_minimum_size = Vector2(460,70)
	run.text = "Run palette + generate_image"
	run.add_theme_font_size_override("font_size",23)
	run.disabled = true
	run.pressed.connect(submit)
	box.add_child(run)
	report("Connecting")
	await get_tree().create_timer(0.8).timeout
	var grant = await Phub.rig_request({"op":"authorize"})
	if not grant.get("granted",false):
		return report("Authorization: "+grant.get("error","denied"))
	var packet = {"SKILL.md":DOC,"references/color.md":"blue / 青"}
	var saved = await Phub.rig_upload(JSON.stringify(packet).to_utf8_buffer(),SKILL)
	if not saved.ok:
		return report("Install: "+saved.error)
	var read = await Phub.rig_read(SKILL, "references/color.md")
	if read.get("text") != packet["references/color.md"]:
		return report("Read: "+read.get("error","mismatch"))
	# Cancel a pending app callback before dispatch to the model.
	var pending = await Phub.rig_request({"op":"run","skill":SKILL,"prompt":"test","mcp":true,"tools":["probe"]})
	if not pending.ok:
		return report("Start: "+pending.error)
	var callback := false
	var deadline := Time.get_ticks_msec() + 5000
	while Time.get_ticks_msec() < deadline:
		var batch = await Phub.rig_request({"op":"poll","task":pending.task})
		if not batch.ok:
			break
		if batch.events.any(func(e):return e.type=="call" and e.name=="mcp"):
			callback = true
			break
		if batch.events.any(func(e):return e.type in ["error","done"]):
			break
		await get_tree().create_timer(0.05).timeout
	await Phub.rig_request({"op":"cancel","task":pending.task})
	if not callback:
		return report("MCP failed")
	var cancelled = await Phub.rig_wait(pending.task)
	if cancelled.get("error") != "cancelled":
		return report("Cancel failed")
	report("Skill / MCP / cancel passed")
	run.disabled = false

func palette(_args):
	palette_calls += 1
	return {"colors":["indigo","gold"]}

func progress(event):
	if event.type == "tool":
		report(event.name+" / "+event.phase)
	if event.type == "delta":
		received_text = true

func submit():
	if task != "":
		run.disabled = true
		await Phub.rig_request({"op":"cancel","task":task})
		return
	run.disabled = true
	report("Starting")
	var started = await Phub.rig_request({"op":"run","skill":SKILL,"prompt":"Call palette, then generate_image once. Create an origami sailboat on paper waves, using the two colors. Finish with one brief caption.","tools":["palette","generate_image"],"callbacks":[{"name":"palette","description":"Get the two colors","inputSchema":{"type":"object","properties":{}}}],"stream":true,"conversation":"paper"})
	if not started.ok:
		return report("Start: "+started.error)
	task = started.task
	run.text = "Cancel"
	run.disabled = false
	var answer = await Phub.rig_wait(task,{"palette":palette},progress)
	task = ""
	run.disabled = true
	run.text = "Stopped"
	if not answer.ok:
		return report("Run: "+answer.error)
	if palette_calls!=1 or not received_text or answer.text.is_empty() or answer.artifacts.size()!=1:
		return report("Unexpected tool result")
	var bytes := PackedByteArray()
	var key = ""
	while true:
		var chunk = await Phub.rig_request({"op":"preview","id":answer.artifacts[0].id,"preview":key,"offset":bytes.size()})
		if not chunk.ok:
			return report("Preview: "+chunk.error)
		key = chunk.preview
		bytes.append_array(Marshalls.base64_to_raw(chunk.data))
		if chunk.end:
			break
	var image := Image.new()
	if image.load_png_from_buffer(bytes)!=OK:
		return report("Invalid image")
	preview.texture = ImageTexture.create_from_image(image)
	run.text = "Done"
	report("PASS  /  palette + image + stream  /  %d bytes" % answer.artifacts[0].bytes)
