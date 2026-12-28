import Foundation

// Runs on macOS using the very same role and settings code compiled into iOS.
// No Flutter, iPhone runtime, synthetic model replies or user history required.
@main
struct GuestRolesSmoke {
  private static func rejects(_ expected: GuestInputError, _ body: () throws -> Void) throws {
    do { try body(); fatalError("unexpectedly accepted invalid mutation") }
    catch let error as GuestInputError { precondition(error == expected) }
  }

  static func main() throws {
    let temp = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: temp) }
    do {
      func dictionary(_ action: String, owner: String = "guest", csv: Data? = nil) throws -> (Bool, Data?) {
        try HostLexicon.settings(owner: owner, action: action, enabled: true, csv: csv, root: temp)
      }
      let words = Data("加油,稳住".utf8)
      let installed = try dictionary("install", csv: words)
      precondition(!installed.0 && installed.1 == words)
      let other = try dictionary("read", owner: "other")
      precondition(!other.0 && other.1 == nil)
      try rejects(.invalid) { _ = try dictionary("install", csv: Data(count: HostLexicon.limit + 1)) }
      let active = try dictionary("set")
      precondition(active.0 && active.1 == words)
      let removed = try dictionary("remove")
      precondition(removed.0 && removed.1 == nil)
    }
    let suite = UUID().uuidString
    let defaults = UserDefaults(suiteName: suite)!
    defer { defaults.removePersistentDomain(forName: suite) }
    do {
      let visits = HostVisits(owner: "guest", defaults: defaults)
      visits.record("phaser-stars", instance:"first")
      let list = ["action":"list"]
      let first = try visits.handle(list)["items"] as! [[String:Any]]
      let handle = first[0]["handle"] as! String
      let resumed = HostVisits(owner: "guest", defaults: defaults)
      let item = try resumed.handle(["action":"resolve", "handle":handle])
      precondition(item["entryId"] as? String == "phaser-stars")
      let other = HostVisits(owner: "other", defaults: defaults)
      try rejects(.unavailable) { _ = try other.handle(["action":"resolve", "handle":handle]) }
      func status() throws -> [String:Int]? {
        let items = try resumed.handle(list)["items"] as! [[String:Any]]
        precondition(items[0]["time"] as? Int64 == first[0]["time"] as? Int64)
        return items[0]["progress"] as? [String:Int]
      }
      for bad in ["", "p101", "p01", "p-1", "p2.5", "r2/1", "r1/0", "r0/2147483648", "r1/2/3", "p23\n", "c1"] {
        precondition(!visits.update("phaser-stars", instance:"first", frame:bad))
      }
      precondition(!other.update("phaser-stars", instance:"first", frame:"p99"))
      precondition(visits.update("phaser-stars", instance:"first", frame:"r0/10"))
      let fraction = try status()
      precondition(fraction == ["current":0,"total":10])
      precondition(visits.update("phaser-stars", instance:"first", frame:"p47"))
      let percentage = try status()
      precondition(percentage == ["percent":47])
      precondition(visits.update("phaser-stars", instance:"first", frame:"c"))
      let cleared = try status()
      precondition(cleared == nil)
      visits.record("phaser-stars", instance:"second", frame:"p0")
      precondition(!visits.update("phaser-stars", instance:"first", frame:"p99"))
      try rejects(.unavailable) { _ = try resumed.handle(["action":"hide", "handle":handle]) }
      let rows = try resumed.handle(list)["items"] as! [[String:Any]]
      precondition(rows.count == 1 && rows[0]["progress"] as? [String:Int] == ["percent":0])
      _ = try visits.handle(["action":"hide", "handle":rows[0]["handle"] as! String])
      precondition(!visits.update("phaser-stars", instance:"second", frame:"p88"))
      let empty = try resumed.handle(list)["items"] as! [[String:Any]]
      precondition(empty.isEmpty)
    }
    let theme = ["page": "profile.appearance", "action": "set", "value": "dark"]
    _ = try HostPreferences.handle(theme, defaults: defaults)
    precondition(HostPreferences.value("profile.appearance", defaults: defaults) == "dark")
    try rejects(.invalid) {
      _ = try HostPreferences.handle(["page": "profile.language", "action": "set", "value": "dark"], defaults: defaults)
    }
    do {
      let store = MacConversations(account: "photos", base: temp)
      let role = MacRole.xiaopi.id
      let thread = try store.newThread(role)
      let bytes = Data([1, 2, 3])
      let token = try store.selectChatImage(role, thread: thread, jpeg: bytes)
      let args = ["attachment": token]
      try rejects(.invalid) { _ = try store.attachment(args, role: role, thread: nil) }
      let jpeg = try store.attachment(args, role: role, thread: thread)
      precondition(jpeg == bytes)
      try store.append(role, thread: thread, question: "图片", answer: "回复", image: jpeg)
      store.discardChatImage(token)
      try rejects(.invalid) { _ = try store.attachment(args, role: role, thread: thread) }
      let saved = MacConversations(account: "photos", base: temp)
      let rows = try saved.history(role, thread: thread, limit: 2)
      precondition(rows[1]["image"] == nil)
      let query = ["image": rows[0]["image"]!]
      try rejects(.invalid) { _ = try saved.storedChatImage(query, role: role, thread: nil) }
      let photo = try saved.storedChatImage(query, role: role, thread: thread)
      precondition(photo == bytes)
      try saved.clear(role, thread: thread)
    }
    let models = MacConversations(account: "models", base: temp)
    precondition(models.localModel(apple: true, qwen: true) == "apple")
    try models.selectLocalModel("qwen", apple: true, qwen: true)
    let restoredModels = MacConversations(account: "models", base: temp)
    precondition(restoredModels.localModel(apple: true, qwen: false) == "apple")
    precondition(restoredModels.localModel(apple: true, qwen: true) == "qwen")
    try rejects(.unavailable) { try restoredModels.selectLocalModel("apple", apple: false, qwen: true) }
    try restoredModels.selectLocalModel("miniCPM", apple: true, qwen: true, installed: ["miniCPM"])
    let restoredChoice = MacConversations(account: "models", base: temp)
    precondition(restoredChoice.localModel(apple: true, qwen: true, installed: ["miniCPM"]) == "miniCPM")
    precondition(restoredChoice.localModel(apple: false, qwen: false, installed: ["huihui"]) == "huihui")
    try rejects(.unavailable) {
      try restoredChoice.selectLocalModel("vision", apple: true, qwen: true, installed: ["huihui"])
    }
    let guest = MacConversations(account: "guest", base: temp)
    precondition(guest.localModel(apple: true, qwen: true) == "apple")
    let scene = try MacConversations.scene(["scene": "  海边  "])
    precondition(scene == "海边")
    try rejects(.invalid) {
      _ = try MacConversations.scene(["scene": String(repeating: "🌙", count: 2001)])
    }
    let builtin = MacRole.xiaopi.id
    try rejects(.invalid) { _ = try guest.localRoles(["page": "role.edit", "action": "begin", "id": builtin]) }
    _ = try guest.localRoles(["page": "role.create", "action": "save", "name": "测试", "prompt": "原始"])
    let rows = try guest.localRoles(["page": "roles", "action": "list"])["rows"] as! [[String: Any]]
    precondition(rows.count == 2 && rows[1]["prompt"] == nil)
    let id = rows[1]["id"] as! String
    let draft = try guest.localRoles(["page": "role.edit", "action": "begin", "id": id])
    let revision = draft["revision"] as! String
    precondition(draft["prompt"] as? String == "原始")
    let token = guest.selectRolePhoto(Data([1, 2, 3]), role: id)
    try rejects(.invalid) {
      _ = try guest.localRoles(["page": "role.create", "action": "save", "name": "其他", "prompt": "",
                                "photo": "set", "selection": token])
    }
    _ = try guest.localRoles(["page": "role.edit", "action": "save", "id": id,
                              "revision": revision, "name": "测试", "prompt": "更新", "photo": "set", "selection": token])
    let savedImage = MacConversations(account: "guest", base: temp).roles.last?.photo
    precondition(savedImage == Data([1, 2, 3]))
    try rejects(.invalid) {
      _ = try guest.localRoles(["page": "roles", "action": "remove", "id": id, "revision": revision])
    }
    try guest.append(id, question: "历史", answer: "保留")
    let secondaryThread = try guest.newThread(id)
    try guest.append(id, thread: secondaryThread, question: "临时", answer: "清除")
    let latest = try guest.localRoles(["page": "role.edit", "action": "begin", "id": id])
    _ = try guest.localRoles(["page": "roles", "action": "remove", "id": id, "revision": latest["revision"] as! String])
    precondition(guest.roles.count == 1)
    let reopened = MacConversations(account: "guest", base: temp)
    let archives = reopened.allConversations()
    precondition(archives.count == 2 && archives.allSatisfy { $0["role"] == nil && $0["thread"] == nil })
    for var row in archives {
      let restore = row["text"] as? String == "保留"
      row["role"] = builtin
      let moved = try reopened.changeArchive(row, restore: restore)
      if restore {
        let restored = try reopened.history(builtin, thread: moved, limit: 2)
        precondition(restored.last?["text"] == "保留")
        try reopened.clear(builtin, thread: moved)
      }
      try rejects(.invalid) { _ = try reopened.changeArchive(row, restore: restore) }
    }
    precondition(reopened.allConversations().isEmpty)
    let a = try guest.saveGuestRole(nil, name: "  本地  ", persona: "  说话简洁  ")
    let b = try guest.saveGuestRole(nil, name: "本地", persona: "在山上")
    precondition(a.id != b.id && a.id.hasPrefix("local:"))
    precondition(a.name == "本地" && a.persona == "说话简洁")
    try guest.append(a.id, question: "第一问", answer: "第一个角色")
    try guest.append(b.id, question: "第二问", answer: "第二个角色")
    try guest.append(builtin, question: "谁？", answer: "小皮")
    let thread = try guest.newThread(a.id)
    try guest.append(a.id, thread: thread, question: "独立", answer: "单独回复")
    let edited = try guest.saveGuestRole(a.id, name: "改名", persona: String(repeating: "甲", count: 512))
    precondition(edited.id == a.id && edited.description.count == 60)
    try guest.applyGuestSettings(["engine": "local", "voice": true])
    try rejects(.unavailable) { try guest.applyGuestSettings(["engine": "cloud", "voice": false]) }
    for invalid in [[:], ["voice": 1], ["voice": "yes"], ["modelURL": "example"], ["engine": "x"]] as [[String: Any]] {
      try rejects(.invalid) { try guest.applyGuestSettings(invalid) }
    }
    let again = MacConversations(account: "guest", base: temp)
    let other = MacConversations(account: "different", base: temp)
    precondition(again.preferences.voice && again.preferences.engine == "local")
    precondition(again.roles.map(\.id) == [builtin, a.id, b.id])
    precondition(again.roles[1].name == "改名" && !again.roles[1].summary.keys.contains("persona"))
    precondition(other.preferences.roles.isEmpty && !other.preferences.voice)
    let otherHistory = try other.history(a.id, limit: 50)
    precondition(otherHistory.isEmpty)
    for (id, expected) in [(a.id, "第一个角色"), (b.id, "第二个角色"), (builtin, "小皮"), (a.id, "第一个角色")] {
      let rows = try again.history(id, limit: 50)
      precondition(rows.count == 2 && rows.last?["text"] == expected)
    }
    let separate = try again.history(a.id, thread: thread, limit: 2)
    precondition(separate.last?["text"] == "单独回复")
    precondition(again.summaries(again.roles).count == 4)
    do {
      try again.clear(b.id, thread: thread)
      fatalError("another role accepted the thread")
    } catch is MacConversations.InvalidThread {}
    try rejects(.invalid) { try again.removeGuestRole(builtin) }
    for id in [builtin, "local:missing"] {
      try rejects(.invalid) { try again.saveGuestRole(id, name: "不允许", persona: "改写") }
    }
    for (name, persona) in [(" ", "A"), (String(repeating: "A", count: 65), "B"),
                            ("B", String(repeating: "A", count: 2001))] {
      try rejects(.invalid) { try again.saveGuestRole(nil, name: name, persona: persona) }
    }
    try again.removeGuestRole(a.id)
    try rejects(.invalid) { try again.removeGuestRole(a.id) }
    do {
      _ = try again.history(a.id, thread: thread, limit: 2)
      fatalError("removed thread reopened")
    } catch is MacConversations.InvalidThread {}
    let removed = try again.history(a.id, limit: 50)
    let retained = try again.history(b.id, limit: 50)
    precondition(removed.isEmpty && retained.last?["text"] == "第二个角色")
    for i in again.preferences.roles.count..<MacConversations.guestRoleLimit {
      try again.saveGuestRole(nil, name: "角色\(i)", persona: "边界测试")
    }
    try rejects(.unavailable) { try again.saveGuestRole(nil, name: "超限", persona: "边界测试") }
    try again.saveGuestRole(b.id, name: "仍能编辑", persona: "边界测试")
    try again.applyGuestSettings(["voice": false])
    let final = MacConversations(account: "guest", base: temp)
    precondition(final.roles.count == 33 && !final.roles.contains(where: { $0.id == a.id }))
    precondition(!final.preferences.voice && final.roles[1].name == "仍能编辑")
    let card: [String: Any] = ["id": "public.one", "name": "海风", "prompt": "设定",
                               "tags": ["海"], "greeting": "欢迎"]
    try final.installCard(card)
    try final.installCard(card)
    precondition(final.roles.count == 34)
    try rejects(.invalid) { try final.installCard(["id": "local:one", "name": "冒名"]) }
    let editCard = try final.localRoles(["page": "role.edit", "action": "begin", "id": "public.one"])
    _ = try final.localRoles(["page": "role.edit", "action": "save", "id": "public.one",
      "name": "个性化", "prompt": "修改", "greeting": "欢迎回来", "revision": editCard["revision"] as! String])
    try final.append("public.one", question: "你好", answer: "旧记录")
    let entries = try final.localRoles(["page": "roles", "action": "list"])["rows"] as! [[String: Any]]
    let installed = entries.last!
    precondition(installed["greeting"] as? String == "欢迎回来")
    _ = try final.localRoles(["page": "roles", "action": "remove", "id": "public.one",
                              "reset": false, "revision": installed["revision"] as! String])
    let reload = MacConversations(account: "guest", base: temp)
    precondition(reload.allConversations().contains { $0["role"] == nil && $0["text"] as? String == "旧记录" })
    try reload.installCard(card)
    precondition(reload.roles.last?.name == "个性化" && reload.roles.last?.original == "设定")
    let restored = try reload.history("public.one", limit: 2)
    precondition(restored.last?["text"] == "旧记录")
    print("Guest roles: create/edit/reopen/switch/delete, independent thread isolation, limits and settings passed")
  }
}
