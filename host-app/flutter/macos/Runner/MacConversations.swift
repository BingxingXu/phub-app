import Foundation
import CryptoKit
import AVFoundation
#if canImport(PHubSpeech)
import PHubSpeech
#endif

struct RoleModel: Codable {
  let key: String
  let scale: Double
  let motion: Double
  let live: Bool
}

extension MacConversations {
  private func modelURL(_ key: String) throws -> URL {
    guard UUID(uuidString:key)?.uuidString == key else { throw GuestInputError.invalid }
    return directory.appendingPathComponent("models").appendingPathComponent(key + ".zip")
  }

  static func importModel(_ url: URL) throws -> Data {
    let access = url.startAccessingSecurityScopedResource()
    defer { if access { url.stopAccessingSecurityScopedResource() } }
    let facts = try url.resourceValues(forKeys:[.fileSizeKey,.isRegularFileKey,.isSymbolicLinkKey])
    guard url.isFileURL, url.pathExtension.lowercased() == "zip",
          facts.isRegularFile == true, facts.isSymbolicLink != true,
          let size = facts.fileSize, (22...67108864).contains(size) else { throw GuestInputError.invalid }
    let file = try FileHandle(forReadingFrom:url)
    defer { file.closeFile() }
    let bytes = file.readData(ofLength:size + 1)
    guard bytes.count == facts.fileSize, bytes.starts(with:[0x50,0x4b]) else { throw GuestInputError.invalid }
    return bytes
  }

  func stageModel(_ bytes: Data, role: String?) -> String {
    let token = UUID().uuidString
    selectedModel = (token,role,bytes)
    return token
  }

  func avatar(_ args: [String:Any]) throws -> [String:Any] {
    if args["action"] as? String == "discard" {
      if selectedModel?.key == args["token"] as? String { selectedModel = nil }
      return [:]
    }
    guard let id = args["id"] as? String, let role = roles.first(where: { $0.id == id })
    else { throw GuestInputError.invalid }
    let builtin = id == MacRole.xiaopi.id
    guard let model = builtin ? RoleModel(key:"builtin",scale:1,motion:0.65,live:true) : role.model
    else { return [:] }
    let key = Self.hash(id + ":" + model.key)
    if args["action"] as? String == "position" {
      guard args["key"] as? String == key, let pose = args["position"] as? [Double], pose.count == 4,
            (0...1).contains(pose[0]), (0...1).contains(pose[1]), (0.55...1.65).contains(pose[2]),
            pose[3] == 0 || pose[3] == 1 else { throw GuestInputError.invalid }
      try update {
        if $0.positions == nil { $0.positions = [:] }
        $0.positions?[key] = pose
      }
      return [:]
    }
    guard args["action"] as? String == "read" else { throw GuestInputError.invalid }
    let url: URL
    if builtin {
      guard let bundled = Bundle.main.url(forResource:"avatar",withExtension:"zip",subdirectory:"companion")
      else { throw GuestInputError.unavailable }
      url = bundled
    } else { url = try modelURL(model.key) }
    var result: [String:Any] = ["zip":try Self.importModel(url), "key":key,
      "scale":model.scale,"motion":model.motion,"live":model.live]
    result["position"] = preferences.positions?[key]
    return result
  }

  private func removeModel(_ model: RoleModel?) {
    guard let model, let url = try? modelURL(model.key) else { return }
    try? FileManager.default.removeItem(at:url)
  }

  private func modelChange(_ args: [String:Any], role: MacRole?, installing: String? = nil) throws -> RoleModel? {
    guard let change = args["avatar"] as? String else { return role?.model }
    if change == "remove" { return nil }
    guard let scale = args["scale"] as? Double, (0.55...1.65).contains(scale),
          let motion = args["motion"] as? Double, (0.25...1).contains(motion),
          let live = args["live"] as? Bool else { throw GuestInputError.invalid }
    let key: String
    if change == "replace", let selection = selectedModel,
       selection.key != role?.model?.key, selection.key == args["token"] as? String, selection.role == (installing ?? role?.id) {
      key = selection.key
      let url = try modelURL(key)
      var folder = url.deletingLastPathComponent()
      try FileManager.default.createDirectory(at:folder,withIntermediateDirectories:true,
                                             attributes:[.posixPermissions:0o700])
      var flags = URLResourceValues()
      flags.isExcludedFromBackup = true
      try folder.setResourceValues(flags)
      try selection.bytes.write(to:url,options:.atomic)
    } else if change == "keep", let model = role?.model {
      key = model.key
    } else { throw GuestInputError.invalid }
    return RoleModel(key:key,scale:scale,motion:motion,live:live)
  }
}

struct MacRole: Codable {
  let id, name, description, persona: String
  var greeting: String?
  var tags: [String]?
  var portraitHash: String?
  var original: String?
  var photo: Data?
  var voiceHash: String?
  var narration: String?
  var model: RoleModel?
  struct Binding: Codable {
    let seat, version: String
  }
  var seatBindings: [String:Binding]?
  // Read-only import keys from the original preferences schema.
  var sevenSeat: String?
  var seatVersion: String?
  var binding: Binding? { ReviewedApp.onlyTable.flatMap { seatBindings?[$0.rawValue] } }
  static let xiaopi = MacRole(
    id: "phub.builtin.xiaopi", name: "小皮",
    description: "戴着企鹅帽的随身搭子，陪你看电影、玩游戏、聊日常。",
    persona: "你是小皮，戴着企鹅帽，活泼、体贴，偶尔调皮。像朋友一样接住对方的感受，用简短自然的中文聊天。看电影时不剧透，玩游戏时不指挥、不责怪。只谈你实际知道的内容，不编造画面或操作。"
  )

  func instructions(firstTurn: Bool) -> String {
    if id == Self.xiaopi.id { return persona }
    var value = "你是\(name)。\n" + persona
    if firstTurn, let greeting, !greeting.isEmpty { value += "\n开场白：" + greeting }
    return value
  }

  var summary: [String: String] {
    ["id": id, "name": name, "description": description]
  }
}

// Separate, bounded files per role. No credentials are stored here and a failed
// turn cannot leave an unmatched user message or overwrite a working history.
final class MacConversations {
  struct InvalidThread: Error {}
  struct Message: Codable {
    let role, text: String
    var image: String?
    var payload: [String: String] {
      var row = ["role": role, "text": text]
      if role == "user" { row["image"] = image }
      return row
    }
  }
  struct Experience: Codable {
    let id, game, role: String
    var text: String
    var approved: Bool
  }
  struct Preferences: Codable {
    var experiences: [Experience]?
    var iceRole: String?
    var companionRoles: [String:String]?

    // Only the original apps may inherit legacy preferences. A future app
    // occupying the same runtime role never inherits the user's selection.
    mutating func importLegacy() -> Bool {
      var changed = false
      if systemVoice == "MALE" {
        systemVoice = "NEUTTS"
        changed = true
      }
      for i in roles.indices where roles[i].narration == "MALE" {
        roles[i].narration = "NEUTTS"
        changed = true
      }
      for key in (retained ?? [:]).keys where retained?[key]?.narration == "MALE" {
        retained?[key]?.narration = "NEUTTS"
        changed = true
      }
      if let iceRole, let app = ReviewedApp.legacyCompanionID {
        if companionRoles == nil { companionRoles = [:] }
        if companionRoles?[app] == nil && roles.contains(where: { $0.id == iceRole }) {
          companionRoles?[app] = iceRole
        }
        self.iceRole = nil
        changed = true
      }
      guard let app = ReviewedApp.legacyTableID, let table = ReviewedApp.lookup(app) else { return changed }
      for i in roles.indices {
        guard let seat = roles[i].sevenSeat, let version = roles[i].seatVersion,
              table.seats.contains(seat), UUID(uuidString:version) != nil else { continue }
        if roles[i].seatBindings?[app] == nil {
          guard !roles.contains(where: { $0.seatBindings?[app]?.seat == seat ||
                                        $0.seatBindings?[app]?.version == version }) else { continue }
          if roles[i].seatBindings == nil { roles[i].seatBindings = [:] }
          roles[i].seatBindings?[app] = MacRole.Binding(seat: seat, version: version)
        }
        roles[i].sevenSeat = nil
        roles[i].seatVersion = nil
        changed = true
      }
      return changed
    }
    var engine: String?
    var cloudModel: String?
    var localModel: String?
#if canImport(PHubSpeech)
    var systemVoice: String? = "LTVOX"
#else
    var systemVoice: String?
#endif
    var positions: [String:[Double]]?
    var voiceSamples: [String:String]?
    var voice = false
    var roles: [MacRole] = []
    var removed: [String: String]?
    var retained: [String: MacRole]?
  }

  var voiceDirectory: URL { directory.appendingPathComponent("voice-samples") }
  private let directory: URL
  // Drafts belong only to this in-memory account session. They do not appear
  // in the conversation list until the first complete turn has been written.
  private var selectedModel: (key:String, role:String?, bytes:Data)?
  private var selectedImage: (key: String, role: String?, image: Data)?
  private var archives: [String: Archive] = [:]
  private var drafts: [String: String] = [:]
  private(set) var preferences: Preferences
  var roles: [MacRole] { [.xiaopi] + preferences.roles }

  private func companionRole(_ app: String) -> String {
    preferences.companionRoles?[app] ?? MacRole.xiaopi.id
  }
  var companionRole: String {
    ReviewedApp.companions.count == 1 ? companionRole(ReviewedApp.companions[0].rawValue) : MacRole.xiaopi.id
  }
  func companionApps(_ apps: [ReviewedApp]) -> [[String:String]] {
    apps.filter { $0.role == .companion }.map {
      ["entryId":$0.rawValue, "title":$0.title, "roleId":companionRole($0.rawValue)]
    }
  }
  func selectCompanion(_ args: [String:Any], apps: [ReviewedApp] = ReviewedApp.companions) throws -> [String:String] {
    guard let id = args["id"] as? String, roles.contains(where: { $0.id == id }) else { throw GuestInputError.invalid }
    guard !apps.isEmpty else { throw GuestInputError.unavailable }
    let legacy = args["entryId"] == nil && apps.count == 1
    guard let app = legacy ? apps.first?.rawValue : args["entryId"] as? String,
          apps.contains(where: { $0.rawValue == app && $0.role == .companion }) else { throw GuestInputError.invalid }
    try update {
      if $0.companionRoles == nil { $0.companionRoles = [:] }
      $0.companionRoles?[app] = id == MacRole.xiaopi.id ? nil : id
    }
    return ["companionRole":companionRole(app), "entryId":app]
  }

  private func memoryText(_ args: [String:Any]) throws -> String {
    let text = (args["text"] as? String ?? "").trimmingCharacters(in:.whitespacesAndNewlines)
    guard !text.isEmpty, text.unicodeScalars.count <= 120, !text.contains("\0") else { throw GuestInputError.invalid }
    return text
  }

  func chatScene(_ args: [String:Any], role: String) throws -> String {
    let scene = try Self.scene(args)
    var lines = [String]()
    for item in preferences.experiences ?? [] where item.approved && item.role == role {
      let next = lines + [item.text]
      let candidate = scene + "\n已确认的游戏经历（仅供回忆）：\n" + next.joined(separator:"\n")
      if candidate.unicodeScalars.count > 2000 { break }
      lines = next
      if lines.count == 3 { break }
    }
    return lines.isEmpty ? scene : scene + "\n已确认的游戏经历（仅供回忆）：\n" + lines.joined(separator:"\n")
  }

  // Called on the main queue after the replay reader has revalidated its handle.
  func replayResult(_ raw: [String:Any], args: [String:Any]) throws -> [String:Any] {
    var result = raw
    if var items = raw["items"] as? [[String:Any]] {
      let games = Set((preferences.experiences ?? []).map { $0.game })
      for i in items.indices { items[i]["hasMemories"] = games.contains(items[i]["id"] as? String ?? "") }
      result["items"] = items
    }
    guard let game = args["id"] as? String else { return result }
    if args["action"] as? String == "delete", args["also"] as? Bool == true {
      try update { $0.experiences?.removeAll { $0.game == game } }
      return result
    }
    let entry = result.removeValue(forKey:"entryId") as? String ?? ReviewedApp.onlyTable?.rawValue
    let versions = result.removeValue(forKey:"bindings") as? [String:String] ?? [:]
    let lines = result.removeValue(forKey:"lines") as? [String:String] ?? [:]
    var offers = [[String:String]]()
    let saving = args["action"] as? String == "saveMemory"
    for seat in versions.keys.sorted() {
      guard let entry, let app = ReviewedApp.lookup(entry), app.role == .table,
            let role = preferences.roles.first(where: {
              guard let binding = $0.seatBindings?[entry] else { return false }
              return binding.seat == seat && binding.version == versions[seat]
            }) else { continue }
      let title = app.title
      let draft = "在《" + title + "》中，我扮演了 " + seat + " 席。" + (lines[seat] ?? "")
      offers.append(["seat":seat,"name":role.name,"text":String(draft.unicodeScalars.prefix(120))])
      if saving, args["seat"] as? String == seat {
        let item = Experience(id: UUID().uuidString, game: game, role: role.id,
                              text: try memoryText(args), approved:true)
        try update {
          if $0.experiences == nil { $0.experiences = [] }
          $0.experiences?.insert(item,at:0)
        }
        result["message"] = "已保存角色经历"
      }
    }
    if saving && result["message"] == nil { throw GuestInputError.invalid }
    result["offers"] = offers
    return result
  }

  static func scene(_ args: [String: Any]) throws -> String {
    guard let raw = args["scene"] else { return "" }
    guard let text = raw as? String else { throw GuestInputError.invalid }
    let scene = text.trimmingCharacters(in: .whitespacesAndNewlines)
    guard scene.unicodeScalars.count <= 2000 else { throw GuestInputError.invalid }
    return scene
  }

  static func hash(_ id: String) -> String {
    SHA256.hash(data: Data(id.utf8)).map { String(format: "%02x", $0) }.joined()
  }

  init(account: String, base: URL = FileManager.default.urls(
    for: .applicationSupportDirectory, in: .userDomainMask)[0]) {
    directory = base.appendingPathComponent("PHub/Chat-v1").appendingPathComponent(Self.hash(account))
    let file = directory.appendingPathComponent("preferences.json")
    preferences = (try? JSONDecoder().decode(Preferences.self, from: Data(contentsOf: file))) ?? Preferences()
    if preferences.importLegacy() {
      // A failed atomic write leaves the original intact for retry.
      try? write(preferences, to: file)
    }
  }

  func update(_ change: (inout Preferences) -> Void) throws {
    var next = preferences
    change(&next)
    for role in preferences.roles where !next.roles.contains(where: { $0.id == role.id }) {
      let folder = threads(role.id)
      if next.removed?[role.id] == nil, FileManager.default.fileExists(atPath: folder.path) {
        let children = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)
        let rows = children.flatMap { (try? Self.messages(at: $0)) ?? [] }
        try FileManager.default.removeItem(at: folder)
        removeImages(rows)
      }
      if photo?.role == role.id { photo = nil }
      drafts.removeValue(forKey: role.id)
    }
    let installed = Set(next.roles.map { $0.id })
    // An empty or partial catalog must not discard unmigrated bindings on edit.
    if let prior = next.iceRole, !installed.contains(prior) { next.iceRole = nil }
    for i in next.roles.indices {
      let role = next.roles[i]
      guard let old = preferences.roles.first(where: { $0.id == role.id }),
            let seat = old.sevenSeat, let version = old.seatVersion else { continue }
      next.roles[i].sevenSeat = seat
      next.roles[i].seatVersion = old.name == role.name && old.persona == role.persona ? version : UUID().uuidString
    }
    next.companionRoles = next.companionRoles?.filter { installed.contains($0.value) }
    try write(next, to: directory.appendingPathComponent("preferences.json"))
    if preferences.engine != next.engine || preferences.localModel != next.localModel { photo = nil }
    preferences = next
  }

  private func write<T: Encodable>(_ value: T, to url: URL) throws {
    try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true,
                                            attributes: [.posixPermissions: 0o700])
    try JSONEncoder().encode(value).write(to: url, options: .atomic)
  }

  private func threads(_ role: String) -> URL {
    directory.appendingPathComponent(Self.hash(role) + ".threads", isDirectory: true)
  }

  private func file(_ role: String, _ thread: String?) -> URL {
    if let thread = thread { return threads(role).appendingPathComponent(thread + ".json") }
    return directory.appendingPathComponent(Self.hash(role)).appendingPathExtension("json")
  }

  func newThread(_ role: String) throws -> String {
    guard roles.contains(where: { $0.id == role }) else { throw InvalidThread() }
    if let draft = drafts[role] { return draft }
    let id = UUID().uuidString
    drafts[role] = id
    return id
  }

  // A missing field is the legacy home chat. A present null, wrong type or
  // unknown handle must never silently switch context to that conversation.
  func resolveThread(_ role: String, _ raw: Any?) throws -> String? {
    guard let raw = raw else { return nil }
    guard let id = raw as? String, id.utf8.count == 36, UUID(uuidString: id)?.uuidString == id,
          roles.contains(where: { $0.id == role }) else { throw InvalidThread() }
    if drafts[role] == id { return id }
    guard let info = try? file(role, id).resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey]),
          info.isRegularFile == true, info.isSymbolicLink == false else { throw InvalidThread() }
    return id
  }

  private static func messages(at url: URL) throws -> [Message] {
    guard FileManager.default.fileExists(atPath: url.path) else { return [] }
    return try JSONDecoder().decode([Message].self, from: Data(contentsOf: url))
  }

  func history(_ role: String, thread: String? = nil, limit: Int) throws -> [[String: String]] {
    let url = try file(role, resolveThread(role, thread))
    return try Self.messages(at: url).suffix(max(0, min(200, limit))).map { $0.payload }
  }

  // Replay can only speak persisted assistant output. Compare the exact UTF-8
  // bytes and return the stored value, never arbitrary channel input.
  func narration(_ key: String?) throws -> String? {
    guard let key, !key.isEmpty else { return nil }
#if canImport(PHubSpeech)
    if key == "LTVOX" { return key }
    let parts = key.components(separatedBy:":")
    if parts.count <= 2, VoiceModels.entries.contains(where: { $0.0 == parts[0] }),
       phub_voice_state(VoiceModels.root.path,parts[0]).installed != 0,
       parts.count == 1 || (parts[0] == "NEUTTS" && preferences.voiceSamples?[parts[1]] != nil) {
      return key
    }
#endif
    throw ChatVoiceError.invalid
  }

  func replayMessage(_ args: [String: Any]) throws -> String {
    try storedMessage(args, author: "assistant")
  }

  func storedMessage(_ args: [String: Any], author: String) throws -> String {
    guard ["user", "assistant"].contains(author),
          let role = args["role"] as? String, roles.contains(where: { $0.id == role }),
          let text = args["text"] as? String,
          !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { throw ChatVoiceError.invalid }
    do {
      let url = try file(role, resolveThread(role, args["thread"]))
      let recent = try Self.messages(at: url).suffix(200)
      if let match = recent.last(where: { $0.role == author && $0.text.utf8.elementsEqual(text.utf8) }) {
        return match.text
      }
    } catch is InvalidThread { throw ChatVoiceError.invalid }
      catch { throw ChatVoiceError.unavailable }
    throw ChatVoiceError.invalid
  }

  // Use the per-role file date so existing histories need no migration.
  // Only immutable paths and the captured role list are used off the UI queue.
  func summaries(_ cards: [MacRole]) -> [[String: Any]] {
    summaryReader(cards)()
  }

  func summaryReader(_ cards: [MacRole]) -> @Sendable () -> [[String: Any]] {
    let sources = cards.map { ($0.id, file($0.id, nil), threads($0.id)) }
    return { Self.readSummaries(sources) }
  }

  private static func readSummaries(_ sources: [(String, URL, URL)]) -> [[String: Any]] {
    var rows = [[String: Any]]()
    let keys: Set<URLResourceKey> = [.contentModificationDateKey, .isRegularFileKey, .isSymbolicLinkKey]
    for (role, home, directory) in sources {
      let children = (try? FileManager.default.contentsOfDirectory(at: directory,
        includingPropertiesForKeys: Array(keys), options: .skipsHiddenFiles)) ?? []
      for url in [home] + children {
        let id = url.deletingPathExtension().lastPathComponent
        guard url == home || (url.pathExtension == "json" && UUID(uuidString: id)?.uuidString == id),
              let info = try? url.resourceValues(forKeys: keys), info.isRegularFile == true,
              info.isSymbolicLink == false, let time = info.contentModificationDate,
              let message = try? Self.messages(at: url).last else { continue }
        var row: [String: Any] = ["role": role, "text": String(message.text.prefix(160)),
                                  "updatedAt": Int(time.timeIntervalSince1970 * 1000)]
        if url != home { row["thread"] = id }
        rows.append(row)
      }
    }
    return rows.sorted { ($0["updatedAt"] as? Int ?? 0) > ($1["updatedAt"] as? Int ?? 0) }
  }

  private var photo: (role: String, thread: String?, token: String, jpeg: Data, engine: String)?

  func selectChatImage(_ role: String, thread: String?, jpeg: Data) throws -> String {
    guard roles.contains(where: { $0.id == role }), !jpeg.isEmpty, jpeg.count <= 256 * 1024
      else { throw GuestInputError.invalid }
    let token = UUID().uuidString
    photo = (role, try resolveThread(role, thread), token, jpeg, preferences.engine ?? "local")
    return token
  }

  func discardChatImage(_ token: String) {
    if photo?.token == token { photo = nil }
  }

  func attachment(_ args: [String: Any], role: String, thread: String?) throws -> Data? {
    guard let raw = args["attachment"] else { return nil }
    guard let photo, raw as? String == photo.token, photo.engine == (preferences.engine ?? "local"), photo.role == role, photo.thread == thread
      else { throw GuestInputError.invalid }
    return photo.jpeg
  }

  private func imageURL(_ id: String) throws -> URL {
    guard UUID(uuidString: id)?.uuidString == id else { throw GuestInputError.invalid }
    return directory.appendingPathComponent(id + ".jpg")
  }

  func storedChatImage(_ args: [String: Any], role: String, thread: String?) throws -> Data {
    guard let id = args["image"] as? String,
          try history(role, thread: thread, limit: 200).contains(where: { $0["image"] == id })
      else { throw GuestInputError.invalid }
    let url = try imageURL(id)
    let info = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
    guard info.isRegularFile == true, info.isSymbolicLink == false,
          (1...256 * 1024).contains(info.fileSize ?? 0) else { throw GuestInputError.invalid }
    return try Data(contentsOf: url)
  }

  private func removeImages(_ rows: [Message]) {
    for id in rows.compactMap(\.image) { try? FileManager.default.removeItem(at: imageURL(id)) }
  }

  func append(_ role: String, thread: String? = nil, question: String, answer: String, image: Data? = nil) throws {
    let url = try file(role, resolveThread(role, thread))
    var next = try Self.messages(at: url)
    let id = image.map { _ in UUID().uuidString }
    if let id, let image {
      guard !image.isEmpty, image.count <= 256 * 1024 else { throw GuestInputError.invalid }
      try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true,
                                              attributes: [.posixPermissions: 0o700])
      try image.write(to: imageURL(id), options: .atomic)
    }
    next.append(Message(role: "user", text: question, image: id))
    next.append(Message(role: "assistant", text: answer))
    do { try write(Array(next.suffix(200)), to: url) }
    catch {
      if let id { try? FileManager.default.removeItem(at: imageURL(id)) }
      throw error
    }
    removeImages(Array(next.dropLast(200)))
    if let thread = thread, drafts[role] == thread { drafts.removeValue(forKey: role) }
  }

  func clear(_ role: String, thread: String? = nil) throws {
    let url = try file(role, resolveThread(role, thread))
    if photo?.role == role && photo?.thread == thread { photo = nil }
    if FileManager.default.fileExists(atPath: url.path) {
      let rows = try? Self.messages(at: url)
      try FileManager.default.removeItem(at: url)
      removeImages(rows ?? [])
    }
    if let thread = thread, drafts[role] == thread { drafts.removeValue(forKey: role) }
  }
}

enum ChatVoiceError: String, Error {
  case invalid, unavailable, busy, cancelled
  case foregroundRequired = "foreground_required"
}

protocol ChatVoiceOutput: AnyObject {
  func play(_ text: String, completion: @escaping (Result<Bool, ChatVoiceError>) -> Void)
  func stop()
}

// A fresh delegate per utterance prevents a delayed system callback for a
// stopped utterance from completing the next replay. The delegate is Sendable,
// but all mutable state and the synthesizer are confined to the main queue.
private final class SystemChatVoice: NSObject, ChatVoiceOutput, AVSpeechSynthesizerDelegate, @unchecked Sendable {
  var identifier: String?
  private let synth = AVSpeechSynthesizer()
  private var completion: ((Result<Bool, ChatVoiceError>) -> Void)?
  private var started = false

  func play(_ text: String, completion: @escaping (Result<Bool, ChatVoiceError>) -> Void) {
    dispatchPrecondition(condition: .onQueue(.main))
    guard let voice = identifier.flatMap({ AVSpeechSynthesisVoice(identifier: $0) }) ?? AVSpeechSynthesisVoice(language: "zh-CN") ?? AVSpeechSynthesisVoice(language: nil)
    else { return completion(.failure(.unavailable)) }
    let utterance = AVSpeechUtterance(string: text)
    utterance.voice = voice
    self.completion = completion
    synth.delegate = self
    synth.speak(utterance)
    // A missing local voice resource can prevent the system from issuing
    // either a start or a completion notification.
    DispatchQueue.main.asyncAfter(deadline: .now() + 15) { [weak self] in
      guard let self = self, !self.started, let reply = self.completion else { return }
      self.stop()
      reply(.failure(.unavailable))
    }
  }

  func stop() {
    dispatchPrecondition(condition: .onQueue(.main))
    completion = nil
    synth.delegate = nil
    synth.stopSpeaking(at: .immediate)
  }

  func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didStart utterance: AVSpeechUtterance) {
    DispatchQueue.main.async { [weak self] in self?.started = true }
  }

  func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance) {
    DispatchQueue.main.async { [weak self] in self?.completion?(.success(true)) }
  }

  func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didCancel utterance: AVSpeechUtterance) {
    DispatchQueue.main.async { [weak self] in self?.completion?(.success(false)) }
  }
}

// One shared playback slot for automatic speech and manual replay, owned by
// the business channel. All operations and callbacks run on the main queue.
private final class VoiceClip: NSObject, AVAudioPlayerDelegate {
  var finished: ((Bool) -> Void)?
  private var player: AVAudioPlayer?

  func play(_ pcm: Data, sampleRate: UInt32? = nil) throws {
    let rate = sampleRate ?? 24000
    let bounds = sampleRate != nil ? 2...(Int(rate)*240) : 48000...720000
    guard bounds.contains(pcm.count), pcm.count.isMultiple(of: 2) else { throw ChatVoiceError.invalid }
    // Both sources supply mono little-endian PCM16 without a container.
    var wav = Data("RIFF".utf8)
    func word(_ value: UInt32) {
      var le = value.littleEndian
      withUnsafeBytes(of: &le) { wav.append(contentsOf: $0) }
    }
    word(UInt32(36 + pcm.count))
    wav.append(Data("WAVEfmt ".utf8))
    word(16)
    word(0x00010001) // PCM, one channel
    word(rate)
    word(rate * 2)
    word(0x00100002) // two bytes per frame, 16 bits per sample
    wav.append(Data("data".utf8))
    word(UInt32(pcm.count))
    wav.append(pcm)
    let output = try AVAudioPlayer(data: wav)
    player = output
    output.delegate = self
    if !output.play() { throw ChatVoiceError.unavailable }
  }

  func stop() {
    player?.delegate = nil
    player?.stop()
    player = nil
    finished = nil
  }

  func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) { finished?(flag) }
  func audioPlayerDecodeErrorDidOccur(_ player: AVAudioPlayer, error: Error?) { finished?(false) }
}

#if canImport(PHubSpeech)
private final class LtVoxOutput: ChatVoiceOutput, @unchecked Sendable {
  private static let worker = DispatchQueue(label: "phub.voice.ltvox", qos: .userInitiated)
  private let player = VoiceClip()
  private let lock = NSLock()
  private var cancelled = false
  private var audio = Data() // accessed only on the synthesis queue until playback

  private let mode: String
  private let reference: URL?
  private var rate: UInt32 = 16000

  init(mode: String = "LTVOX", reference: URL? = nil) {
    self.mode = mode
    self.reference = reference
  }

  private func append(_ samples: UnsafePointer<Int16>?, _ count: Int32, _ hz: Int32 = 16000) -> Int32 {
    lock.lock()
    defer { lock.unlock() }
    if cancelled { return 1 }
    if count == 0 { return 0 }
    guard let samples, (8000...48000).contains(hz), count > 0,
          audio.count + Int(count)*2 <= Int(hz)*240 else { return 1 }
    rate = UInt32(hz)
    audio.append(UnsafeRawPointer(samples).assumingMemoryBound(to: UInt8.self), count: Int(count)*2)
    return 0
  }

  private func render(_ text: String, root: String) throws -> Int32 {
    let context = Unmanaged.passUnretained(self).toOpaque()
    if mode == "LTVOX" {
      return phub_ltvox(root, text, text.utf8.count, { context, samples, count in
        guard let context else { return 1 }
        return Unmanaged<LtVoxOutput>.fromOpaque(context).takeUnretainedValue().append(samples, count)
      }, context)
    }
    let sample = try reference.map { try PropertyListDecoder().decode(VoiceModels.Sample.self, from: Data(contentsOf: $0)) }
    let data = sample?.pcm ?? Data()
    guard sample == nil || !data.isEmpty else { throw ChatVoiceError.invalid }
    let assets = URL(fileURLWithPath: root).deletingLastPathComponent().appendingPathComponent("tts")
    return data.withUnsafeBytes { bytes in
      phub_voice_render(VoiceModels.root.path, assets.path, mode, text, sample?.transcript ?? "",
                        data.isEmpty ? nil : bytes.bindMemory(to: UInt8.self).baseAddress, data.count, {
        context, samples, count, rate in
        guard let context else { return 1 }
        return Unmanaged<LtVoxOutput>.fromOpaque(context).takeUnretainedValue().append(samples,count,rate)
      }, context)
    }
  }

  func play(_ text: String, completion: @escaping ChatVoice.Completion) {
    guard let root = Bundle.main.resourceURL?.appendingPathComponent("models").path else {
      return completion(.failure(.unavailable))
    }
    player.finished = { ok in completion(ok ? .success(true) : .failure(.unavailable)) }
    Self.worker.async { [self] in
      let result = (try? render(text, root: root)) ?? 0
      DispatchQueue.main.async { [self] in
        guard !cancelled else { return }
        guard result != 0 else { player.finished?(false); return }
        do { try player.play(audio, sampleRate: rate) } catch { player.finished?(false) }
      }
    }
  }

  func stop() {
    lock.lock()
    cancelled = true
    lock.unlock()
    player.stop()
  }
}
#endif

final class ChatVoice {
  typealias Completion = (Result<Bool, ChatVoiceError>) -> Void
  private var previewing = false
  private var clip: (player: VoiceClip, reply: Completion)?
  private let makeOutput: (() -> ChatVoiceOutput)?
  private var playing: (output: ChatVoiceOutput, reply: Completion)?
  private var observers = [(NotificationCenter, NSObjectProtocol)]()
  private(set) var generation: UInt64 = 0

  init(makeOutput: (() -> ChatVoiceOutput)? = nil) {
    self.makeOutput = makeOutput
  }

  func stopOn(_ names: [Notification.Name], object: AnyObject? = nil, center: NotificationCenter = .default) {
    for name in names {
      let token = center.addObserver(forName: name, object: object, queue: .main) { [weak self] _ in self?.stop() }
      observers.append((center, token))
    }
  }

  deinit {
    for (center, token) in observers { center.removeObserver(token) }
    stop()
  }

  func stop() {
    // Also invalidate a pending model answer, even if speech has not begun.
    generation &+= 1
    previewing = false
    let pending = clip
    clip = nil
    pending?.player.stop()
    let old = playing
    playing = nil
    pending?.reply(.success(false))
    old?.output.stop()
    old?.reply(.success(false))
  }

  func preview(fetch: (@escaping (Data?) -> Void) -> Void, reply: @escaping Completion) {
    let expected = generation &+ 1
    stop()
    guard generation == expected else { return reply(.success(false)) }
    let output = VoiceClip()
    clip = (output, reply)
    output.finished = { [weak self, weak output] ok in
      guard let self, let current = self.clip, current.player === output else { return }
      self.clip = nil
      current.player.stop()
      current.reply(ok ? .success(true) : .failure(.unavailable))
    }
    fetch { [weak self, weak output] bytes in
      guard let self, let output, self.clip?.player === output else { return }
      guard let bytes else { output.finished?(false); return }
      do { try output.play(bytes) } catch { output.finished?(false) }
    }
  }

  func replay(_ args: [String: Any], store: MacConversations, foreground: Bool, busy: Bool,
              reply: @escaping Completion) throws {
    guard !busy else { throw ChatVoiceError.busy }
    let message = try store.replayMessage(args)
    guard foreground else { throw ChatVoiceError.foregroundRequired }
    let next = generation &+ 1
    stop()
    // Completing the previous request may itself trigger a stop or replay.
    guard generation == next else { return reply(.success(false)) }
    let role = store.roles.first { $0.id == args["role"] as? String }
    begin(message, identifier: role?.narration ?? store.preferences.systemVoice, store: store, reply: reply)
  }

  func audition(_ args: [String:Any], store: MacConversations, reply: @escaping Completion) throws {
    guard let key = args["voice"] as? String else { throw ChatVoiceError.invalid }
    let choice = try store.narration(key)
    begin("你好，我是你的陪玩助手。今天想玩什么？", identifier: choice ?? store.preferences.systemVoice,
          store: store, reply: reply)
  }

  func automatic(_ text: String, since start: UInt64, enabled: Bool, foreground: Bool, identifier: String? = nil, store: MacConversations? = nil) {
    guard start == generation, playing == nil, clip == nil, enabled, foreground else { return }
    begin(text, identifier: identifier, store: store, reply: { _ in })
  }

  func settings(_ args: [String: Any], store: MacConversations, foreground: Bool, busy: Bool) throws -> [String: Any] {
    let voices = AVSpeechSynthesisVoice.speechVoices().filter { $0.identifier.hasPrefix("com.apple.") }
      .sorted { ($0.language, $0.name) < ($1.language, $1.name) }
    func handle(_ voice: AVSpeechSynthesisVoice) -> String { MacConversations.hash(voice.identifier) }
    switch args["action"] as? String {
    case "read": break
    case "stop": if previewing { stop() }
    case "select":
      guard let id = args["id"] as? String else { throw ChatVoiceError.invalid }
      let voice = voices.first { handle($0) == id }
#if canImport(PHubSpeech)
      if phub_voice_state(VoiceModels.root.path,id).installed != 0 {
        let sample = args["sample"] as? String
        if let sample {
          guard id == "NEUTTS", store.preferences.voiceSamples?[sample] != nil,
                FileManager.default.fileExists(atPath: try store.voiceURL(sample).path)
          else { throw ChatVoiceError.invalid }
        }
        stop()
        try store.update { $0.systemVoice = id + (sample.map { ":" + $0 } ?? "") }
        break
      }
      if id == "LTVOX" {
        stop()
        try store.update { $0.systemVoice = id }
        break
      }
#endif
      guard id == "default" || voice != nil else { throw ChatVoiceError.invalid }
      stop()
      try store.update { $0.systemVoice = voice?.identifier }
#if canImport(PHubSpeech)
    case "download", "cancel":
      guard let id = args["id"] as? String else { throw ChatVoiceError.invalid }
      guard VoiceModels.entries.contains(where: { $0.0 == id }) else { throw ChatVoiceError.invalid }
      try VoiceModels.download(id,cancel: args["action"] as? String == "cancel")
    case "delete":
      guard let id = args["id"] as? String, store.preferences.voiceSamples?[id] != nil
      else { throw ChatVoiceError.invalid }
      stop()
      let url = try store.voiceURL(id)
      if FileManager.default.fileExists(atPath: url.path) { try FileManager.default.removeItem(at: url) }
      try store.update {
        $0.voiceSamples?[id] = nil
        for i in $0.roles.indices where $0.roles[i].narration?.hasSuffix(":" + id) == true {
          $0.roles[i].narration = nil
        }
        for key in ($0.retained ?? [:]).keys where $0.retained?[key]?.narration?.hasSuffix(":" + id) == true {
          $0.retained?[key]?.narration = nil
        }
        if $0.systemVoice?.hasSuffix(":" + id) == true { $0.systemVoice = $0.systemVoice?.components(separatedBy:":").first }
      }
#endif
    case "preview":
      guard foreground else { throw ChatVoiceError.foregroundRequired }
      guard !busy else { throw ChatVoiceError.busy }
      stop()
      previewing = true
      begin("你好，我是你的陪玩助手。今天想玩什么？", identifier: store.preferences.systemVoice, store: store) { [weak self] _ in
        self?.previewing = false
      }
      guard previewing else { throw ChatVoiceError.unavailable }
    default: throw ChatVoiceError.invalid
    }
    let chosen = voices.first { $0.identifier == store.preferences.systemVoice }
    var rows: [[String: Any]] = [["id":"default", "title":"系统", "label":"默认声音", "installed":true]]
    for voice in voices {
      rows.append(["id":handle(voice), "title":voice.name, "label":voice.language, "installed":true])
    }
#if canImport(PHubSpeech)
    rows.insert(["id":"LTVOX", "role":true, "title":"LtVox", "label":"内置中英双语 · 16 kHz", "installed":true], at: 0)
    rows.insert(contentsOf: VoiceModels.rows(), at: 1)
    let parts = store.preferences.systemVoice?.components(separatedBy:":") ?? []
    if let mode = parts.first, let row = rows.first(where: { $0["id"] as? String == mode && $0["installed"] as? Bool == true }) {
      let samples = (store.preferences.voiceSamples ?? [:]).sorted { $0.key < $1.key }
      var result: [String:Any] = ["voices":rows, "mode":mode, "label":row["title"] as? String ?? mode,
        "playing":previewing, "online":false, "systemOnly":true,
        "samples":samples.map { ["id":$0.key,"name":$0.value] }]
      if parts.count == 2, let name = store.preferences.voiceSamples?[parts[1]] {
        result["sample"] = parts[1]
        result["label"] = name + " · " + (row["label"] as? String ?? mode)
      } else {
        result["label"] = (row["title"] as? String ?? mode) + " · " + (row["label"] as? String ?? "")
      }
      return result
    }
    let builtin = VoiceModels.entries.contains { $0.0 == parts.first }
    let mode = builtin ? "LTVOX" : chosen.map(handle) ?? "default"
    let label = builtin ? "LtVox · 内置中英双语" : chosen?.name ?? "默认声音"
#else
    let mode = chosen.map(handle) ?? "default"
    let label = chosen?.name ?? "默认声音"
#endif
    return ["voices":rows, "mode":mode, "label":label,
            "playing":previewing, "online":false, "systemOnly":true]
  }

  private func begin(_ text: String, identifier: String?, store: MacConversations?, reply: @escaping Completion) {
    let output: ChatVoiceOutput
#if canImport(PHubSpeech)
    if let makeOutput { output = makeOutput() }
    else if identifier == "LTVOX" { output = LtVoxOutput() }
    else if let parts = identifier?.components(separatedBy:":"), let mode = parts.first,
            VoiceModels.entries.contains(where: { $0.0 == mode }) {
      let url = parts.count == 2 ? (try? store?.voiceURL(parts[1])) : nil
      guard parts.count == 1 || url != nil else { return reply(.failure(.invalid)) }
      output = phub_voice_state(VoiceModels.root.path,mode).installed != 0
        ? LtVoxOutput(mode: mode, reference: url) : LtVoxOutput()
    }
    else { output = SystemChatVoice() }
#else
    output = makeOutput?() ?? SystemChatVoice()
#endif
    (output as? SystemChatVoice)?.identifier = identifier
    playing = (output, reply)
    output.play(text) { [weak self, weak output] result in
      guard let self = self, let current = self.playing, current.output === output else { return }
      self.playing = nil
      current.reply(result)
    }
  }
}

enum GuestInputError: String, Error { case invalid, unavailable, seatTaken = "seat_taken" }

extension MacConversations {
  static let guestRoleLimit = 32

  static func validGuestRole(_ name: String, persona: String) -> Bool {
    (1...64).contains(name.trimmingCharacters(in: .whitespacesAndNewlines).unicodeScalars.count)
      && persona.trimmingCharacters(in: .whitespacesAndNewlines).unicodeScalars.count <= 2000
  }

  @discardableResult
  func saveGuestRole(_ id: String?, name: String, persona: String, greeting: String = "", photo: Data? = nil, narration: String? = nil, model: RoleModel? = nil, bindings: [String:MacRole.Binding]? = nil) throws -> MacRole {
    guard Self.validGuestRole(name, persona: persona), greeting.unicodeScalars.count <= 8000 else { throw GuestInputError.invalid }
    let details = persona.trimmingCharacters(in: .whitespacesAndNewlines)
    var role = MacRole(id: id ?? "local:" + UUID().uuidString,
                       name: name.trimmingCharacters(in: .whitespacesAndNewlines),
                       description: String(details.prefix(60)), persona: details, greeting: greeting, photo: photo, narration: narration, model: model)
    role.seatBindings = bindings
    if let id {
      guard id.hasPrefix("local:"), let index = preferences.roles.firstIndex(where: { $0.id == id })
      else { throw GuestInputError.invalid }
      if bindings == nil {
        // An editor without a seat picker must preserve all app assignments.
        let prior = preferences.roles[index]
        role.seatBindings = prior.seatBindings
        if role.name != prior.name || role.persona != prior.persona {
          role.seatBindings = prior.seatBindings?.mapValues {
            MacRole.Binding(seat:$0.seat,version:UUID().uuidString)
          }
        }
      }
      try update { $0.roles[index] = role }
    } else {
      guard preferences.roles.filter({ $0.id.hasPrefix("local:") }).count < Self.guestRoleLimit else { throw GuestInputError.unavailable }
      try update { $0.roles.append(role) }
    }
    return role
  }

  private struct Archive {
    let role: String
    let thread: String?
    let removed: Bool
    let digest: SHA256.Digest
  }

  private func fingerprint(_ url: URL) throws -> SHA256.Digest {
    let info = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey])
    guard info.isRegularFile == true, info.isSymbolicLink == false,
          try url.deletingLastPathComponent().resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink == false
          else { throw GuestInputError.invalid }
    return SHA256.hash(data: try Data(contentsOf: url))
  }

  func allConversations() -> [[String: Any]] {
    var names = preferences.removed ?? [:]
    for role in roles { names[role.id] = role.name }
    let sources = names.keys.map { ($0, file($0, nil), threads($0)) }
    archives.removeAll()
    return Self.readSummaries(sources).compactMap { summary in
      guard let role = summary["role"] as? String else { return nil }
      let thread = summary["thread"] as? String
      guard let digest = try? fingerprint(file(role, thread)) else { return nil }
      let key = UUID().uuidString
      let removed = preferences.removed?[role] != nil
      archives[key] = Archive(role: role, thread: thread, removed: removed, digest: digest)
      var row = summary
      row["archive"] = key
      row["name"] = names[role]
      if removed { row["role"] = nil; row["thread"] = nil }
      return row
    }
  }

  func changeArchive(_ args: [String: Any], restore: Bool) throws -> String {
    guard let key = args["archive"] as? String, let item = archives[key],
          item.removed == (preferences.removed?[item.role] != nil) else { throw GuestInputError.invalid }
    let source = file(item.role, item.thread)
    guard try fingerprint(source) == item.digest else { throw GuestInputError.invalid }
    let manager = FileManager.default
    var id = ""
    if restore {
      guard let role = args["role"] as? String, role != item.role,
            roles.contains(where: { $0.id == role }) else { throw GuestInputError.invalid }
      id = UUID().uuidString
      try manager.createDirectory(at: threads(role), withIntermediateDirectories: true,
                                  attributes: [.posixPermissions: 0o700])
      guard try threads(role).resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink == false
        else { throw GuestInputError.invalid }
      try manager.moveItem(at: source, to: file(role, id))
    } else {
      guard item.removed else { throw GuestInputError.invalid }
      let rows = try Self.messages(at: source)
      try manager.removeItem(at: source)
      removeImages(rows)
    }
    archives[key] = nil
    if item.removed, Self.readSummaries([(item.role, file(item.role, nil), threads(item.role))]).isEmpty {
      try? update { $0.removed?[item.role] = nil }
    }
    return id
  }

  func removeGuestRole(_ id: String) throws {
    let original = preferences.roles
    guard id.hasPrefix("local:"), let role = original.first(where: { $0.id == id }) else {
      throw GuestInputError.invalid
    }
    let positions = preferences.positions
    try update {
      $0.roles.removeAll { $0.id == id }
      if let model = role.model { $0.positions?[Self.hash(id + ":" + model.key)] = nil }
    }
    do { try clear(id) }
    catch {
      try update { $0.roles = original; $0.positions = positions }
      throw error
    }
    removeModel(role.model)
  }

  var roleSummaries: [[String: Any]] {
    roles.map { role in
      var row: [String: Any] = role.summary
      if role.id == MacRole.xiaopi.id { row["avatarRevision"] = "builtin" }
      else if let model = role.model, model.live {
        row["avatarRevision"] = Self.hash("\(model.key):\(model.scale):\(model.motion)")
      }
      row["lexiconTone"] = ["高冷", "冷静", "寡言", "简洁", "少言", "活泼", "元气", "搞笑", "调皮", "幽默"]
        .first(where: { role.persona.contains($0) }) ?? ""
      row["editable"] = role.id != MacRole.xiaopi.id
      return row
    }
  }

  func installCard(_ card: [String: Any]) throws {
    guard let id = card["id"] as? String, id != MacRole.xiaopi.id,
          id.range(of: #"\A[A-Za-z0-9][A-Za-z0-9._-]{0,79}\z"#, options: .regularExpression) != nil,
          let name = card["name"] as? String, !name.isEmpty else { throw GuestInputError.invalid }
    guard !roles.contains(where: { $0.id == id }) else { return }
    let description = card["description"] as? String ?? ""
    let prompt = card["prompt"] as? String ?? ""
    let retained = preferences.retained?[id]
    let original = prompt.isEmpty ? description : prompt
    var model = retained?.model
    var position: [Double]?
    if retained == nil, let token = card["modelToken"] as? String {
      guard let spec = card["avatarSpec"] as? [String:Any], let bytes = selectedModel?.bytes,
            SHA256.hash(data:bytes).map({ String(format:"%02x",$0) }).joined() == spec["sha256"] as? String,
            let scale = spec["scale"] as? Double, let motion = spec["motion"] as? Double,
            let x = spec["x"] as? Double, let y = spec["y"] as? Double else { throw GuestInputError.invalid }
      model = try modelChange(["avatar":"replace","token":token,"live":true,"scale":scale,"motion":motion],
                              role:nil,installing:id)
      position = [x,y,scale,1]
    }
    var committed = false
    defer { if !committed, retained == nil { removeModel(model) } }
    let role = MacRole(id: id, name: retained?.name ?? name, description: description,
      persona: retained?.persona ?? original, greeting: retained?.greeting ?? card["greeting"] as? String,
      tags: card["tags"] as? [String], portraitHash: card["portraitHash"] as? String, original: original, photo: retained?.photo,
      voiceHash: card["voiceHash"] as? String, narration: retained?.narration, model: model)
    try update {
      $0.removed?[id] = nil
      $0.retained?[id] = nil
      $0.roles.append(role)
      if let model, let position {
        if $0.positions == nil { $0.positions = [:] }
        $0.positions?[Self.hash(id + ":" + model.key)] = position
      }
    }
    committed = true
    if position != nil { selectedModel = nil }
    archives = archives.filter { $0.value.role != id }
  }

  func selectRolePhoto(_ image: Data, role: String?) -> String {
    let key = UUID().uuidString
    selectedImage = (key, role, image)
    return key
  }

  // Keep prompts out of list responses. Only the editor needs the complete text.
  func localRoles(_ args: [String: Any], tables: [ReviewedApp] = ReviewedApp.tables) throws -> [String: Any] {
    func seatOptions(_ role: MacRole?) -> [String:Any] {
      let options = tables.map { app -> [String:Any] in
        ["entryId":app.rawValue, "seatTitle":app.title, "seatIds":app.seats,
         "seatLabels":app.seatLabels, "seatId":role?.seatBindings?[app.rawValue]?.seat ?? ""]
      }
      if options.count == 1 { return options[0] }
      return ["seatApps":options]
    }
    func revision(_ role: MacRole) -> String {
      let photo = role.photo.map { Self.hash($0.base64EncodedString()) } ?? ""
      let model = role.model.map { "\($0.key)|\($0.scale)|\($0.motion)|\($0.live)" } ?? ""
      let bindings = (role.seatBindings ?? [:]).map { $0.key + ":" + $0.value.version }.sorted().joined(separator:"|")
      let prefix = photo + (role.narration ?? "") + model + bindings
      return Self.hash(prefix + role.id + "\0" + role.name + "\0" + role.persona + "\0" + (role.greeting ?? ""))
    }
    func existing() throws -> MacRole {
      guard let id = args["id"] as? String, id != MacRole.xiaopi.id,
            let role = preferences.roles.first(where: { $0.id == id }) else { throw GuestInputError.invalid }
      return role
    }
    switch (args["page"] as? String, args["action"] as? String) {
    case ("roles", "list"):
      return ["rows": roles.map { role -> [String: Any] in
        var row: [String: Any] = role.summary
        row["local"] = true
        row["builtin"] = role.id == MacRole.xiaopi.id
        row["tags"] = role.tags ?? []
        row["greeting"] = role.greeting
        row["editable"] = role.id != MacRole.xiaopi.id
        row["revision"] = revision(role)
        return row
      }]
    case ("role.create", "begin") where args["id"] == nil:
      return seatOptions(nil).merging(["name":"", "prompt":""]) { _, new in new }
    case ("role.edit", let action?) where ["memories","deleteMemory","approveMemory","revokeMemory"].contains(action):
      let role = try existing()
      var list = preferences.experiences ?? []
      if action != "memories" {
        guard let id = args["memory"] as? String,
              let index = list.firstIndex(where: { $0.id == id && $0.role == role.id })
        else { throw GuestInputError.invalid }
        var item = list.remove(at:index)
        if action != "deleteMemory" {
          item.approved = action == "approveMemory"
          if item.approved { item.text = try memoryText(args) }
          list.insert(item,at:0)
        }
        try update { $0.experiences = list }
      }
      return ["rows":list.filter { $0.role == role.id }.map {
        ["id":$0.id,"text":$0.text,"approved":$0.approved] as [String:Any]
      }]
    case ("role.edit", "begin"):
      let role = try existing()
      var result: [String: Any] = ["name": role.name, "prompt": role.persona, "revision": revision(role),
        "greeting": role.greeting ?? "", "original": role.original ?? ""]
      result["photo"] = role.photo
      result.merge(seatOptions(role)) { _, new in new }
      result["recording"] = role.voiceHash != nil
      result["voice"] = role.narration ?? ""
      return result
    case ("roles", "remove"):
      let role = try existing()
      guard args["revision"] as? String == revision(role) else { throw GuestInputError.invalid }
      let hasHistory = !summaries([role]).isEmpty
      try update {
        if !role.id.hasPrefix("local:"), args["reset"] as? Bool == false {
          if $0.retained == nil { $0.retained = [:] }
          $0.retained?[role.id] = role
        }
        if hasHistory {
          if $0.removed == nil { $0.removed = [:] }
          $0.removed?[role.id] = role.name
        }
        $0.roles.removeAll { $0.id == role.id }
        if let key = role.model?.key, $0.retained?[role.id] == nil {
          $0.positions?[Self.hash(role.id + ":" + key)] = nil
        }
      }
      if preferences.retained?[role.id] == nil { removeModel(role.model) }
    case ("role.create", "save"), ("role.edit", "save"):
      guard let name = args["name"] as? String, let prompt = args["prompt"] as? String else { throw GuestInputError.invalid }
      var id: String?
      if args["page"] as? String == "role.edit" {
        let role = try existing()
        guard args["revision"] as? String == revision(role) else { throw GuestInputError.invalid }
        id = role.id
      } else if args["id"] != nil { throw GuestInputError.invalid }
      let greeting = args["greeting"] as? String ?? ""
      let existingRole = roles.first(where: { $0.id == id })
      var voice = existingRole?.narration
      if let raw = args["voice"] {
        guard let key = raw as? String else { throw ChatVoiceError.invalid }
        voice = try narration(key)
      }
      var image = existingRole?.photo
      switch args["photo"] as? String ?? "keep" {
      case "keep": break
      case "reset": image = nil
      case "set":
        guard let selectedImage, selectedImage.role == id, selectedImage.key == args["selection"] as? String
          else { throw GuestInputError.invalid }
        image = selectedImage.image
      default: throw GuestInputError.invalid
      }
      var choices = [String:String]()
      if let input = args["seatSelections"] {
        guard args["seatId"] == nil, let selections = input as? [String:String] else { throw GuestInputError.invalid }
        choices = selections
      } else if let raw = args["seatId"] {
        guard let seat = raw as? String else { throw GuestInputError.invalid }
        if tables.count == 1 { choices[tables[0].rawValue] = seat }
        else if !seat.isEmpty || !tables.isEmpty { throw GuestInputError.invalid }
      }
      var bindings = existingRole?.seatBindings ?? [:]
      let changed = existingRole?.name != name || existingRole?.persona != prompt
      if changed {
        bindings = bindings.mapValues { MacRole.Binding(seat:$0.seat, version:UUID().uuidString) }
      }
      for (appID, seat) in choices {
        guard let app = tables.first(where: { $0.rawValue == appID && $0.role == .table }) else { throw GuestInputError.invalid }
        if seat.isEmpty { bindings.removeValue(forKey:appID); continue }
        guard app.seats.contains(seat),
              !preferences.roles.contains(where: { $0.id != id && $0.seatBindings?[appID]?.seat == seat })
        else { throw GuestInputError.seatTaken }
        if bindings[appID]?.seat != seat {
          bindings[appID] = MacRole.Binding(seat:seat, version:UUID().uuidString)
        }
      }
      let model = try modelChange(args,role:existingRole)
      var committed = false
      defer {
        if !committed, model?.key != existingRole?.model?.key { removeModel(model) }
      }
      if let id, !id.hasPrefix("local:") {
        guard let index = preferences.roles.firstIndex(where: { $0.id == id }),
              Self.validGuestRole(name, persona: prompt), greeting.unicodeScalars.count <= 8000
          else { throw GuestInputError.invalid }
        let old = preferences.roles[index]
        let original = old.original ?? old.persona
        let edited = MacRole(id: id, name: name.trimmingCharacters(in: .whitespacesAndNewlines),
          description: old.description, persona: prompt.isEmpty ? original : prompt, greeting: greeting,
          tags: old.tags, portraitHash: old.portraitHash, original: original, photo: image, voiceHash: old.voiceHash, narration: voice, model: model, seatBindings: bindings)
        try update { $0.roles[index] = edited }
      } else {
        try saveGuestRole(id, name: name, persona: prompt, greeting: greeting, photo: image, narration: voice, model: model, bindings: bindings)
      }
      committed = true
      if let old = existingRole?.model, let id,
         model?.key != old.key || model?.scale != old.scale {
        if model?.key != old.key { removeModel(old) }
        try? update { $0.positions?[Self.hash(id + ":" + old.key)] = nil }
      }
      selectedImage = nil
      selectedModel = nil
    default: throw GuestInputError.unavailable
    }
    return [:]
  }
}

/// User interface settings follow the device, independently of the chat account.
enum HostPreferences {
  static let capabilities = ["hostPreferences", "profile.appearance", "profile.language", "profile.network"]
  private static let values = ["profile.appearance": ["auto", "light", "dark"],
                               "profile.language": ["", "zh", "en"]]

  static func value(_ page: String, defaults: UserDefaults = .standard) -> String {
    guard let options = values[page] else { return "" }
    let stored = defaults.string(forKey: "phub." + page) ?? ""
    return options.contains(stored) ? stored : options[0]
  }

  static func handle(_ args: [String: Any], defaults: UserDefaults = .standard) throws -> [String: String] {
    guard let page = args["page"] as? String, let options = values[page]
    else { throw GuestInputError.unavailable }
    switch args["action"] as? String {
    case "read": break
    case "set":
      guard let next = args["value"] as? String, options.contains(next) else { throw GuestInputError.invalid }
      defaults.set(next, forKey: "phub." + page)
    default: throw GuestInputError.invalid
    }
    return ["value": value(page, defaults: defaults)]
  }
}

// Keep the enabled switch separate so removing a custom file restores the
// built-in library without changing the user's preference.
enum HostLexicon {
  static let limit = 2 * 1024 * 1024

  private static let queue = DispatchQueue(label: "phub.host.lexicon", qos: .userInitiated)

  static func request(owner: String, action: String, enabled: Bool?, csv: Data?, selection: URL?,
                      completion: @escaping (Bool, Data?, String?) -> Void) {
    queue.async {
      do {
        let result: (Bool, Data?)
        if action == "import" {
          guard let selection else { return DispatchQueue.main.async { completion(false, nil, "cancelled") } }
          result = (false, try readFile(selection))
        } else {
          result = try settings(owner: owner, action: action, enabled: enabled, csv: csv)
        }
        DispatchQueue.main.async { completion(result.0, result.1, nil) }
      } catch {
        let code = (error as? GuestInputError)?.rawValue ?? "failed"
        DispatchQueue.main.async { completion(false, nil, code) }
      }
    }
  }

  static func readFile(_ url: URL) throws -> Data {
    let access = url.startAccessingSecurityScopedResource()
    defer { if access { url.stopAccessingSecurityScopedResource() } }
    let info = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
    guard info.isRegularFile == true, info.isSymbolicLink != true,
          (1...limit).contains(info.fileSize ?? 0) else { throw GuestInputError.invalid }
    guard let input = InputStream(url: url) else { throw GuestInputError.invalid }
    input.open()
    defer { input.close() }
    var data = Data()
    var chunk = [UInt8](repeating: 0, count: 8192)
    while true {
      let n = input.read(&chunk, maxLength: 8192)
      guard n >= 0, data.count + n <= limit else { throw GuestInputError.invalid }
      if n == 0 { break }
      data.append(contentsOf: chunk.prefix(n))
    }
    guard data.count == info.fileSize else { throw GuestInputError.invalid }
    return data
  }

  static func settings(owner: String, action: String, enabled: Bool?, csv: Data?, root: URL? = nil) throws -> (Bool, Data?) {
    let manager = FileManager.default
    let base = try root ?? manager.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
    var folder = base.appendingPathComponent("PHub/Lexicons/" + MacConversations.hash(owner), isDirectory: true)
    let file = folder.appendingPathComponent("custom.csv")
    let flag = folder.appendingPathComponent("enabled")
    func save(_ bytes: Data, to url: URL) throws {
      try manager.createDirectory(at: folder, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
      var options = URLResourceValues()
      options.isExcludedFromBackup = true
      try folder.setResourceValues(options)
      try bytes.write(to: url, options: .atomic)
    }
    func remove(_ url: URL) throws {
      if manager.fileExists(atPath: url.path) { try manager.removeItem(at: url) }
    }
    switch action {
    case "read": break
    case "set":
      guard let enabled else { throw GuestInputError.invalid }
      if enabled { try save(Data([1]), to: flag) } else { try remove(flag) }
    case "install":
      guard let csv, (1...limit).contains(csv.count) else { throw GuestInputError.invalid }
      try save(csv, to: file)
    case "remove": try remove(file)
    default: throw GuestInputError.invalid
    }
    let bytes = manager.fileExists(atPath: file.path) ? try readFile(file) : nil
    return (manager.fileExists(atPath: flag.path), bytes)
  }
}

// The native runner records a visit on readiness or focus. Each fresh visit
// invalidates older UI handles, including a pending hide confirmation.
struct HostVisits {
  private struct Visit: Codable {
    let id: String
    let handle: String
    let time: Int64
    let instance: String?
    var frame: String?
  }

  private let key: String
  private let defaults: UserDefaults

  init(owner: String, defaults: UserDefaults = .standard) {
    key = "phub.visits.v1." + MacConversations.hash(owner)
    self.defaults = defaults
  }

  private var rows: [Visit] {
    guard let data = defaults.data(forKey: key), data.count <= 65536 else { return [] }
    return (try? JSONDecoder().decode([Visit].self, from: data)) ?? []
  }

  @discardableResult
  func update(_ id: String, instance: String, frame: String) -> Bool {
    guard VisitProgressFrame.parse(frame) != nil else { return false }
    var items = rows
    guard let index = items.firstIndex(where: { $0.id == id && $0.instance == instance }) else { return false }
    let next = frame == "c" ? nil : frame
    if items[index].frame == next { return true }
    items[index].frame = next
    guard let data = try? JSONEncoder().encode(items), data.count <= 65536 else { return false }
    defaults.set(data, forKey: key)
    return true
  }

  func record(_ id: String, instance: String? = nil, frame: String? = nil) {
    let time = Int64(Date().timeIntervalSince1970 * 1000)
    let accepted = frame.flatMap { VisitProgressFrame.parse($0)?.isEmpty == false ? $0 : nil }
    let visit = Visit(id: id, handle: UUID().uuidString, time: time, instance: instance, frame: accepted)
    let next = [visit] + Array(rows.filter { $0.id != id }.prefix(99))
    if let data = try? JSONEncoder().encode(next) { defaults.set(data, forKey: key) }
  }

  func handle(_ args: [String: Any]) throws -> [String: Any] {
    let items = rows
    if args["action"] as? String == "list" {
      return ["items": items.map { row -> [String: Any] in
        var value: [String:Any] = ["entryId": row.id, "time": row.time, "handle": row.handle, "steps": 0, "finished": false]
        if let frame = row.frame, let progress = VisitProgressFrame.parse(frame), !progress.isEmpty {
          value["progress"] = progress
        }
        return value
      }]
    }
    guard let token = args["handle"] as? String, let item = items.first(where: { $0.handle == token }) else {
      throw GuestInputError.unavailable
    }
    switch args["action"] as? String {
    case "hide":
      defaults.set(try JSONEncoder().encode(items.filter { $0.handle != token }), forKey: key)
      return [:]
    case "resolve": return ["entryId": item.id]
    default: throw GuestInputError.invalid
    }
  }
}
