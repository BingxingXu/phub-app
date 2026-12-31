import Foundation

@main
private struct MacRuntimeTests {
  typealias Row = [String: Any]
  static let key = String(repeating: "a", count: 64)
  static let alternate = String(repeating: "0", count: 64)
  static let entries = [
    "ice-x": ("Lynx", "gameIntro"), "libretv": ("Lynx", "setNavigationBarColor"),
    "bililite": ("Lynx", "ready"), "silent-seven": ("Lynx", "ready"),
    "orbit-tap": ("Godot", "orbitStatus"), "meow-html": ("Web", "ready"),
    "phaser-stars": ("Phaser", "snapshot")
  ]
  static let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
  static let frame = Data(#"{"op":"stop","id":"283D1301-FB24-4F42-9DA7-D43194BA8ED1","stream":"1341D1D2-3578-468D-86AD-7576C1F6410E"}"#.utf8).base64EncodedString()

  static func executable(_ helper: String) -> URL {
    root.appendingPathComponent("Helpers/PHub " + helper + ".app/Contents/MacOS/PHub" + helper)
  }

  static func mark(_ command: String, pid: Int32) -> URL {
    root.appendingPathComponent(command + "-" + String(pid))
  }

  static func helper(_ path: URL) throws {
    let args = CommandLine.arguments
    guard let (helper, bridge) = entries[args[1]], path.lastPathComponent == "PHub" + helper else { exit(64) }
    if helper == "Web" || helper == "Lynx" || helper == "Godot" {
      guard args.count == 3 && [key, alternate].contains(args[2]) else { exit(65) }
    } else if args.count != 2 { exit(66) }
    let folder = (0..<5).reduce(path) { current, _ in current.deletingLastPathComponent() }
    let mode = try String(contentsOf: folder.appendingPathComponent("mode"), encoding: .utf8)
    func say(_ text: String) { FileHandle.standardOutput.write(Data(text.utf8)) }
    func record(_ command: String) throws {
      try Data().write(to: folder.appendingPathComponent(command + "-" + String(getpid())))
    }
    if mode == "progress" { say("PHUB progress r0/12\nPHUB progress p101\n") }
    if mode == "quit" { exit(0) }
    if mode == "error" { say("PHUB error sensitive-detail\n"); exit(31) }
    if mode == "hang" { signal(SIGTERM, SIG_IGN) }
    if mode == "flood" {
      say("PHUB coach " + String(repeating: "A", count: 256000) + "\n")
      say("PHUB coach !bad\nPHUB coach W10=\nPHUB coach e30=\nPHUB coach " + frame + "\r\n")
    }
    if mode != "no-screen" { say("PHUB firstScreen\n") }
    say("PHUB bridge " + (mode == "hang" ? "wrong" : bridge) + "\n")
    if mode == "flood" { say("PHUB coach " + frame + "\n") }
    if mode == "progress" {
      say("PHUB progress p47\nPHUB progress p47\nPHUB progress r2/1\nPHUB progress c\n")
    }
    if mode == "clean" { exit(0) }
    if mode == "hang" { sleep(8); exit(99) }
    let rpc = "283D1301-FB24-4F42-9DA7-D43194BA8ED1 "
    let large = Data(String(repeating:"测", count:20000).utf8).base64EncodedString()
    if mode == "rig" {
      say("PHUB rpc+ " + rpc + large.prefix(60000) + "\nPHUB rpc " + rpc + large.dropFirst(60000) + "\n")
    }
    var prefix = false
    while let command = readLine() {
      if mode == "rig", command == "rpc+ " + rpc + large.prefix(60000) {
        prefix = true
        continue
      }
      if mode == "rig", prefix, command == "rpc " + rpc + large.dropFirst(60000) {
        try record("rig")
        continue
      }
      if mode == "companion", command == "companion-engine cloud" {
        let event = ["id": "283D1301-FB24-4F42-9DA7-D43194BA8ED1", "role":"player", "engine":"cloud",
                     "prompt":String(repeating:"赢", count:1800), "persona":String(repeating:"好", count:480)]
        say("PHUB companion " + (try JSONEncoder().encode(event)).base64EncodedString() + "\n")
      } else if mode == "companion", command == "companion-access" {
        try record("companion-access")
      } else if mode == "companion", command.hasPrefix("companion ") {
        let data = Data(base64Encoded: String(command.dropFirst(10)))!
        let response = try JSONDecoder().decode([String:String].self, from: data)
        if response["text"] == "恭喜" { try record("companion") }
      } else if command == "focus" { try record("focus") }
      else if command == "weight qwen" && ["ice-x", "silent-seven", "orbit-tap"].contains(args[1]) { try record("weight") }
      else if command == "revoke" { try record("revoke") }
      else if command == "coach " + frame { try record("coach") }
      else { exit(78) }
    }
    if mode == "lag" { usleep(90000) }
    exit(0)
  }

  static func mode(_ value: String) throws {
    try value.write(to: root.appendingPathComponent("mode"), atomically: true, encoding: .utf8)
  }

  static func wait(_ label: String, _ test: () -> Bool) {
    let until = Date().addingTimeInterval(6)
    while !test() && Date() < until { RunLoop.main.run(until: Date().addingTimeInterval(0.01)) }
    precondition(test(), label)
  }

  static func rejected(_ code: String, _ run: () throws -> Void) {
    do { try run(); preconditionFailure("unexpected success") }
    catch let error as MacRuntimeError { precondition(error.code == code, error.code) }
    catch { preconditionFailure("unexpected error") }
  }

  static func close(_ manager: RuntimeManager, _ row: Row) throws {
    try manager.close(id: row["entryId"] as! String, sessionId: row["sessionId"] as! String,
                      generation: row["generation"] as! Int)
  }

  static func closed(_ pid: Int32) -> Bool { kill(pid, 0) == -1 && errno == ESRCH }

  static func progressReports(_ app: String) throws {
    try mode("progress")
    let m = RuntimeManager(contents: root)
    defer { m.shutdown() }
    var events = [String]()
    var instance: String?
    m.onVisit = { owner, id, session, frame in
      precondition(owner == key && id == app)
      instance = session
      events.append(frame ?? "missing")
    }
    m.onProgress = { owner, id, session, frame in
      precondition(owner == key && id == app && instance == session)
      events.append(frame)
    }
    let row = try m.open(id: app, requestId: "progress", storageKey: key)
    wait("progress reports") { events.last == "c" }
    precondition(instance == row["sessionId"] as? String && events == ["r0/12", "p47", "c"])
    try close(m, row)
    wait("progress helper closed") { m.allReaped }
    print("PASS \(app) recent progress before and after ready, invalid and duplicate frames")
  }

  static func catalog() throws {
    let m = RuntimeManager(contents: root)
    defer { m.shutdown() }
    var seq = 0
    var partial = Set<String>()
    m.onState = { row in
      let next = row["seq"] as! Int
      precondition(next > seq && Thread.isMainThread)
      seq = next
      let both = row["firstScreen"] as! Bool && row["bridged"] as! Bool
      if row["state"] as? String == "ready" { precondition(both) }
      if row["state"] as? String == "opening", row["firstScreen"] as! Bool {
        precondition(!both)
        partial.insert(row["entryId"] as! String)
      }
      precondition(row["storageKey"] == nil && row["requestId"] == nil)
    }
    rejected("invalid") { _ = try m.open(id: "../unknown", requestId: "q", storageKey: key) }
    for bad in ["", String(key.dropFirst()), key.uppercased(), key + "\n"] {
      rejected("invalid") { _ = try m.open(id: "ice-x", requestId: "q", storageKey: bad) }
    }
    rejected("invalid") { _ = try m.open(id: "ice-x", requestId: "", storageKey: key) }
    for id in entries.keys {
      let first = try m.open(id: id, requestId: id, storageKey: key)
      let second = try m.open(id: id, requestId: id, storageKey: key)
      precondition(first["state"] as? String == "opening" && first["reused"] as? Bool == false)
      precondition(second["sessionId"] as? String == first["sessionId"] as? String && second["reused"] as? Bool == true)
    }
    wait("seven ready") { m.snapshot().filter { $0["state"] as? String == "ready" }.count == entries.count }
    let ready = m.snapshot()
    let pids = ready.map { Int32($0["pid"] as! Int) }
    precondition(Set(pids).count == entries.count && partial.count == entries.count)
    rejected("stale_session") { _ = try m.open(id: "ice-x", requestId: "libretv", storageKey: key) }
    rejected("stale_session") { _ = try m.open(id: "ice-x", requestId: "wrong", storageKey: alternate) }
    for item in ready {
      let id = item["entryId"] as! String
      let reused = try m.open(id: id, requestId: "again-" + id, storageKey: key)
      precondition(reused["pid"] as? Int == item["pid"] as? Int)
    }
    wait("focus") { pids.allSatisfy { FileManager.default.fileExists(atPath: mark("focus", pid: $0).path) } }
    for row in ready { try close(m, row) }
    wait("closed") { !m.hasActive }
    precondition(pids.allSatisfy(closed) && m.snapshot().allSatisfy { $0["state"] as? String == "closed" })
    let retry = try m.open(id: "ice-x", requestId: "ice-x", storageKey: key)
    precondition(!m.hasActive && retry["state"] as? String == "closed")
    print("PASS seven allowlisted launches, exact argv, dual readiness, request idempotency, focus, EOF and reaping")
  }

  static func transport() throws {
    let m = RuntimeManager(contents: root)
    defer { m.shutdown() }
    try mode("flood")
    var coach = [Int32]()
    var exited = [Int32]()
    m.onCoach = { pid, payload in
      precondition(payload == frame)
      coach.append(pid)
    }
    m.onCoachExit = { exited.append($0) }
    for id in ["silent-seven", "bililite"] { _ = try m.open(id: id, requestId: id, storageKey: key) }
    wait("coach readiness") { !coach.isEmpty && m.snapshot().allSatisfy { $0["state"] as? String == "ready" } }
    let rows = m.snapshot()
    let pid = Int32(rows[0]["pid"] as! Int)
    let other = Int32(rows[1]["pid"] as! Int)
    precondition(coach == [pid])
    m.sendCoach(pid: other, payload: frame)
    m.sendCoach(pid: pid, payload: frame + "\nfocus")
    m.sendCoach(pid: pid, payload: "W10=")
    m.sendCoach(pid: pid, payload: frame)
    wait("coach command") { FileManager.default.fileExists(atPath: mark("coach", pid: pid).path) }
    m.revokeAll()
    precondition(m.snapshot().isEmpty && exited == [pid])
    m.sendCoach(pid: pid, payload: frame)
    wait("revoke reaped") { !m.hasActive }
    precondition(closed(pid) && closed(other) && exited == [pid])
    precondition(!FileManager.default.fileExists(atPath: mark("coach", pid: other).path))
    precondition(!FileManager.default.fileExists(atPath: mark("focus", pid: pid).path))
    precondition(FileManager.default.fileExists(atPath: mark("revoke", pid: pid).path))
    print("PASS overlong and malformed frames discarded, silent-seven-only coach, revoke and one-time detach")
  }

  static func companion() throws {
    try mode("companion")
    let m = RuntimeManager(contents: root)
    defer { m.shutdown() }
    m.companionEngine = { "cloud" }
    m.startCompanion = { request, reply in
      precondition(request.prompt.count == 1800 && request.engine == "cloud")
      reply("恭喜")
      return nil
    }
    let row = try m.open(id: "ice-x", requestId: "companion", storageKey: key)
    wait("cloud companion reply") {
      guard let pid = m.snapshot().first?["pid"] as? Int else { return false }
      return FileManager.default.fileExists(atPath: mark("companion", pid: Int32(pid)).path)
    }
    m.refreshCompanionAccess()
    wait("companion access changed") {
      guard let pid = m.snapshot().first?["pid"] as? Int else { return false }
      return FileManager.default.fileExists(atPath: mark("companion-access", pid: Int32(pid)).path)
    }
    try close(m, row)
    wait("companion reaped") { m.allReaped }
    print("PASS companion cloud round trip without local weights")
  }

  static func rig() throws {
    try mode("rig")
    let m = RuntimeManager(contents: root)
    defer { m.shutdown() }
    var scope: String?
    var closed = false
    m.onRig = { raw, app, instance, reply in
      precondition(app == "orbit-tap" && raw == String(repeating:"测",count:20000))
      scope = instance
      reply(raw)
    }
    m.onRigClose = { closed = $0 == scope }
    let row = try m.open(id: "orbit-tap", requestId: "rig", storageKey: key)
    wait("Godot Rig reply") {
      guard let pid = m.snapshot().first?["pid"] as? Int else { return false }
      return FileManager.default.fileExists(atPath: mark("rig", pid: Int32(pid)).path)
    }
    try close(m,row)
    wait("Godot Rig closed") { closed && m.allReaped }
    print("PASS Godot Rig transport, long UTF-8 messages and instance close")
  }

  static func failures() throws {
    let m = RuntimeManager(contents: root, timeout: 1, grace: 0.15)
    defer { m.shutdown() }
    for (scenario, expected) in [("error", "runtime_failed"), ("quit", "runtime_failed"),
                                  ("no-screen", "timeout"), ("hang", "timeout"), ("clean", "")] {
      try mode(scenario)
      var pid: Int32 = 0
      m.onState = { row in
        if let number = row["pid"] as? Int, number > 0 { pid = Int32(number) }
        precondition(!String(describing: row).contains("sensitive-detail"))
      }
      _ = try m.open(id: "phaser-stars", requestId: scenario, storageKey: key)
      wait("failure reaped") { !m.hasActive }
      let row = m.snapshot()[0]
      precondition(pid > 0 && closed(pid))
      precondition(row["state"] as? String == (expected.isEmpty ? "closed" : "failed"), scenario)
      precondition((row["errorCode"] as? String ?? "") == expected, scenario)
    }
    print("PASS exit before ready, masked error, missing screen, wrong bridge, timeout and forced cleanup")
  }

  static func isolation() throws {
    try mode("lag")
    let m = RuntimeManager(contents: root)
    var delivered = [String]()
    m.onState = { delivered.append($0["sessionId"] as! String) }
    let old = try m.open(id: "ice-x", requestId: "same", storageKey: key)
    wait("old ready") { m.snapshot()[0]["state"] as? String == "ready" }
    let pid = Int32(m.snapshot()[0]["pid"] as! Int)
    m.revokeAll()
    delivered.removeAll()
    let new = try m.open(id: "ice-x", requestId: "same", storageKey: alternate)
    precondition(new["sessionId"] as? String != old["sessionId"] as? String)
    precondition(new["generation"] as! Int > old["generation"] as! Int)
    rejected("stale_session") { try close(m, old) }
    rejected("stale_session") {
      try m.focus(id: "ice-x", sessionId: new["sessionId"] as! String, generation: old["generation"] as! Int)
    }
    wait("new ready") { m.snapshot()[0]["state"] as? String == "ready" && closed(pid) }
    precondition(delivered.allSatisfy { $0 == new["sessionId"] as? String })
    let live = Int32(m.snapshot()[0]["pid"] as! Int)
    _ = try m.open(id: "orbit-tap", requestId: "cancel-before-start", storageKey: alternate)
    m.shutdown()
    m.shutdown()
    rejected("unavailable") { _ = try m.open(id: "ice-x", requestId: "shutdown", storageKey: alternate) }
    wait("shutdown reaped") { !m.hasActive }
    precondition(m.snapshot().isEmpty && closed(live))
    print("PASS account switch, stale session and generation, delayed exit, shutdown during launch, no surviving helpers")
  }

  // A standalone host with no Flutter engine, using the real signed helpers.
  static func bundled(_ contents: URL) throws {
    let m = RuntimeManager(contents: contents)
    defer { m.shutdown() }
    for id in entries.keys.sorted() {
      _ = try m.open(id: id, requestId: id, storageKey: key)
    }
    let deadline = Date().addingTimeInterval(15)
    while m.snapshot().contains(where: { $0["state"] as? String == "opening" }), Date() < deadline {
      RunLoop.main.run(until: Date().addingTimeInterval(0.05))
    }
    let ready = m.snapshot()
    let pids = Set(ready.compactMap { $0["pid"] as? Int }.map { Int32($0) })
    guard ready.count == entries.count, pids.count == entries.count,
          ready.allSatisfy({ $0["state"] as? String == "ready" && $0["firstScreen"] as? Bool == true
                            && $0["bridged"] as? Bool == true }) else {
      for row in ready {
        print(row["entryId"]!, row["state"]!, row["firstScreen"]!, row["bridged"]!, row["errorCode"] ?? "-")
      }
      m.shutdown()
      wait("cleanup after failed launch") { !m.hasActive }
      throw MacRuntimeError(code: "missing_ready")
    }
    // Outside the sandbox the test script checks loaded frameworks using lsof.
    print("READY_PIDS " + pids.map { String($0) }.joined(separator: ","))
    fflush(stdout)
    RunLoop.main.run(until: Date().addingTimeInterval(4))
    let stillReady = m.snapshot().filter { $0["state"] as? String == "ready" }.count
    m.shutdown()
    wait("real helpers reaped") { !m.hasActive && m.allReaped && pids.allSatisfy(closed) }
    guard stillReady == entries.count else { throw MacRuntimeError(code: "early_exit") }
    print("PASS native-only host, seven signed helpers ready, all reaped")
  }

  static func main() throws {
    if CommandLine.arguments.count == 2, CommandLine.arguments[1] == "--bundled" {
      do { try bundled(Bundle.main.bundleURL.appendingPathComponent("Contents")) }
      catch { print("FAIL native-only host", error); exit(1) }
      return
    }
    let source = URL(fileURLWithPath: CommandLine.arguments[0])
    if CommandLine.arguments.count > 1 { return try helper(source) }
    let fm = FileManager.default
    defer { try? fm.removeItem(at: root) }
    let before = RuntimeManager(contents: root)
    rejected("unavailable") { _ = try before.open(id: "ice-x", requestId: "missing", storageKey: key) }
    for name in Set(entries.values.map { $0.0 }) {
      let binary = executable(name)
      try fm.createDirectory(at: binary.deletingLastPathComponent(), withIntermediateDirectories: true)
      if name == "Lynx" {
        try fm.createSymbolicLink(at: binary, withDestinationURL: source)
        rejected("unavailable") { _ = try before.open(id: "ice-x", requestId: "linked", storageKey: key) }
        try fm.removeItem(at: binary)
      }
      try fm.copyItem(at: source, to: binary)
    }
    try progressReports("bililite")
    try progressReports("orbit-tap")
    try progressReports("meow-html")
    try progressReports("phaser-stars")
    try mode("normal")
    try catalog()
    try transport()
    try companion()
    try rig()
    try failures()
    try isolation()
  }
}
