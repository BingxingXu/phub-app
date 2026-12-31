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
    try FileManager.default.createDirectory(at:temp, withIntermediateDirectories:true)
    let staged = temp.appendingPathComponent("test.part")
    try Data("abc".utf8).write(to:staged)
    let digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    precondition(BundledRig.verifyModel(staged, size:3, digest:digest, cancelled:{ false }))
    precondition(!BundledRig.verifyModel(staged, size:3, digest:digest, cancelled:{ true }))
    try Data("def".utf8).write(to:staged)
    precondition(!BundledRig.verifyModel(staged, size:3, digest:digest, cancelled:{ false }))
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
      let bytes = Data([1, 2, 3])
      let token = try store.selectChatImage(role, jpeg: bytes)
      let args = ["attachment": token]
      try rejects(.invalid) { _ = try store.attachment(args, role: "other") }
      let jpeg = try store.attachment(args, role: role)
      precondition(jpeg == bytes)
      store.discardChatImage(token)
      try rejects(.invalid) { _ = try store.attachment(args, role: role) }
    }
    let models = MacConversations(account: "models", base: temp)
    try models.selectLocalModel("qwen", installed: ["qwen"])
    let restoredModels = MacConversations(account: "models", base: temp)
    precondition(restoredModels.preferences.localModel == "qwen")
    try rejects(.unavailable) { try restoredModels.selectLocalModel("apple", installed: ["qwen"]) }
    try restoredModels.selectLocalModel("miniCPM", installed: ["miniCPM"])
    let restoredChoice = MacConversations(account: "models", base: temp)
    precondition(restoredChoice.preferences.localModel == "miniCPM")
    try rejects(.unavailable) { try restoredChoice.selectLocalModel("vision", installed: ["huihui"]) }
    let guest = MacConversations(account: "guest", base: temp)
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
    let latest = try guest.localRoles(["page": "role.edit", "action": "begin", "id": id])
    _ = try guest.localRoles(["page": "roles", "action": "remove", "id": id, "revision": latest["revision"] as! String])
    precondition(guest.roles.count == 1)
    let a = try guest.saveGuestRole(nil, name: "  本地  ", persona: "  说话简洁  ")
    let b = try guest.saveGuestRole(nil, name: "本地", persona: "在山上")
    precondition(a.id != b.id && a.id.hasPrefix("local:"))
    precondition(a.name == "本地" && a.persona == "说话简洁")
    try guest.update { $0.experiences = [.init(id:"test",game:"game",role:a.id,text:"before",approved:true)] }
    let revoke: [String:Any] = ["page":"role.edit","action":"writeMemory","id":a.id,
                               "memory":"test","expectedApproval":true,"expectedText":"before",
                               "text":"before","approved":false]
    _ = try guest.localRoles(revoke)
    try rejects(.invalid) { _ = try guest.localRoles(revoke) }
    try rejects(.invalid) { _ = try guest.localRoles(revoke.merging(["id":b.id, "expectedApproval":false]) { _, v in v }) }
    let after = guest.roleData(role:a, engine:"local", includeMemories:true)
    precondition((after["memories"] as? [String]) == [])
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
    for i in again.preferences.roles.count..<MacConversations.guestRoleLimit {
      try again.saveGuestRole(nil, name: "角色\(i)", persona: "边界测试")
    }
    try rejects(.unavailable) { try again.saveGuestRole(nil, name: "超限", persona: "边界测试") }
    try again.saveGuestRole(b.id, name: "仍能编辑", persona: "边界测试")
    try again.applyGuestSettings(["voice": false])
    let final = MacConversations(account: "guest", base: temp)
    precondition(final.roles.count == 33 && !final.roles.contains(where: { $0.id == a.id }))
    precondition(!final.preferences.voice && final.roles[1].name == "仍能编辑")
    let card: [String: Any] = ["id": "public.one", "name": "海风", "prompt": "设定", "scenario":"原始场景",
                               "tags": ["海"], "greeting": "欢迎"]
    let market = MacConversations(account:"defaults", base:temp)
    try market.installCard(card)
    let initial = try market.localRoles(["page":"role.edit","action":"begin","id":"public.one"])
    _ = try market.localRoles(["page":"roles","action":"remove","id":"public.one",
        "reset":false,"revision":initial["revision"] as! String])
    let refreshed = MacConversations(account:"defaults", base:temp)
    try refreshed.installCard(["id":"public.one","name":"新海风","greeting":"新开场","prompt":"新设定"])
    precondition(refreshed.roles.last?.name == "新海风" && refreshed.roles.last?.greeting == "新开场")
    try final.installCard(card)
    let installedData = final.roleData(role:final.roles.last!,engine:"local",includeMemories:true)
    precondition(installedData["original"] as? String == "设定" && installedData["prompt"] as? String == "")
    precondition(installedData["scenario"] as? String == "原始场景" && installedData["scenarioEdit"] as? String == "")
    precondition(final.owns("guest") && !final.owns("other-account"))
    try final.installCard(card)
    precondition(final.roles.count == 34)
    try rejects(.invalid) { try final.installCard(["id": "local:one", "name": "冒名"]) }
    let editCard = try final.localRoles(["page": "role.edit", "action": "begin", "id": "public.one"])
    precondition(editCard["scenario"] as? String == "原始场景")
    _ = try final.localRoles(["page": "role.edit", "action": "save", "id": "public.one","scenario":"私密场景",
      "name": "个性化", "prompt": "修改", "greeting": "欢迎回来", "revision": editCard["revision"] as! String])
    let entries = try final.localRoles(["page": "roles", "action": "list"])["rows"] as! [[String: Any]]
    let installed = entries.last!
    precondition(installed["greeting"] as? String == "欢迎回来")
    _ = try final.localRoles(["page": "roles", "action": "remove", "id": "public.one",
                              "reset": false, "revision": installed["revision"] as! String])
    let reload = MacConversations(account: "guest", base: temp)
    try reload.installCard(card)
    precondition(reload.roles.last?.name == "个性化" && reload.roles.last?.original == "设定")
    let editedData = reload.roleData(role:reload.roles.last!,engine:"local",includeMemories:true)
    precondition(editedData["prompt"] as? String == "修改" && editedData["scenarioEdit"] as? String == "私密场景")
    precondition(editedData["scenario"] as? String == "原始场景" && editedData["history"] == nil)
    let draftAgain = try reload.localRoles(["page":"role.edit","action":"begin","id":"public.one"])
    _ = try reload.localRoles(["page":"role.edit","action":"save","id":"public.one","scenario":"","prompt":" ",
                              "name":"个性化","revision":draftAgain["revision"] as! String])
    let reset = reload.roleData(role:reload.roles.last!,engine:"local",includeMemories:true)
    precondition(reset["prompt"] as? String == "" && reset["original"] as? String == "设定")
    precondition(reset["scenarioEdit"] as? String == "" && reset["scenario"] as? String == "原始场景")
    print("Guest roles: create/edit/reopen/switch/delete, model selection, attachment scope, limits and settings passed")
  }
}
