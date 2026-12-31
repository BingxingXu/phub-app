import Foundation

@main
struct CompanionTests {
  static func main() throws {
    let channel = CompanionChannel()
    let request = UUID().uuidString
    func frame(_ row: [String:String]) throws -> String {
      try JSONEncoder().encode(row).base64EncodedString()
    }
    let event = try frame(["id":request, "engine":"cloud", "prompt":"胜利", "persona":"小皮", "role":"test"])
    var complete: ((String?) -> Void)?
    var cancelled = false
    channel.receive(event, start: { row, done in
      precondition(row.engine == "cloud" && row.prompt == "胜利")
      complete = done
      return { cancelled = true }
    }, send: { _ in preconditionFailure("late reply") })
    precondition(complete != nil)
    channel.receive(try frame(["cancel":request]), start: { _,_ in preconditionFailure() },
                    send: { _ in preconditionFailure() })
    precondition(cancelled)
    complete?("已失效")
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let store = MacConversations(account: "first", base: root)
    let role = try store.saveGuestRole(nil, name: "测试", persona: "测试")
    let apps = ReviewedApp.templates.filter { $0.role == .companion }
    precondition(apps.count == 2)
    var legacy = store.preferences
    legacy.systemVoice = "MALE"
    legacy.roles[0].narration = "MALE"
    legacy.retained = [role.id: legacy.roles[0]]
    precondition(legacy.importLegacy())
    precondition(legacy.systemVoice == "NEUTTS" && legacy.roles[0].narration == "NEUTTS")
    precondition(legacy.retained?[role.id]?.narration == "NEUTTS" && !legacy.importLegacy())
    let saved = try store.selectCompanion(["id": role.id, "entryId": "right"], apps: apps)
    precondition(saved["companionRole"] == role.id)
    let reopened = MacConversations(account: "first", base: root)
    precondition(reopened.companionApps(apps).map { $0["roleId"] } == [MacRole.xiaopi.id, role.id])
    let other = MacConversations(account: "second", base: root)
    let board = ReviewedApp("board", "board", "Godot", "published", "", "", .standard, false, [], [:])
    _ = try store.selectCompanion(["id":role.id,"entryId":"board"], apps: apps + [board])
    let original = store.companionPermit
    var changes = 0
    precondition(original == "default" && other.companionAllowed)
    for args: [String:Any] in [[:],["allowed":1],["allowed":"false"]] {
      do { _ = try store.setCompanionAllowed(args) { changes += 1 }; preconditionFailure() }
      catch GuestInputError.invalid {}
    }
    for _ in 0..<2 {
      let result = try store.setCompanionAllowed(["allowed":false]) { changes += 1 }
      precondition(result == ["companionAllowed":false])
    }
    precondition(changes == 1 && !reopened.companionAllowed && other.companionAllowed)
    let enabled = try reopened.setCompanionAllowed(["allowed":true]) { changes += 1 }
    precondition(enabled == ["companionAllowed":true] && changes == 2)
    precondition(store.companionAllowed && store.companionPermit != original)
    precondition(store.companionApps(apps + [board]).map { $0["roleId"] } == [MacRole.xiaopi.id, role.id, role.id])
    precondition(other.companionApps(apps).allSatisfy { $0["roleId"] == MacRole.xiaopi.id })
    for request in [["id":role.id], ["id":role.id,"entryId":"unknown"], ["id":"missing","entryId":"left"]] {
      do { _ = try store.selectCompanion(request, apps: apps); preconditionFailure() }
      catch GuestInputError.invalid {}
    }
    do { _ = try store.selectCompanion(["entryId":"right","id":role.id], apps: [apps[0]]); preconditionFailure() }
    catch GuestInputError.invalid {}
    _ = try store.selectCompanion(["id":role.id], apps: [apps[0]])
    _ = try store.selectCompanion(["id":MacRole.xiaopi.id, "entryId":"right"], apps: apps)
    precondition(store.companionApps(apps).map { $0["roleId"] } == [role.id, MacRole.xiaopi.id])
    print("Companion account and app isolation PASS")
    let player = MacConversations(account:"tables",base:root)
    var create: [String:Any] = ["page":"role.create","action":"save","name":"玩家","prompt":"测试"]
    create["seatSelections"] = ["alpha":"A","beta":"B"]
    _ = try player.localRoles(create)
    let bindings = player.roles[1].seatBindings!
    precondition(bindings["alpha"]?.seat == "A" && bindings["beta"]?.seat == "B")
    create["seatSelections"] = ["alpha":"B","beta":"A"]
    _ = try player.localRoles(create)
    for change in [["seatSelections":["alpha":"A"] as Any],["seatId":"A"],["seatSelections":["left":"A"]]] {
      do { _ = try player.localRoles(create.merging(change) { _, new in new }); preconditionFailure() }
      catch GuestInputError.invalid {}
      catch GuestInputError.seatTaken {}
    }
    let owner = MacConversations.hash("tables")
    let suite = UUID().uuidString
    let defaults = UserDefaults(suiteName:suite)!
    defer { defaults.removePersistentDomain(forName:suite) }
    let records = MacReplays(owner:owner, defaults:defaults, root:root)
    let key = UUID().uuidString
    let final = ["label":"done","recap":"foreign-field"]
    let step: [String:Any] = ["revision":1,"line":"public","seat":"A","remainingInspections":7,"flag":["id":"token","private":"never"],
                              "evidence":["id":"foreign","title":"foreign","description":"other"]]
    let archive: [String:Any] = ["seal":owner, "steps":[[step],[["revision":2,"result":final]]] as [[[String:Any]]],
                               "result":final, "bindings":["A":bindings["alpha"]!.version]]
    let bytes = try JSONSerialization.data(withJSONObject:archive)
    let saves = root.appendingPathComponent("PHub-Game-v1/" + owner)
    for name in ["alpha","beta"] {
      let dir = saves.appendingPathComponent(name)
      try FileManager.default.createDirectory(at:dir,withIntermediateDirectories:true)
      try bytes.write(to:dir.appendingPathComponent(key+".replay"))
      try Data(#"{"release":"1","records":[]}"#.utf8).write(to:dir.appendingPathComponent(key+".active"))
    }
    let items = try records.handle(["action":"list"])["items"] as! [[String:Any]]
    precondition(items.count == 2)
    var ids = [String:String]()
    for item in items {
      let name = item["title"] as! String
      let id = item["id"] as! String
      ids[name] = id
      let request = ["action":"read","id":id]
      let data = try records.handle(request)
      precondition(data["text"] as? String == (name == "alpha" ? "Turn 1 public\nSeen token" : "A　public"))
      precondition((data["evidence"] as? [Int]) == (name == "alpha" ? [0] : []))
      let ending = try records.handle(["action":"read","id":id,"step":2])
      precondition(ending["text"] as? String == (name == "alpha" ? "done\n\nforeign-field" : "done"))
      let offers = try player.replayResult(data,args:request)["offers"] as! [[String:String]]
      precondition(offers.count == (name == "alpha" ? 1 : 0))
    }
    precondition(ids["alpha"] != ids["beta"])
    let recent = try records.handle(["action":"recent"])["items"] as! [[String:Any]]
    precondition(recent.count == 4)
    for row in recent where row["finished"] as? Bool == false {
      let handle = String((row["handle"] as! String).dropFirst(5))
      let resume = try records.handle(["action":"resume","id":handle])
      precondition(resume["entryId"] as? String == row["entryId"] as? String)
    }
    _ = try records.handle(["action":"hide","id":ids["alpha"]!])
    let shown = try records.handle(["action":"recent"])["items"] as! [[String:Any]]
    precondition(shown.count == 2 && shown.allSatisfy { $0["entryId"] as? String == "beta" })
    _ = try records.handle(["action":"restore","id":ids["alpha"]!])
    let restored = try records.handle(["action":"recent"])["items"] as! [[String:Any]]
    precondition(restored.count == 4)
    let left = try records.handle(["action":"delete","id":ids["alpha"]!])["items"] as! [[String:Any]]
    precondition(left.count == 1 && left[0]["title"] as? String == "beta")
    print("Table bindings, identical files, memory offers, resume, hide and deletion PASS")
  }
}
