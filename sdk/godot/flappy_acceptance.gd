extends Node

var phase := "menu"
var _context_enabled := false
var _configured := false
var _init_request := 0

func _ready():
	process_mode = PROCESS_MODE_ALWAYS
	_context_enabled = Phub.agent_supports_context()
	if _context_enabled:
		Phub.agent_result.connect(on_agent_result)
		Phub.resumed.connect(report)
		configure_agent()
	Phub.paused.connect(func(): report(false))
	Phub.action.connect(apply_choice)
	SignalBusGd.start_game_singal.connect(func(): change("playing"))
	SignalBusGd.died_signal.connect(func(): change("end"))
	SignalBusGd.score_signal.connect(scored)
	report.call_deferred()
	get_tree().node_added.connect(func(node):
		if node.name == "StartMenu" and phase != "menu":
			change.call_deferred("menu"))

func configure_agent():
	if _context_enabled and not _configured and _init_request == 0:
		_init_request = Phub.agent_init({"version": 1,
			"description": "通过轻触屏幕让小鸟向上飞，松开后自然下落。",
			"rules": "穿过障碍得分，碰到障碍或地面时本局结束。"})

func on_agent_result(id: int, status: String):
	if id == _init_request:
		_configured = status == "ok"
		_init_request = 0
	print("Phub acceptance agent request ", id, " ", status)

func change(value):
	var changed: bool = phase != value
	phase = value
	if _context_enabled and changed and phase in ["menu", "playing"]:
		Phub.agent_update_context({})
	report()
	if _context_enabled and changed and phase == "end":
		Phub.agent_emit("本局结束，得分 %d" % GameManagerGd.now_score)

func scored(_score):
	report()
	if _context_enabled and phase == "playing":
		Phub.agent_emit("穿过障碍，得分 %d" % GameManagerGd.now_score, {"silent": true})

func report(sync_context: bool = true):
	var choices := []
	var observation := ""
	match phase:
		"menu":
			choices = [{"id":"start","label":"开始飞行"}]
			observation = "准备开始游戏"
		"playing":
			var bird = get_tree().get_first_node_in_group("bird")
			if not bird:
				return
			observation = "高度坐标%d，向下速度%d，地面在下方，避免坠地" % [bird.position.y, bird.velocity.y]
			choices = [{"id":"flap","label":"向上飞一次"},{"id":"wait","label":"保持滑行"}]
		"end":
			choices = [{"id":"retry","label":"返回开始界面"}]
			observation = "本局已经结束"
	if _context_enabled and sync_context:
		configure_agent()
		Phub.agent_update_context({"阶段": phase, "得分": GameManagerGd.now_score})
	# Keep the original public observation and legal actions available for native decisions.
	Phub.publish(phase, GameManagerGd.now_score, observation, choices)

func apply_choice(id):
	match id:
		"start":
			get_tree().current_scene.get_node("Menus/StartMenu")._on_start_button_pressed()
		"retry":
			GameManagerGd.restart_game()
		"flap":
			for down in [true, false]:
				var event := InputEventAction.new()
				event.action = "flap"
				event.pressed = down
				Input.parse_input_event(event)
	print("Phub acceptance applied ", id)
