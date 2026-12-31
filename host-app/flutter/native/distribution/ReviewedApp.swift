import Foundation
// Only canonical, bounded numeric frames can cross the process and storage boundaries.
enum VisitProgressFrame {
  static func parse(_ frame: String) -> [String:Int]? {
    guard frame.utf8.count <= 22 else { return nil }
    if frame == "c" { return [:] }
    func number(_ text: Substring) -> Int? {
      guard let n = Int32(text), n >= 0, String(n) == text else { return nil }
      return Int(n)
    }
    if frame.first == "p", let value = number(frame.dropFirst()), value <= 100 {
      return ["percent":value]
    }
    let parts = frame.dropFirst().split(separator:"/", omittingEmptySubsequences:false)
    guard frame.first == "r", parts.count == 2, let current = number(parts[0]),
          let total = number(parts[1]), total > 0, current <= total else { return nil }
    return ["current":current, "total":total]
  }
}

// Compiled into both Apple hosts. Only the reviewed catalog can select a helper.
struct ReviewedApp: Sendable {
  enum Role: Sendable {
    case media, table, companion, standard
  }
  enum Engine: String, Sendable { case Lynx, Web, Godot, Phaser }
  let rawValue: String
  let title: String
  let marketId: String
  let updateKey, updatePolicy: String
  let engine: Engine
  let bridge: String
  let manifest: String
  let bundle: String
  let role: Role
  let storage: Bool
  let seats: [String]
  let seatLabels: [String:String]

  init(_ id: String, _ title: String, _ engine: String, _ bridge: String,
       _ manifest: String, _ bundle: String, _ role: Role, _ storage: Bool, _ seats: [String], _ seatLabels: [String:String],
       _ marketId: String = "", _ updateKey: String = "", _ updatePolicy: String = "") {
    self.rawValue = id
    self.title = title
    self.marketId = marketId
    self.updateKey = updateKey
    self.updatePolicy = updatePolicy
    self.engine = Engine(rawValue: engine)!
    self.bridge = bridge
    self.manifest = manifest
    self.bundle = bundle
    self.role = role
    self.storage = storage
    self.seats = seats
    self.seatLabels = seatLabels
  }

  static func lookup(_ id: String) -> ReviewedApp? { all.first { $0.rawValue == id } }
  static func id(for role: Role) -> String { all.first { $0.role == role }?.rawValue ?? "" }
  static let tables = all.filter { $0.role == .table }
  static var onlyTable: ReviewedApp? { tables.count == 1 ? tables[0] : nil }
  static func isTable(_ id: String) -> Bool { lookup(id)?.role == .table }
  static let companions = all.filter { $0.role == .companion }
  var entrypoint: String { engine == .Web ? "index.html" : "main.lynx.bundle" }
  var acceptsScriptUpdate: Bool { (engine == .Lynx || engine == .Web) && !marketId.isEmpty && !updateKey.isEmpty }
  var marketTemplate: Bool { (engine == .Lynx && role != .media) || acceptsScriptUpdate }
  static let templates = all.filter { $0.marketTemplate }
  // A bound project never falls back to a different app on a digest mismatch.
  // Legacy archives can only supply a unique candidate. The caller must still
  // verify the manifest and actual signed bytes before exposing the target.
  static func marketTarget(project: String, title: String? = nil, digest: String? = nil) -> String? {
    let key = project.lowercased()
    guard UUID(uuidString: key) != nil else { return nil }
    if let bound = templates.first(where: { $0.marketId == key }) {
      return digest == nil || digest == bound.bundle ? bound.rawValue : nil
    }
    let possible = templates.filter { row in
      if let digest { return row.bundle == digest }
      guard let title else { return false }
      return row.title.lowercased() == title.lowercased() || row.rawValue == title.lowercased()
    }
    guard possible.count == 1, let row = possible.first, row.marketId.isEmpty else { return nil }
    return row.rawValue
  }

  var files: [String] {
    switch engine {
    case .Lynx: return ["app.json", "main.lynx.bundle"]
    case .Phaser: return ["stars.plist"]
    case .Web: return ["index.html", "minigame.js"]
    case .Godot: return [rawValue + ".pck"]
    }
  }
}

extension ReviewedCounter {
  static var chatServices: [[String: Any]] {
    all.map { ["id":$0.id, "command":$0.command, "reply":$0.reply,
               "minimum":$0.minimum, "maximum":$0.maximum] }
  }

  // Reserved even in builds without an installed counter. Previous commands
  // must never fall through to remote chat after distribution changes.
  static let legacyWireCommand = "/score"
  static func select(_ id: Any?) -> Self? {
    if id == nil { return all.count == 1 ? all.first : nil }
    return all.first { $0.id == id as? String }
  }

  static func isPrivate(_ text: String) -> Bool {
    // Reserve spelling variants for privacy. Dispatch still requires an exact match.
    let candidate = text.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    return candidate == legacyWireCommand || all.contains { $0.command.lowercased() == candidate }
  }
}

// Re-project older download sidecars and live track pages at the model boundary.
enum MediaMetadata {
  typealias Row = [String:Any]

  static func text(_ raw: Any?) -> String? {
    guard let value = raw as? String else { return nil }
    let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty, !trimmed.hasPrefix("//"), !value.contains("://"),
          !value.lowercased().contains("access_token="), !value.contains("\0") else { return nil }
    return value
  }

  private static func time(_ raw: Any?) -> Double? {
    guard let number = raw as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID(),
          number.doubleValue.isFinite else { return nil }
    return number.doubleValue
  }

  static func cue(_ raw: Any?, timed: Bool) -> Row? {
    guard let row = raw as? Row, let value = text(row["text"]), value.utf8.count <= 1280 else { return nil }
    var item: Row = ["text":value]
    if timed {
      guard let from = time(row["from"]), from >= 0, from < 86400 else { return nil }
      item["from"] = from
      if let to = time(row["to"]), to > from, to <= 86400 { item["to"] = to }
    }
    return item
  }

  static func sanitize(_ raw: Row) -> Row {
    var result = Row()
    if let video = raw["video"] as? Row {
      var fields = [String:String]()
      for key in ["title","description","author","part"] {
        if let value = text(video[key]), value.utf8.count <= 880 { fields[key] = value }
      }
      result["video"] = fields
    }
    for kind in ["comments","danmaku","subtitles"] {
      guard let rows = raw[kind] as? [Any] else { continue }
      result[kind] = Array(rows.compactMap { cue($0, timed: kind != "comments") }.prefix(8))
    }
    if let status = raw["trackStatus"] as? Row {
      var states = [String:String]()
      for kind in ["subtitles","danmaku"] {
        if let value = status[kind] as? String,
           ["ready","empty","partial","login_required"].contains(value) { states[kind] = value }
      }
      if !states.isEmpty { result["trackStatus"] = states }
    }
    return result
  }
}

// Native pages own opaque handles. Never fan out a mutating request, or send
// another page's handle to a helper to discover whether it can act on it.
struct MediaRoute {
  typealias Row = [String:Any]
  let current: () -> Bool
  let video: (String, String, @escaping (Row?) -> Void) -> Void
  let permissions: (String?, @escaping (Any?) -> Void) -> Void

  // Main queue only. Preserve focus order even when helpers reply out of order.
  private static func collect<T>(_ pages: [Self], _ send: (Self, @escaping (T?) -> Void) -> Void,
                                 _ done: @escaping ([T]?) -> Void) {
    guard !pages.isEmpty else { return done([]) }
    var values = [Int:T]()
    var completed = Set<Int>()
    for (i, page) in pages.enumerated() {
      send(page) { value in
        guard completed.insert(i).inserted else { return }
        values[i] = value
        guard completed.count == pages.count else { return }
        guard values.count == pages.count, pages.allSatisfy({ $0.current() }) else { return done(nil) }
        done(pages.indices.compactMap { values[$0] })
      }
    }
  }

  /// A window can become preferred again. Never let its former Dart handle come back to life.
  /// Only the native page sees the underlying item UUID.
  final class Focus {
    private var item: String?
    private var alias: String?
    private(set) var epoch = UUID()
    func invalidate() {
      epoch = UUID()
      item = nil
      alias = nil
    }
    fileprivate func expose(_ raw: String?) -> String? {
      guard let raw, UUID(uuidString: raw)?.uuidString == raw else {
        invalidate()
        return nil
      }
      if item != raw {
        invalidate()
        item = raw
        alias = UUID().uuidString
      }
      return alias
    }
    fileprivate func resolve(_ key: String) -> String? { key == alias ? item : nil }
  }

  static func video(_ pages: [Self], _ action: String, _ key: String, focus: Focus? = nil,
                    reply: @escaping (Row?) -> Void) {
    if action.hasPrefix("player:") {
      guard let focus, let item = focus.resolve(key), let page = pages.first, page.current(),
            action.utf8.count <= 160, action.utf8.allSatisfy({ (33...126).contains($0) })
      else { return reply(nil) }
      page.video(action, item) { row in
        reply(page.current() && focus.resolve(key) == item ? row : nil)
      }
      return
    }
    guard ["read","download","downloadUnmetered","inspect","inspection","prepStart","prepNext","pause","resume","discard"].contains(action),
          action == "read" || UUID(uuidString:key)?.uuidString == key else { return reply(nil) }
    guard !pages.isEmpty else { return reply(action == "read" ? [:] : nil) }
    if action == "read" {
      let epoch = focus?.epoch
      collect(pages, { $0.video("read", "", $1) }) { (rows: [Row]?) in
        guard let rows else { return reply(nil) }
        var result = rows.first { $0["candidate"] != nil } ?? [:]
        // Downloads still aggregate across pages. Only the preferred window exposes a player.
        result["authorizedSourceId"] = focus?.epoch == epoch
          ? focus?.expose(rows.first?["authorizedSourceId"] as? String) : nil
        result["jobs"] = rows.flatMap { $0["jobs"] as? [Row] ?? [] }
        reply(result)
      }
      return
    }
    func execute(_ page: Self) {
      guard page.current() else { return reply(nil) }
      page.video(action, key) { row in
        guard page.current(), var result = row else { return reply(nil) }
        // Mutations may be routed to a non-focused page. Only read can expose
        // the preferred player's alias. A job must never replace it with a raw UUID.
        result.removeValue(forKey: "authorizedSourceId")
        reply(result)
      }
    }
    // A previous page's download or subtitle request may outlive it. Even a
    // sole remaining page must prove ownership before receiving the handle.
    collect(pages, { $0.video("inventory", "", $1) }) { (rows: [Row]?) in
      guard let rows, rows.allSatisfy({ $0["handles"] is [String] }) else { return reply(nil) }
      let matches = rows.indices.filter { (rows[$0]["handles"] as? [String])?.contains(key) == true }
      guard matches.count == 1, let index = matches.first else { return reply(nil) }
      execute(pages[index])
    }
  }

  static func permissions(_ pages: [Self], _ revoke: String?, reply: @escaping (Any?) -> Void) {
    if let revoke, UUID(uuidString: revoke)?.uuidString != revoke { return reply(false) }
    collect(pages, { page, receive in page.permissions(nil) { receive($0 as? [Row]) } }) { (lists: [[Row]]?) in
      guard let lists else { return reply(nil) }
      guard let revoke else { return reply(lists.flatMap { $0 }) }
      let matches = lists.indices.filter { i in lists[i].contains { $0["grantId"] as? String == revoke } }
      guard matches.count == 1, let i = matches.first else { return reply(false) }
      pages[i].permissions(revoke) { value in reply(pages[i].current() ? value : nil) }
    }
  }
}


import CryptoKit

/// Detached approval of one replacement script. No code, key, permission or
/// dispatch target is accepted from the server without a matching local policy.
struct LynxApproval: Equatable {
  let text, digest: String
  let bytes: Int
  let expires: Int64

  init?(_ text: String, profile: ReviewedApp, release: String, build: String,
        now: Int64 = Int64(Date().timeIntervalSince1970)) {
    guard text.utf8.count <= 1024, text.utf8.allSatisfy({ (33...126).contains($0) }),
          profile.acceptsScriptUpdate, profile.updateKey.count == 130,
          profile.updatePolicy.count == 64 else { return nil }
    let fields = text.components(separatedBy: "|")
    guard fields.count == 10, fields[0] == (profile.engine == .Web ? "phub-web-v1" : "phub-lynx-v1"), fields[1] == profile.marketId,
          fields[2] == release, fields[3] == build, UUID(uuidString: release) != nil,
          UUID(uuidString: build) != nil, fields[4] == profile.updatePolicy,
          fields[5].count == 64, fields[5].allSatisfy({ "0123456789abcdef".contains($0) }),
          let size = Int(fields[6]), String(size) == fields[6], (1...(4 << 20)).contains(size),
          let start = Int64(fields[7]), let end = Int64(fields[8]),
          String(start) == fields[7], String(end) == fields[8],
          start > 0, start <= now, now < end, end - start <= 90 * 86400,
          let signature = Data(base64Encoded: fields[9]), signature.base64EncodedString() == fields[9],
          let proof = try? P256.Signing.ECDSASignature(derRepresentation: signature)
    else { return nil }
    var point = Data()
    var hex = profile.updateKey[...]
    while !hex.isEmpty {
      guard let byte = UInt8(hex.prefix(2), radix: 16) else { return nil }
      point.append(byte)
      hex = hex.dropFirst(2)
    }
    let payload = Data(fields.dropLast().joined(separator: "|").utf8)
    guard let key = try? P256.Signing.PublicKey(x963Representation: point),
          key.isValidSignature(proof, for: payload) else { return nil }
    self.text = text
    digest = fields[5]
    bytes = size
    expires = end
  }

  static func unpack(_ data: Data, profile: ReviewedApp) -> (grant: Self, script: Data)? {
    guard data.count <= (4 << 20) + 1024, let end = data.prefix(1024).firstIndex(of: 10),
          let line = String(data: data[..<end], encoding: .ascii) else { return nil }
    let fields = line.components(separatedBy: "|")
    guard fields.count == 10,
          let grant = Self(line, profile: profile, release: fields[2], build: fields[3])
    else { return nil }
    let script = Data(data[(end + 1)...])
    return grant.matches(script) ? (grant, script) : nil
  }

  func matches(_ data: Data) -> Bool {
    data.count == bytes && SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined() == digest
  }
}

/// One approved companion window. The helper never supplies a model ID or endpoint.
final class CompanionChannel {
  struct Request: Decodable {
    let id, engine, prompt, persona, role: String
    let permit: String?
  }
  typealias Start = (Request, @escaping (String?) -> Void) -> (() -> Void)?
  private var pending: String?
  private var stop: (() -> Void)?

  func cancel() {
    pending = nil
    let previous = stop
    stop = nil
    previous?()
  }

  func receive(_ frame: String, start: Start, send: @escaping (String) -> Void) {
    guard frame.utf8.count <= 16384, let data = Data(base64Encoded: frame) else { return }
    if let control = try? JSONDecoder().decode([String:String].self, from: data),
       let id = control["cancel"] {
      if id == pending { cancel() }
      return
    }
    guard let request = try? JSONDecoder().decode(Request.self, from: data),
          UUID(uuidString: request.id) != nil, pending == nil,
          ["cloud", "custom", "apple"].contains(request.engine),
          (1...2000).contains(request.prompt.utf16.count), request.persona.unicodeScalars.count <= 16200,
          (1...256).contains(request.role.utf8.count) else { return }
    pending = request.id
    let finish: (String?) -> Void = { [weak self] text in
      guard let self, self.pending == request.id else { return }
      self.pending = nil
      self.stop = nil
      let line = String((text ?? "").prefix(80))
      if let bytes = try? JSONEncoder().encode(["id": request.id, "text": line]), bytes.count <= 3072 {
        send(bytes.base64EncodedString())
      }
    }
    let cancel = start(request, finish)
    if pending == request.id {
      stop = cancel
      if cancel == nil { finish(nil) }
    }
  }

  deinit { cancel() }
}
