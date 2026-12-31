import Foundation

/// Called on the main queue. A closed log can be polled without retaining the player, media or credentials.
final class MediaSession {
  typealias Row = [String: Any]
  let id = UUID().uuidString
  let owner: String
  let duration: Int
  private(set) var generation = 1
  private(set) var closed = false
  private(set) var roleID: String?
  private(set) var history = [String]()
  private var sequence = 0
  private var events = [Row]()
  private var lastProgress = -Double.infinity
  init(owner: String, duration: Int) {
    self.owner = owner
    self.duration = duration
  }
  func validate(_ args: Row, owner: String, reading: Bool) throws {
    guard owner == self.owner, let handle = args["session"] as? Row,
      handle["id"] as? String == id, let number = handle["generation"] as? NSNumber,
      CFGetTypeID(number) != CFBooleanGetTypeID(), let expected = number as? Int, expected > 0,
      reading ? expected <= generation : (!closed && expected == generation)
    else { throw BusinessError("stale_session") }
  }
  func transport(_ args: Row) throws -> (String, Double) {
    guard let op = args["op"] as? String else { throw BusinessError("invalid") }
    let value: Double
    switch op {
    case "play", "pause": value = 0
    case "seek":
      guard let ms = args["positionMs"] as? NSNumber, CFGetTypeID(ms) != CFBooleanGetTypeID(),
            (0...duration).contains(ms.intValue), ms.doubleValue == Double(ms.intValue)
      else { throw BusinessError("invalid") }
      value = ms.doubleValue
    case "volume", "speed":
      guard let number = args["value"] as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID(),
            (op == "volume" ? 0.0...1.0 : 0.25...4.0).contains(number.doubleValue)
      else { throw BusinessError("invalid") }
      value = number.doubleValue
    default: throw BusinessError("invalid")
    }
    return (op, value)
  }
  func remember(_ reply: String, generation stamp: Int) {
    guard !closed, roleID != nil, generation == stamp, !reply.isEmpty else { return }
    if let next = try? BundledRig.host("watchHistory", ["history":history,"reply":reply])["history"] as? [String] {
      history = next
    }
  }
  func invalidate(clearHistory: Bool) {
    generation += 1
    if clearHistory { history.removeAll() }
  }
  func emit(_ type: String, position: Int, playing: Bool, role: String? = nil, error: String? = nil) {
    guard !closed else { return }
    if type == "watch" || type == "closed" {
      if roleID != role || type == "closed" { history.removeAll() }
      roleID = role
    }
    if type == "closed" { closed = true }
    if type == "progress" {
      let now = ProcessInfo.processInfo.systemUptime
      guard now - lastProgress >= 0.25 else { return }
      lastProgress = now
      if events.last?["type"] as? String == "progress" { events.removeLast() }
    }
    sequence += 1
    var row: Row = ["type": type, "seq": sequence, "generation": generation,
                    "positionMs": max(0, min(position, duration)), "durationMs": duration, "playing": playing]
    row["roleId"] = roleID
    row["error"] = error
    events.append(row)
    if events.count > 32 { events.removeFirst() }
  }
  func snapshot(after: Int? = nil) -> Row {
    var result: Row = ["session": ["id": id, "generation": generation] as Row, "player": events.last ?? [:]]
    if let after { result["events"] = events.filter { ($0["seq"] as? Int ?? 0) > after } }
    return result
  }
}

/// A control lease on an already authorized, mounted player. No AVAsset, credentials,
/// model endpoint, or reference to a page is retained by this session.
final class AuthorizedPlayback {
  typealias Row = MediaSession.Row
  struct State {
    let type: String
    let duration, position, jumps: Int
    var playing: Bool { type == "playing" }
    init?(_ row: Row?) {
      guard let row, let type = row["type"] as? String, ["playing", "paused", "buffering", "ended"].contains(type),
        let duration = row["durationMs"] as? Int, (1...86_400_000).contains(duration),
        let position = row["positionMs"] as? Int, (0...duration).contains(position),
        let jumps = row["jumps"] as? Int, jumps >= 0 else { return nil }
      self.type = type
      self.duration = duration
      self.position = position
      self.jumps = jumps
    }
  }

  let source: String
  let log: MediaSession
  private var state: State
  var pending = false
  init(source: String, owner: String, state: State) {
    self.source = source
    self.state = state
    log = MediaSession(owner: owner, duration: state.duration)
    log.emit("ready", position: state.position, playing: state.playing)
    log.emit(state.type, position: state.position, playing: state.playing)
  }

  static func request(_ owner: String, _ op: String = "state", _ value: Double = 0, _ jumps: Int = 0) -> String {
    "player:\(owner):\(op):\(value):\(jumps)"
  }

  func request(_ args: Row) throws -> (String, String) {
    let (op, value) = try log.transport(args)
    return (op, Self.request(log.owner, op, value, state.jumps))
  }

  func accept(_ next: State, op: String) {
    let jumped = next.jumps != state.jumps
    let changed = next.type != state.type
    if jumped || op == "seek" || op == "pause" || (changed && ["paused", "ended"].contains(next.type)) {
      log.invalidate(clearHistory: true)
    }
    if jumped { log.emit("seeked", position: next.position, playing: next.playing) }
    // AVPlayer may coalesce a seek to the current time and emit no jump. Always
    // report the actual transport state until a seek notification is observed.
    if changed || op != "state" || jumped {
      log.emit(next.type, position: next.position, playing: next.playing)
    } else if next.playing {
      log.emit("progress", position: next.position, playing: true)
    }
    state = next
  }

  func detach() {
    guard !log.closed else { return }
    log.invalidate(clearHistory: true)
    log.emit("closed", position: state.position, playing: state.playing)
  }
}
