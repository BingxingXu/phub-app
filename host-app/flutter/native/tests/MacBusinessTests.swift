// swiftc native/distribution/{ReviewedApp,generated/Catalog}.swift macos/Runner/{MacAccount,MacConversations,MacReplays}.swift native/tests/MacBusinessTests.swift -o build/MacBusinessTests
import Foundation

private final class FakeVoice: ChatVoiceOutput {
  private(set) var spoken = ""
  private(set) var stops = 0
  var finish: ChatVoice.Completion?
  func play(_ text: String, completion: @escaping ChatVoice.Completion) {
    spoken = text
    finish = completion
  }
  func stop() {
    stops += 1
    finish?(.success(true)) // An already queued callback can race with stop.
  }
}

@main
private struct MacBusinessTests {
  static func testPublicGame(_ base: URL) throws {
    let owner = MacConversations.hash("guest")
    let root = base.appendingPathComponent("PHub-Game-v1/\(owner)/silent-seven")
    let manager = FileManager.default
    try manager.createDirectory(at: root, withIntermediateDirectories: true)
    let final: [String: Any] = ["label": "真相大白", "summary":"公开结果 D → A，结案说明", "votes": ["A":"C", "B":"A", "C":"A", "D":"A"],
      "counts": ["A":3, "B":0, "C":1], "unresolved": [], "reveal": "结案说明"]
    var steps = (1...8).map { i -> [[String: Any]] in
      var event: [String: Any] = ["kind":"statement", "revision":i, "line":"发言", "seat":"A"]
      if i == 1 { event["summary"] = "公开摘要"; event["highlight"] = true; event["private"] = "隐藏" }
      if i == 4 { event["evidence"] = ["id":"E1", "title":"照片", "description":"公开线索"] }
      return [event]
    }
    steps.append([["kind":"vote", "revision":9, "result":final]])
    let archive: [String: Any] = ["seal":owner, "steps":steps, "result":final]
    let data = try JSONSerialization.data(withJSONObject: archive)
    let file = root.appendingPathComponent(UUID().uuidString + ".replay")
    try data.write(to: file)
    try data.write(to: root.appendingPathComponent(UUID().uuidString + ".active"))
    try manager.createSymbolicLink(at: root.appendingPathComponent(UUID().uuidString + ".replay"),
                                   withDestinationURL: file)
    let list = ["action":"list"]
    let suite = UUID().uuidString
    let defaults = UserDefaults(suiteName: suite)!
    defer { defaults.removePersistentDomain(forName: suite) }
    let store = MacReplays(owner: owner, defaults: defaults, root: base)
    let items = try store.handle(list)["items"] as! [[String: Any]]
    precondition(items.count == 1 && items[0]["hasMemories"] as? Bool == false)
    let token = items[0]["id"] as! String
    func read(_ step: Int) throws -> String {
      let row = try store.handle(["action":"read", "id":token, "step":step])
      precondition(row["evidence"] as? [Int] == [0,3])
      return row["text"] as! String
    }
    let opening = try read(0), evidence = try read(3), ending = try read(9)
    precondition(opening == "公开摘要" && evidence.contains("公开线索") && ending == "公开结果 D → A，结案说明")
    let other = MacReplays(owner: MacConversations.hash("other"), root: base)
    let hidden = try other.handle(list)["items"] as! [[String: Any]]
    precondition(hidden.isEmpty)
    let visible = try store.handle(["action":"recent"])["items"] as! [[String:Any]]
    precondition(visible.first?["handle"] as? String == "game:" + token)
    let full = try store.handle(["action":"replay","id":token])["text"] as! String
    precondition(full.contains("结案说明") && full.contains("第 4 步"))
    _ = try store.handle(["action":"hide","id":token])
    let recent = try store.handle(["action":"recent"])["items"] as! [[String:Any]]
    do { _ = try store.handle(["action":"replay","id":token]); preconditionFailure("stale recent handle") }
    catch MacReplays.Failure.unavailable {}
    let retained = try read(9)
    precondition(recent.isEmpty && retained == ending)
    let activeID = UUID().uuidString
    let save = root.appendingPathComponent(activeID + ".active")
    let state: [String:Any] = ["release":"1", "records":[["revision":1]], "pending":["choices":"private"]]
    try JSONSerialization.data(withJSONObject: state).write(to: save)
    let games = try store.handle(["action":"recent"])["items"] as! [[String:Any]]
    precondition(games.count == 1 && games[0]["steps"] as? Int == 1 && !games.description.contains("private"))
    let target = String((games[0]["handle"] as! String).dropFirst(5))
    let resume = try store.handle(["action":"resume","id":target])
    precondition(resume["selection"] as? String == activeID + " " + target)
    do { _ = try store.handle(["action":"delete","id":target]); preconditionFailure("active save deleted") }
    catch MacReplays.Failure.unavailable {}
    let delete = ["action":"delete", "id":token]
    var replacement = archive
    replacement["watch"] = true
    try JSONSerialization.data(withJSONObject: replacement).write(to: file)
    do { _ = try store.handle(delete); preconditionFailure("stale delete") }
    catch MacReplays.Failure.unavailable {}
    try data.write(to: file)
    let next = try store.handle(delete)["items"] as! [[String: Any]]
    precondition(next.isEmpty && !manager.fileExists(atPath: file.path))
  }

  static func testReplay(_ base: URL) throws {
    let app = MacConversations(account: "voice-owner", base: base)
    let other = MacConversations(account: "voice-other", base: base)
    let role = MacRole.xiaopi.id
    let card = MacRole(id: "local:" + UUID().uuidString, name: "本地", description: "", persona: "本地")
    try app.update { $0.roles.append(card) }
    let thread = try app.newThread(role)
    let original = "完整回复 café  "
    try app.append(role, question: "用户消息", answer: original)
    try app.append(role, thread: thread, question: "询问", answer: "独立会话")
    let home = ["role": role, "text": original]
    let branch = ["role": role, "thread": thread, "text": "独立会话"]
    let user = ["role": role, "text": "询问", "thread": thread]
    let shared = try app.storedMessage(user, author: "user")
    precondition(shared == "询问")
    for (store, author) in [(app,"assistant"), (app,"system"), (other,"user")] {
      do { _ = try store.storedMessage(user, author: author); preconditionFailure("unexpected share") }
      catch ChatVoiceError.invalid {}
    }
    let heard = try app.replayMessage(branch)
    precondition(heard == "独立会话")
    func denied(_ store: MacConversations, _ args: [String: Any]) throws {
      do { _ = try store.replayMessage(args); preconditionFailure("untrusted voice input") }
      catch ChatVoiceError.invalid {}
    }
    for text in ["用户消息", "", "完整回复", "完整回复 café", "完整回复 cafe\u{301}  ", "独立会话", "当前分数是 7 分。"] {
      try denied(app, ["role":role, "text":text])
    }
    for bad in ["", NSNull(), 1, UUID().uuidString, thread] as [Any] {
      try denied(app, ["role":role, "text":original, "thread":bad])
    }
    try denied(app, ["role":card.id, "text":original])
    try denied(other, home)

    let events = NotificationCenter()
    let resign = Notification.Name("resign")
    var outputs = [FakeVoice]()
    var results = [Result<Bool, ChatVoiceError>]()
    var speech: ChatVoice? = ChatVoice {
      let next = FakeVoice()
      outputs.append(next)
      return next
    }
    do {
      let sample = FakeVoice()
      let settings = ChatVoice { sample }
      let selected = try settings.settings(["action":"select", "id":"default"], store: app, foreground: true, busy: false)
      precondition(selected["mode"] as? String == "default")
      let start = try settings.settings(["action":"preview"], store: app, foreground: true, busy: false)
      precondition(start["playing"] as? Bool == true)
      let stop = try settings.settings(["action":"stop"], store: app, foreground: true, busy: false)
      precondition(stop["playing"] as? Bool == false && sample.stops == 1)
      do {
        _ = try settings.settings(["action":"select", "id":"injected"], store: app, foreground: true, busy: false)
        preconditionFailure("unknown voice")
      } catch ChatVoiceError.invalid {}
    }
    speech!.stopOn([resign], center: events)
    func request(_ args: [String: Any], foreground: Bool = true, busy: Bool = false) throws {
      try speech!.replay(args, store: app, foreground: foreground, busy: busy) { results.append($0) }
    }
    do { try request(home, foreground: false); preconditionFailure("background replay") }
    catch ChatVoiceError.foregroundRequired {}
    do { try request(home, busy: true); preconditionFailure("overlapping send") }
    catch ChatVoiceError.busy {}
    precondition(outputs.isEmpty)
    try request(home)
    precondition(results.isEmpty && outputs[0].spoken == original)
    try request(branch)
    precondition(results == [.success(false)] && outputs[0].stops == 1)
    outputs[0].finish?(.success(true))
    precondition(results.count == 1 && outputs[1].spoken == "独立会话")
    outputs[1].finish?(.success(true))
    outputs[1].finish?(.success(false))
    precondition(results == [.success(false), .success(true)])
    try request(home)
    events.post(name: resign, object: nil)
    outputs[2].finish?(.success(true))
    precondition(outputs[2].stops == 1 && results.count == 3 && results.last == .success(false))
    let pending = speech!.generation
    speech!.stop()
    speech!.automatic("迟到回复", since: pending, enabled: true, foreground: true)
    speech!.automatic("禁用回复", since: speech!.generation, enabled: false, foreground: true)
    speech!.automatic("后台回复", since: speech!.generation, enabled: true, foreground: false)
    precondition(outputs.count == 3 && !app.preferences.voice)
    try app.update { $0.voice = true }
    speech!.automatic("自动朗读", since: speech!.generation, enabled: app.preferences.voice, foreground: true)
    try request(home)
    precondition(outputs[3].stops == 1 && outputs[4].spoken == original)
    outputs[4].finish?(.failure(.unavailable))
    precondition(results.count == 4 && results.last == .failure(.unavailable))
    try request(home)
    speech!.stop()
    speech!.stop()
    precondition(results.count == 5 && results.last == .success(false))
    try request(home)
    speech = nil
    outputs[6].finish?(.success(true))
    precondition(results.count == 6 && results.last == .success(false) && outputs[6].stops == 1)
    precondition(app.preferences.voice)
    let replacing = ChatVoice { FakeVoice() }
    var cancelled = 0
    try replacing.replay(home, store: app, foreground: true, busy: false) { [weak replacing] result in
      precondition(result == .success(false))
      cancelled += 1
      replacing?.stop()
    }
    try replacing.replay(branch, store: app, foreground: true, busy: false) { result in
      precondition(result == .success(false))
      cancelled += 1
    }
    precondition(cancelled == 2)
    try app.clear(role, thread: thread)
    try denied(app, branch)
    for i in 0..<100 { try app.append(role, question: "新消息", answer: String(i)) }
    try denied(app, home)
    let clips = ChatVoice()
    var download: ((Data?) -> Void)?
    var finishes = 0
    clips.preview(fetch: { download = $0 }) { result in
      guard case .success(false) = result else { fatalError("late recording started") }
      finishes += 1
    }
    clips.stop()
    download?(Data(repeating: 0, count: 48000))
    precondition(finishes == 1)
    func reference(_ size: Int) throws -> Data {
      try JSONSerialization.data(withJSONObject: ["text": "参考", "pcm": Data(repeating: 0, count: size).base64EncodedString()])
    }
    for size in [47998, 48000, 48001, 720000, 720002] {
      let result = MacAccount.referencePCM(try reference(size))
      precondition((result != nil) == (size == 48000 || size == 720000))
    }
    print("Voice replay: stored assistant only, scope, exact bytes, 200-row bound, replacement, cancel, late callbacks and disposal passed")
  }

  static func rejected(_ attempt: () throws -> Void) throws {
    do { try attempt(); preconditionFailure("unexpected thread access") }
    catch is MacConversations.InvalidThread {}
  }

  static func testThreads(_ base: URL) throws {
    let app = MacConversations(account: "thread-owner", base: base)
    let other = MacConversations(account: "thread-other", base: base)
    let role = MacRole.xiaopi.id
    let card = MacRole(id: "local:" + UUID().uuidString, name: "新角色", description: "", persona: "本地")
    try app.update { $0.roles.append(card) }
    // A real v1 home file must remain byte-for-byte unchanged on thread writes.
    let original = base.appendingPathComponent("PHub/Chat-v1")
      .appendingPathComponent(MacConversations.hash("thread-owner"))
      .appendingPathComponent(MacConversations.hash(role) + ".json")
    let old = Data(#"[{"role":"user","text":"原消息"},{"role":"assistant","text":"旧回复"}]"#.utf8)
    try old.write(to: original)
    let first = try app.newThread(role)
    let same = try app.newThread(role)
    let independent = try app.newThread(card.id)
    let blank = try app.history(role, thread: first, limit: 2)
    precondition(UUID(uuidString: first) != nil && same == first && independent != first && blank.isEmpty)
    let homeOnly = app.summaries(app.roles)
    precondition(homeOnly.count == 1 && homeOnly.first?["thread"] == nil)
    let cold = MacConversations(account: "thread-owner", base: base)
    try rejected { _ = try cold.history(role, thread: first, limit: 2) }
    try rejected { _ = try app.newThread("unknown") }
    for raw in ["", " ", 1, NSNull(), "../" + first, UUID().uuidString] as [Any] {
      try rejected { _ = try app.resolveThread(role, raw) }
    }
    try rejected { try app.clear(role, thread: independent) }
    try app.append(role, thread: first, question: "问一", answer: "答一")
    let second = try app.newThread(role)
    precondition(first != second)
    try app.append(role, thread: second, question: "问二", answer: "答二")
    try app.append(role, thread: first, question: "追问", answer: "补充")
    try app.append(card.id, thread: independent, question: "本地问", answer: "本地答")
    let bytes = try Data(contentsOf: original)
    precondition(bytes == old)
    let restored = MacConversations(account: "thread-owner", base: base)
    let rows = restored.summaries(restored.roles)
    precondition(rows.count == 4 && rows.filter { $0["thread"] == nil }.count == 1)
    precondition(rows.first { $0["thread"] as? String == first }?["text"] as? String == "补充")
    let firstChat = try restored.history(role, thread: first, limit: 12)
    let secondChat = try restored.history(role, thread: second, limit: 12)
    let home = try restored.history(role, limit: 12)
    precondition(firstChat.map { $0["text"] } == ["问一","答一","追问","补充"])
    precondition(secondChat.map { $0["text"] } == ["问二","答二"] && home.last?["text"] == "旧回复")
    for (store, target) in [(other, role), (restored, card.id)] {
      try rejected { _ = try store.history(target, thread: first, limit: 12) }
      try rejected { try store.append(target, thread: first, question: "x", answer: "y") }
      try rejected { try store.clear(target, thread: first) }
    }
    let unused = try restored.newThread(role)
    try restored.clear(role, thread: unused)
    try rejected { try restored.append(role, thread: unused, question: "late", answer: "late") }
    try restored.clear(role, thread: first)
    try rejected { _ = try restored.history(role, thread: first, limit: 12) }
    try rejected { try restored.clear(role, thread: first) }
    try rejected { try restored.append(role, thread: first, question: "late", answer: "late") }
    let kept = try restored.history(role, limit: 12)
    precondition(kept == home)
    try restored.clear(role)
    let survivor = try restored.history(role, thread: second, limit: 12)
    precondition(survivor == secondChat)
    let pending = try restored.newThread(card.id)
    try restored.update { $0.roles.removeAll() }
    try rejected { _ = try restored.newThread(card.id) }
    // Even if a role ID is later restored, its deleted handles stay invalid.
    try restored.update { $0.roles.append(card) }
    for expired in [independent, pending] {
      try rejected { _ = try restored.history(card.id, thread: expired, limit: 12) }
    }
    precondition(restored.summaries(restored.roles).count == 1)
    print("Mac threads: unchanged home, shared draft, isolated turns, restore, invalid handles, clear and role removal passed")
  }

  static func gameMemories(_ base: URL) throws {
    let directory = base.appendingPathComponent("PHub/Chat-v1/" + MacConversations.hash("legacy"))
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    let url = directory.appendingPathComponent("preferences.json")
    let previous: [String:Any] = ["voice":false, "iceRole":"local:1", "roles":[
      ["name":"角色", "description":"角色", "persona":"示例", "id":"local:1",
       "sevenSeat":"B", "seatVersion":UUID().uuidString]]]
    try JSONSerialization.data(withJSONObject: previous).write(to: url)
    let legacy = MacConversations(account:"legacy",base:base)
    precondition(legacy.companionRole == "local:1")
    var image = try JSONSerialization.jsonObject(with: Data(contentsOf:url)) as! [String:Any]
    precondition((image["companionRoles"] as? [String:String])?["ice-x"] == "local:1")
    var roleRows = image["roles"] as! [[String:Any]]
    let seats = roleRows[0]["seatBindings"] as! [String:[String:String]]
    precondition(seats["silent-seven"]?["seat"] == "B")
    image["companionRoles"] = ["another":"local:1"]
    roleRows[0]["seatBindings"] = ["another":seats["silent-seven"]!]
    image["roles"] = roleRows
    try JSONSerialization.data(withJSONObject:image).write(to:url)
    let otherApp = MacConversations(account:"legacy",base:base)
    precondition(otherApp.companionRole == MacRole.xiaopi.id && otherApp.roles[1].binding == nil)

    let store = MacConversations(account:"seat-owner",base:base)
    let create = ["page":"role.create","action":"save","name":"太阳","prompt":"温暖","seatId":"A"]
    let details = try store.localRoles(["page":"role.create","action":"begin"])
    precondition((details["seatLabels"] as? [String:String])?["B"] == "录音师")
    precondition(details["seatTitle"] as? String == "静音七秒")
    precondition(details["seatIds"] as? [String] == ["A","B","C","D"])
    _ = try store.localRoles(create)
    do { _ = try store.localRoles(create); preconditionFailure("duplicate seat") }
    catch GuestInputError.seatTaken {}
    let role = store.roles[1]
    let version = role.binding!.version
    let saved = try store.selectCompanion(["id":role.id])
    precondition(saved["companionRole"] == role.id)
    let editDetail = try store.localRoles(["page":"role.edit","action":"begin","id":role.id])
    precondition(editDetail["seatId"] as? String == "A")
    precondition(MacConversations(account:"seat-owner",base:base).companionRole == role.id)
    precondition(MacConversations(account:"seat-other",base:base).companionRole == MacRole.xiaopi.id)
    do { _ = try store.selectCompanion(["id":"missing"]); preconditionFailure("uninstalled role") }
    catch GuestInputError.invalid {}
    let raw: [String:Any] = ["bindings":["A":version], "lines":["A":"旧报纸", "D":"个人投票"]]
    var request = ["action":"saveMemory","id":"record","seat":"A","text":"回忆"]
    let first = try store.replayResult(raw,args:["id":"record","action":"read"])
    precondition(first["bindings"] == nil && first["lines"] == nil && !first.description.contains("个人投票"))
    let other = MacConversations(account:"seat-other",base:base)
    do { _ = try other.replayResult(raw,args:request); preconditionFailure("different owner") }
    catch GuestInputError.invalid {}
    for i in 1...4 {
      request["text"] = "经历" + String(i)
      _ = try store.replayResult(raw,args:request)
    }
    let reopened = MacConversations(account:"seat-owner",base:base)
    let context = try reopened.chatScene(["scene":"下雨"],role:role.id)
    precondition(context.hasPrefix("下雨") && context.hasSuffix("经历4\n经历3\n经历2"))
    let unrelated = try reopened.chatScene([:],role:MacRole.xiaopi.id)
    precondition(unrelated.isEmpty)
    var edit = ["page":"role.edit","action":"memories","id":role.id]
    let items = try reopened.localRoles(edit)["rows"] as! [[String:Any]]
    edit["memory"] = items[0]["id"] as? String
    edit["action"] = "revokeMemory"
    _ = try reopened.localRoles(edit)
    let changed = try reopened.chatScene([:],role:role.id)
    precondition(!changed.contains("经历4") && changed.contains("经历1"))
    edit["action"] = "approveMemory"
    edit["text"] = String(repeating:"字",count:121)
    do { _ = try reopened.localRoles(edit); preconditionFailure("oversize experience") }
    catch GuestInputError.invalid {}
    edit["text"] = "改写"
    _ = try reopened.localRoles(edit)
    edit["action"] = "deleteMemory"
    _ = try reopened.localRoles(edit)
    _ = try reopened.replayResult([:],args:["action":"delete","also":true,"id":"record"])
    precondition(reopened.preferences.experiences?.isEmpty == true)
    try reopened.removeGuestRole(role.id)
    precondition(reopened.companionRole == MacRole.xiaopi.id)
  }

  static func modelStorage(_ base: URL) throws {
    let first = MacConversations(account:"avatar-test",base:base)
    let other = MacConversations(account:"avatar-other",base:base)
    let bytes = Data([0x50,0x4b] + Array(repeating:UInt8(0),count:20))
    let token = first.stageModel(bytes,role:nil)
    let args: [String:Any] = ["page":"role.create","action":"save","name":"测试","prompt":"角色",
      "avatar":"replace","token":token,"scale":0.85,"motion":0.65,"live":true]
    do { _ = try other.localRoles(args); preconditionFailure() } catch GuestInputError.invalid {}
    _ = try first.localRoles(args)
    do { _ = try first.localRoles(args); preconditionFailure() } catch GuestInputError.invalid {}
    let id = first.roles[1].id
    let data = try first.avatar(["action":"read","id":id])
    precondition(data["zip"] as? Data == bytes && data["scale"] as? Double == 0.85)
    let pose = [0.2,0.8,1.2,0.0]
    _ = try first.avatar(["action":"position","id":id,"key":data["key"]!,"position":pose])
    let reopened = MacConversations(account:"avatar-test",base:base)
    let restored = try reopened.avatar(["action":"read","id":id])
    precondition(restored["position"] as? [Double] == pose)
    let edit = try reopened.localRoles(["page":"role.edit","action":"begin","id":id])
    _ = try reopened.localRoles(["page":"role.edit","action":"save","id":id,"name":"测试","prompt":"角色",
      "avatar":"remove","revision":edit["revision"]!])
    let removed = try reopened.avatar(["action":"read","id":id])
    precondition(removed.isEmpty)
  }

  static func main() throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    try gameMemories(directory)
    try modelStorage(directory)
    try testPublicGame(directory)
    try testReplay(directory)
    try testThreads(directory)
    let one = MacConversations(account: "guest", base: directory)
    let other = MacConversations(account: "member", base: directory)
    let first = one.roles[0].id
    let second = MacRole(id: "local:" + UUID().uuidString, name: "本地", description: "本地", persona: "帮助")
    try one.update {
      $0.roles.append(second)
      $0.voice = true
      $0.engine = "local"
    }
    try one.append(first, question: "我叫小明", answer: "你好")
    try one.append(second.id, question: "hi", answer: "你好")
    let restored = MacConversations(account: "guest", base: directory)
    precondition(restored.preferences.voice && restored.preferences.engine == "local")
    precondition(restored.roles.count == 2 && other.roles.count == 1 && !other.preferences.voice)
    let isolated = try other.history(first, limit: 20)
    precondition(isolated.isEmpty)
    let history = try restored.history(first, limit: 20)
    precondition(history == [["role":"user","text":"我叫小明"],["role":"assistant","text":"你好"]])
    precondition(other.summaries(other.roles).isEmpty && restored.summaries(restored.roles).count == 2)
    try restored.append(first, question: "hi", answer: String(repeating: "💬", count: 205))
    let entries = restored.summaries(restored.roles)
    precondition(entries.compactMap { $0["updatedAt"] as? Int }.allSatisfy { $0 > 0 })
    precondition(entries.first { $0["role"] as? String == first }?["text"] as? String == String(repeating: "💬", count: 160))
    try restored.clear(first)
    precondition(restored.summaries(restored.roles).compactMap { $0["role"] as? String } == [second.id])
    let cleared = try one.history(first, limit: 2)
    let otherThread = try one.history(second.id, limit: 2)
    precondition(cleared.isEmpty && otherThread.count == 2)
    for index in 0...102 {
      try one.append(first, question: "\(index)", answer: "ok")
    }
    let bounded = try one.history(first, limit: 500)
    let last = try one.history(first, limit: 2)
    let empty = try one.history(first, limit: -1)
    precondition(bounded.count == 200 && bounded.first?["text"] == "3" && last.first?["text"] == "102" && empty.isEmpty)
    print("Mac chats: owner isolation, role isolation, local settings, restore, bounded pagination, clear passed")

    for invalid in ["http://example.org", "https://example.org?token=x", "https://invalid@example.org", "https://example.org/path"] {
      precondition(MacAccount.origin(invalid) == nil)
    }
    precondition(MacAccount.origin("https://example.org") != nil)
    precondition(MacAccount.isPublicKey("sb_publishable_example"))
    precondition(!MacAccount.isPublicKey("sb_secret_example"))
    let id = UUID().uuidString
    let session: [String: Any] = [
      "refresh_token": "r", "access_token": "t", "expires_in": 3600,
      "user": ["id": id, "user_metadata": ["full_name": "用户名"]]
    ]
    let json = try JSONSerialization.data(withJSONObject: session)
    for invalid in ["", "../x", "name?a", "local:one", "role/other", String(repeating: "z", count: 81)] {
      precondition(!MacAccount.validCardID(invalid))
    }
    let entry = try MacAccount.card(["id": "role-1.example", "name": " 海风 ", "tags": ["海"],
                                    "persona": "设定", "greeting": "你好", "user_id": "private"])
    precondition(entry["name"] as? String == "海风" && entry["prompt"] as? String == "设定")
    precondition(entry["user_id"] == nil && entry["editable"] as? Bool == false)
    let endpoint = URL(string: "https://example.org")!
    var edit: [String: Any] = ["id": "ignored", "name": "名字", "bio": "简介", "version": "v1", "selection": "photo"]
    let patch = try MacAccount.accountRequest("profile.profile", action: "save", args: edit,
      release: endpoint, user: id, photo: ("photo", Data([1])))
    let body = try JSONSerialization.jsonObject(with: patch.httpBody!) as! [String: String]
    precondition(patch.httpMethod == "PATCH" && body["id"] == id && body["updated_at"] == "v1")
    precondition(body["avatar_url"] == "data:image/jpeg;base64,AQ==")
    edit["selection"] = "stale"
    do {
      _ = try MacAccount.accountRequest("profile.profile", action: "save", args: edit, release: endpoint, user: id)
      fatalError("accepted stale photo")
    } catch is BusinessError {}
    let redeem = try MacAccount.accountRequest("profile.redeem", action: "redeem", args: ["code": " x "],
                                               release: endpoint, user: id)
    precondition(redeem.httpMethod == "POST" && redeem.url?.path == "/api/credits")
    let parsed = MacAccount.parse(json, previous: nil)
    precondition(parsed?.id == id && parsed?.name == "用户名")
    var rotated = session
    rotated.removeValue(forKey: "user")
    rotated["refresh_token"] = "rr"
    let fallback = try JSONSerialization.data(withJSONObject: rotated)
    precondition(MacAccount.parse(fallback, previous: nil) == nil)
    precondition(MacAccount.parse(fallback, previous: parsed)?.refresh == "rr")
    rotated["user"] = ["id": UUID().uuidString]
    let wrongAccount = try JSONSerialization.data(withJSONObject: rotated)
    precondition(MacAccount.parse(wrongAccount, previous: parsed) == nil)
    precondition(MacAccount.parse(Data(repeating: 0, count: 200000), previous: parsed) == nil)
    print("Mac account: origins, public-key guard, rotation, cross-account and oversized replies rejected")
  }
}
