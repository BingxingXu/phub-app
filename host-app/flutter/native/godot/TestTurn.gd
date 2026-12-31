# Offline test only. Not copied into the shipping helper.
extends "PhubGame.gd"

var reports := []
var receipts := []

func tap(point: Vector2) -> void:
    var event := InputEventScreenTouch.new()
    event.pressed = true
    event.position = root.get_visible_rect().size / 2 + point
    root.push_input(event, true)

func start():
    super.start()
    sdk.published.connect(func(state): reports.append(state))
    sdk.agent_result.connect(func(id, status): receipts.append([id,status]))
    await process_frame
    await process_frame
    if not sdk.agent_supports_context() or Engine.has_singleton("PhubGame") or not ClassDB.class_exists("PhubRig"):
        quit(13)
        return
    while receipts.size() < 2:
        await process_frame
    if receipts != [[1,"ok"],[2,"ok"]]:
        quit(14)
        return
    print("PHUB_TEST started")
    while not paused:
        await process_frame
    tap(Vector2.ZERO)
    var attempt = sdk.agent_update_context({"forbidden": true})
    await process_frame
    await process_frame
    if not [attempt, "closed"] in receipts or reports.size() != 2:
        quit(15)
        return
    print("PHUB_TEST paused")
    while paused or receipts.size() < 4:
        await process_frame
    for point in [Vector2.ZERO, Vector2(-206, 0), Vector2(206, 0), Vector2(0, -125), Vector2(0, 125), Vector2.ZERO]:
        var previous := receipts.size()
        tap(point)
        while receipts.size() == previous:
            await process_frame
    var expected := [0,0,0,1,2,3,4,5,0]
    if reports.size() != expected.size():
        quit(16)
        return
    for i in expected.size():
        if reports[i].seq != i+1 or reports[i].score != expected[i] or reports[i].paused != (i==1):
            quit(17)
            return
    if receipts.size() != 10:
        quit(18)
        return
    for i in range(3, 10):
        if receipts[i] != [i+1,"ok"]:
            quit(19)
            return
    var emitted = sdk.agent_emit("game.reset")
    while receipts.size() < 11:
        await process_frame
    if receipts.back() != [emitted,"inactive"]:
        quit(20)
        return
    print("PHUB_TEST complete")
    quit()
