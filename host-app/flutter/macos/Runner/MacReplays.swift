import CryptoKit
import Darwin
import Foundation

/// Public game replays and opaque resume targets. Active saves expose
/// only a step count. The runner validates the full save and obtains consent.
final class MacReplays {
  // Only sealed public events are passed to the reviewed format. Never
  // interpret a script, a template in the save, or the contents of a field.
  private typealias Object = [String:Any]
  private static let formats = ReviewedApp.replayFormats.compactMapValues {
    (try? JSONSerialization.jsonObject(with:Data($0.utf8))) as? Object
  }

  private static func field(_ event: Object, _ key: String, join: String = "") -> String? {
    var value: Any = event
    for part in key.split(separator:".") {
      guard let next = (value as? Object)?[String(part)] else { return nil }
      value = next
    }
    if let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID(),
       let integer = Int64(number.stringValue) { return String(integer) }
    if let strings = value as? [String], !join.isEmpty, strings.count <= 256,
       strings.allSatisfy({ !$0.isEmpty }) { value = strings.joined(separator:join) }
    guard let text = value as? String, (1...8192).contains(text.utf8.count), !text.utf8.contains(0) else { return nil }
    return text
  }

  private static func render(_ lines: [[Any]], event: Object, history: [Object]) -> String? {
    var output = [String]()
    var remaining = 8192
    line: for parts in lines {
      var text = ""
      for part in parts {
        if let literal = part as? String { text += literal; continue }
        guard let token = part as? Object, let key = token["field"] as? String else { return nil }
        let join = token["join"] as? String ?? ""
        if token["history"] as? Bool == true {
          let values = history.compactMap { field($0,key) }
          guard !values.isEmpty else { continue line }
          text += values.joined(separator:join)
        } else if let value = field(event,key,join:join) { text += value }
        else { continue line }
        if text.utf8.count > remaining { return nil }
      }
      remaining -= text.utf8.count + (output.isEmpty ? 0 : 1)
      guard remaining >= 0 else { return nil }
      output.append(text)
    }
    return output.isEmpty ? nil : output.joined(separator:"\n")
  }

  private static func projected(_ bytes: Data, app: ReviewedApp) throws -> Data {
    guard let format = formats[app.rawValue], format["bundle"] as? String == app.bundle,
          let lines = format["lines"] as? [[Any]], let mark = format["highlight"] as? String,
          let keys = format["result"] as? [String] else { return bytes }
    guard var row = try JSONSerialization.jsonObject(with:bytes) as? Object,
          var steps = row["steps"] as? [[Object]], steps.count <= 256,
          let outcome = row["result"] as? Object else { throw Failure.invalid }
    func result(_ value: Object) -> Object {
      guard value["summary"] == nil else { return value }
      var copy = value
      let text = keys.compactMap { field(value,$0) }.joined(separator:"\n\n")
      if (1...8192).contains(text.utf8.count) { copy["summary"] = text }
      return copy
    }
    row["result"] = result(outcome)
    var history = [Object]()
    for i in steps.indices {
      guard steps[i].count == 1 else { throw Failure.invalid }
      let event = steps[i][0]
      history.append(event)
      if let end = event["result"] as? Object { steps[i][0]["result"] = result(end) }
      else if event["summary"] == nil {
        steps[i][0]["summary"] = render(lines,event:event,history:history)
        if event["highlight"] == nil { steps[i][0]["highlight"] = field(event,mark) != nil }
      }
    }
    row["steps"] = steps
    return try JSONSerialization.data(withJSONObject:row)
  }

  private struct Outcome: Decodable, Equatable {
    let label: String
    let summary: String?
    var text: String { summary ?? label }
  }

  private struct Event: Decodable {
    let revision: Int
    let seat, line, summary: String?
    let highlight: Bool?
    let result: Outcome?
  }

  private struct Game: Decodable {
    let seal: String
    let bindings: [String:String]?
    let watch: Bool?
    let steps: [[Event]]
    let result: Outcome

    var valid: Bool {
      guard seal.utf8.count == 64, seal.allSatisfy({ $0.isASCII && $0.isHexDigit }),
            (1...256).contains(steps.count), (1...16384).contains(result.text.utf8.count) else { return false }
      for (index, batch) in steps.enumerated() {
        guard batch.count == 1, let event = batch.first, event.revision == index + 1 else { return false }
        if index == steps.count - 1 { return event.result == result }
        guard event.result == nil else { return false }
        if let summary = event.summary {
          guard (1...16384).contains(summary.utf8.count) else { return false }
        } else if event.line == nil || event.seat == nil { return false }
      }
      return false
    }

    var evidence: [Int] { steps.indices.filter { steps[$0][0].highlight == true } }

    func describe(_ index: Int) -> String {
      guard index < steps.count else { return result.text }
      let event = steps[index][0]
      if let outcome = event.result { return outcome.text }
      if let summary = event.summary { return summary }
      return (event.seat ?? "") + "　" + (event.line ?? "")
    }
  }

  private struct Active: Decodable {
    struct Revision: Decodable { let revision: Int }
    let release: String
    let records: [Revision]
    var valid: Bool {
      !release.isEmpty && records.count <= 256 &&
        records.enumerated().allSatisfy { $0.element.revision == $0.offset + 1 }
    }
  }

  private struct Record {
    let app: ReviewedApp
    let name, handle, version: String
    let created: Int64
    let game: Game?
    let steps: Int
    var key: String { String(name.dropLast(7)) }
    var item: [String: Any]? {
      guard let game else { return nil }
      var item: [String:Any] = ["id": handle, "title": app.title, "created": created,
                                "label": game.result.label, "hasMemories": false]
      item["watch"] = game.watch
      return item
    }
  }

  private let defaults: UserDefaults
  // Retain the original account-only keys solely for the game that created them.
  private func legacyNamespace(_ app: ReviewedApp) -> Bool { app.rawValue == ReviewedApp.legacyTableID }
  private func hiddenKey(_ app: ReviewedApp) -> String {
    "phub.hiddenReplays.v1." + owner + (legacyNamespace(app) ? "" : "." + app.rawValue)
  }
  private let tables: [ReviewedApp]
  private let root: URL
  private let owner: String
  private let lock = NSLock()
  private var revoked = false
  private let queue = DispatchQueue(label: "phub.replays", qos: .userInitiated)
  // Only access on the serial queue. A handle is bound to both name and content.
  private var names = [String: (ReviewedApp, String)]()
  enum Failure: Error { case unavailable, busy, invalid }

  init(owner: String, tables: [ReviewedApp] = ReviewedApp.tables, defaults: UserDefaults = .standard, root: URL = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]) {
    self.tables = tables.filter { $0.role == .table }
    self.defaults = defaults
    self.root = root
    self.owner = owner
  }

  func revoke() {
    lock.lock()
    revoked = true
    lock.unlock()
  }

  func request(_ args: [String: Any], reply: @escaping (Result<[String: Any], Error>) -> Void) {
    queue.async {
      let result = Result { try self.handle(args) }
      DispatchQueue.main.async { reply(result) }
    }
  }

  private func directory(_ app: ReviewedApp) throws -> Int32 {
    guard owner.utf8.count == 64, owner.allSatisfy({ $0.isASCII && $0.isHexDigit }) else { throw Failure.invalid }
    let flags = O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC
    var fd = open(root.path, flags)
    guard fd >= 0 else { throw Failure.unavailable }
    for component in ["PHub-Game-v1", owner, app.rawValue] {
      let child = openat(fd, component, flags)
      let missing = errno == ENOENT
      close(fd)
      if child < 0 && !missing { throw Failure.unavailable }
      if child < 0 { return -1 }
      fd = child
    }
    return fd
  }

  private func load(_ fd: Int32, app: ReviewedApp, name: String) -> Record? {
    let active = name.hasSuffix(".active")
    let key = String(name.dropLast(7))
    guard active || name.hasSuffix(".replay"), UUID(uuidString: key)?.uuidString == key else { return nil }
    let input = openat(fd, name, O_RDONLY | O_NONBLOCK | O_CLOEXEC | O_NOFOLLOW)
    guard input >= 0 else { return nil }
    defer { close(input) }
    var info = stat()
    guard fstat(input, &info) == 0, info.st_mode & mode_t(S_IFMT) == mode_t(S_IFREG), info.st_nlink == 1,
          info.st_size > 0, info.st_size <= 1024 * 1024 else { return nil }
    var bytes = Data(count: Int(info.st_size))
    let complete = bytes.withUnsafeMutableBytes { (buffer: UnsafeMutableRawBufferPointer) -> Bool in
      var offset = 0
      while offset < buffer.count {
        let count = Darwin.read(input, buffer.baseAddress!.advanced(by: offset), buffer.count - offset)
        if count < 0 && errno == EINTR { continue }
        if count <= 0 { return false }
        offset += count
      }
      return true
    }
    guard complete else { return nil }
    let game: Game?
    let steps: Int
    if active {
      guard let save = try? JSONDecoder().decode(Active.self, from: bytes), save.valid else { return nil }
      steps = save.records.count
      game = nil
    } else {
      let decoder = JSONDecoder()
      guard let replay = try? decoder.decode(Game.self, from: Self.projected(bytes,app:app)), replay.valid else { return nil }
      game = replay
      steps = replay.steps.count
    }
    let digest = SHA256.hash(data: Data((owner + name).utf8) + bytes)
    let version = digest.map { String(format: "%02x", $0) }.joined()
    // Keep the helper's content check stable while scoping public handles by app.
    let handle = legacyNamespace(app) ? version : SHA256.hash(data: Data((app.rawValue + ":" + version).utf8))
      .map { String(format:"%02x",$0) }.joined()
    let time = Int64(info.st_mtimespec.tv_sec) * 1000 + Int64(info.st_mtimespec.tv_nsec / 1_000_000)
    return Record(app:app, name:name, handle:handle, version:version, created: time, game: game, steps: steps)
  }

  func handle(_ args: [String: Any]) throws -> [String: Any] {
    guard let action = args["action"] as? String, ["list", "read", "saveMemory", "delete", "recent", "replay", "hide", "restore", "resume"].contains(action) else {
      throw Failure.invalid
    }
    if action != "list" && action != "recent" {
      guard let id = args["id"] as? String, let (app,name) = names[id] else { throw Failure.unavailable }
      let fd = try directory(app)
      guard fd >= 0 else { throw Failure.unavailable }
      defer { close(fd) }
      let hiddenKey = hiddenKey(app)
      // The helper replaces complete images atomically. Only deletion
      // needs its write lock, so browsing cannot interrupt a live commit.
      if action == "delete" && flock(fd, LOCK_EX | LOCK_NB) != 0 { throw Failure.busy }
      defer { if action == "delete" { _ = flock(fd, LOCK_UN) } }
      guard let row = load(fd, app:app, name:name), row.handle == id else { throw Failure.unavailable }
      let decision = try BundledRig.host("replayAction", [
        "action":action, "finished":row.game != nil,
        "hidden":defaults.stringArray(forKey:hiddenKey)?.contains(row.key) == true
      ])
      let next = decision["next"] as? String
      if next == "resume" {
        return ["entryId":app.rawValue, "selection":row.key + " " + row.version]
      }
      if next == "page" || next == "full", let game = row.game {
        var page = try BundledRig.host("replay", [
          "turns": game.steps.indices.map(game.describe), "result":game.result.text,
          "evidence":game.evidence, "step":args["step"] as? Int ?? 0, "full":next == "full"
        ])
        page.removeValue(forKey:"ok")
        if next == "full" { return page }
        page["entryId"] = app.rawValue
        page["bindings"] = game.bindings ?? [:]
        page["events"] = game.steps.flatMap { turn in
          turn.compactMap { event -> [String:String]? in
            guard let seat = event.seat, let line = event.line else { return nil }
            return ["seat":seat,"line":line]
          }
        }
        return page
      }
      lock.lock()
      defer { lock.unlock() }
      guard !revoked else { throw Failure.unavailable }
      var hidden = Set(defaults.stringArray(forKey: hiddenKey) ?? [])
      if next == "hide" || next == "restore" {
        if next == "hide" { hidden.insert(row.key) } else { hidden.remove(row.key) }
        defaults.set(Array(hidden), forKey: hiddenKey)
        return [:]
      }
      guard next == "delete", unlinkat(fd, name, 0) == 0 else { throw Failure.unavailable }
      if hidden.remove(row.key) != nil { defaults.set(Array(hidden), forKey: hiddenKey) }
    }
    var rows = [(Int64,[String:Any])]()
    var next = [String:(ReviewedApp,String)]()
    var withGames = Set<String>()
    for app in tables {
      let fd = try directory(app)
      if fd < 0 { continue }
      defer { close(fd) }
      let copy = dup(fd)
      guard copy >= 0 else { throw Failure.unavailable }
      guard let stream = fdopendir(copy) else { close(copy); throw Failure.unavailable }
      defer { closedir(stream) }
      let hidden = Set(defaults.stringArray(forKey:hiddenKey(app)) ?? [])
      while let entry = readdir(stream) {
        let length = Int(entry.pointee.d_namlen)
        let name = withUnsafeBytes(of: entry.pointee.d_name) {
          String(decoding: $0.prefix(length), as: UTF8.self)
        }
        if let row = load(fd, app:app, name:name) {
          guard next[row.handle] == nil else { throw Failure.invalid }
          next[row.handle] = (app,row.name)
          withGames.insert(app.rawValue)
          if action == "recent" {
            if !hidden.contains(row.key) {
              let item: [String: Any] = ["entryId":app.rawValue, "time":row.created,
                "handle":"game:" + row.handle, "label":String(row.name.prefix(4)).uppercased(),
                "steps":row.steps, "finished":row.game != nil]
              rows.append((row.created, item))
            }
          } else if let item = row.item { rows.append((row.created, item)) }
        }
      }
    }
    names = next
    return ["gameEntries":Array(withGames), "hasGames":!names.isEmpty, "items":(action == "recent" ? rows.sorted { $0.0 > $1.0 } : rows).map { $0.1 }]
  }
}
