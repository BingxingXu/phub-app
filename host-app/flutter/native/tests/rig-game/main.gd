extends Label

var moved := false

func _ready():
    Phub.action.connect(choose)
    Phub.paused.connect(report)
    Phub.resumed.connect(report)
    Phub.agent_init({"version":1, "description":"移动测试"})
    Phub.agent_update_context({"score":0})
    report()
    var reply = await Phub.rig_request({"op":"list"})
    if reply.get("error") == "denied":
        Phub.publish_state({"observation":"向左移动即可得分", "score":0, "rigProof":"task_denied"},
            [{"id":"move_left", "label":"向左"}])

func report():
    if moved:
        Phub.publish_state({"observation":"已向左移动", "score":1, "rigProof":"move_left"})
    else:
        Phub.publish_state({"observation":"向左移动即可得分", "score":0},
            [{"id":"move_left", "label":"向左"}])

func choose(id: String):
    if id == "move_left":
        moved = true
        text = id
