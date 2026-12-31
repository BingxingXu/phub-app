import Foundation

struct MacRuntimeError: Error {
  let code: String
}

// The signed host chooses the executable, arguments and storage partition.
// Process creation and reaping run off the main queue. The session index,
// state transitions and nonblocking pipe handlers are main-queue confined.
final class RuntimeManager {
  var onRig: ((String, String, String, @escaping (String) -> Void) -> Void)?
  var onRigClose: ((String) -> Void)?
  func rigFrame(_ frame: String, app: String, instance: String, limit: Int = 96000, write: @escaping (String) -> Void) {
    let parts = frame.split(separator:" ",maxSplits:1)
    guard parts.count == 2, UUID(uuidString:String(parts[0])) != nil, parts[1].count <= 87384,
          let bytes = Data(base64Encoded:String(parts[1])), bytes.count <= 65536,
          let raw = String(data:bytes,encoding:.utf8) else { return }
    onRig?(raw,app,instance) { value in
      let reply = value.utf8.count <= limit ? value : "{\"ok\":false,\"error\":\"too_large\"}"
      write("rpc " + parts[0] + " " + Data(reply.utf8).base64EncodedString())
    }
  }
  var onStudio: ((String) -> Void)?
  func studioFrame(_ frame: String) {
    guard frame.utf8.count <= 87384, let bytes = Data(base64Encoded: frame),
          let request = String(data: bytes, encoding: .utf8) else { return }
    onStudio?(request)
  }
  var onPet: ((String) -> Void)?
  var companionEngine: (() -> String?)?
  var startCompanion: CompanionChannel.Start?
  private func sendModel(_ s: Session) {
    if s.entry.companion, let engine = companionEngine?() {
      s.companion.cancel()
      write("companion-engine " + engine, to: s)
    }
    write("weight " + (gameWeight?() ?? (s.entry.helper == "Godot" ? "missing" : "qwen")), to: s)
  }
  var gameWeight: (() -> String?)?
  func refreshCompanionAccess() {
    for s in latest.values where s.state.live && s.entry.companion {
      s.companion.cancel()
      if s.pid > 0 { write("companion-access",to:s) }
    }
  }
  func refreshGameWeight() {
    for s in latest.values where s.state == .ready && s.entry.game {
      sendModel(s)
    }
  }
  var gameBackground: ((String, String, @escaping (String) -> Void) -> Void)?
  var onVisit: ((String, String, String, String?) -> Void)?
  var onProgress: ((String, String, String, String) -> Void)?
  var onState: (([String: Any]) -> Void)?
  var onCoach: ((Int32, String) -> Void)?
  var onCoachExit: ((Int32) -> Void)?
  var hasActive: Bool { !children.isEmpty }
  // Reaping happens on worker queues. A nested AppKit termination run loop
  // cannot drain main-queue child-exit callbacks while dispatching a quit.
  private let reaping = DispatchGroup()
  var allReaped: Bool { reaping.wait(timeout: .now()) == .success }

  private typealias Role = ReviewedApp.Role
  private struct Entry {
    let helper: String
    let bridge: String
    let role: Role
    let title: String?
    var companion: Bool { helper == "Godot" || (helper == "Lynx" && role == .companion) }
    var game: Bool { role == .table || companion }
    init(_ helper: String, _ bridge: String, _ role: Role = .standard, title: String? = nil) {
      self.role = role
      self.title = title
      self.helper = helper
      self.bridge = bridge
    }
  }

  private static let catalog = Dictionary(uniqueKeysWithValues: ReviewedApp.all.map {
    ($0.rawValue, Entry($0.engine.rawValue, $0.bridge, $0.role, title: $0.title))
  })

  private func tableSession(_ pid: Int32) -> Session? {
    latest.values.first { $0.entry.role == .table && $0.pid == pid && $0.state == .ready && $0.process.isRunning }
  }

  private enum State: String {
    case opening, ready, closing, closed, failed
    var live: Bool { self == .opening || self == .ready }
  }

  private final class Session {
    let id: String
    let entry: Entry
    let key = UUID().uuidString
    let generation: Int
    let process = Process()
    let input = Pipe()
    let output = Pipe()
    var reader: DispatchSourceRead?
    var pid: Int32 = 0
    var state = State.opening
    var seq = 0
    var error: String?
    let companion = CompanionChannel()
    var rigPrefix: String?
    var background = ""
    var progress: String?
    var firstScreen = false
    var bridged = false
    var focusPending = false
    var mediaVisible = true
    var resumeSelection: String?
    // Progress polling and the library can both have a native request in flight.
    var videoReplies = [String: ([String:Any]?) -> Void]()
    func finishVideo(_ nonce: String, _ value: [String:Any]?) {
      videoReplies.removeValue(forKey: nonce)?(value)
    }
    var permissionRequest: String?
    var origins = [String]()
    var permissionReply: ((Any?) -> Void)?
    func finishPermissions(_ value: Any?) {
      let callback = permissionReply
      permissionRequest = nil
      permissionReply = nil
      origins.removeAll()
      callback?(value)
    }
    var line = [UInt8]()
    var rejected = false
    var initial = Data()
    var pending = Data()
    var waiting = false
    var detached = false

    init(id: String, entry: Entry, generation: Int) {
      self.id = id
      self.entry = entry
      self.generation = generation
    }

    var value: [String: Any] {
      var result: [String: Any] = [
        "entryId": id, "sessionId": key, "generation": generation, "seq": seq,
        "state": state.rawValue, "pid": Int(pid), "firstScreen": firstScreen, "bridged": bridged
      ]
      if let error = error { result["errorCode"] = error }
      return result
    }
  }

  private let contents: URL
  private let timeout: TimeInterval
  private let grace: TimeInterval
  private var stopped = false
  private var owner: String?
  private var generation = 0
  private var seq = 0
  private var latest = [String: Session]()
  // Revoked children stay here until reaped, but cannot publish or be reused.
  private var children = [String: Session]()
  private var requests = [String: String]()
  private var requestOrder = [String]()

  convenience init(contents: URL) {
    self.init(contents: contents, timeout: 12, grace: 4)
  }

  init(contents: URL, timeout: TimeInterval, grace: TimeInterval) {
    self.contents = contents.resolvingSymlinksInPath()
    self.timeout = timeout
    self.grace = grace
  }

  deinit {
    onState = nil
    onCoachExit = nil
    shutdown()
  }

  func running(_ id: String) -> Bool { children.values.contains { $0.id == id } }

  func snapshot() -> [[String: Any]] {
    latest.values.sorted { $0.generation < $1.generation }.map { $0.value }
  }

  func open(id: String, requestId: String, storageKey: String, resume: String? = nil, approvedFile: Data? = nil, approvedHash: String? = nil) throws -> [String: Any] {
    if let resume {
      guard Self.catalog[id]?.role == .table, resume.utf8.count == 101,
            resume.range(of: "^[A-F0-9-]{36} [a-f0-9]{64}$", options: .regularExpression) != nil else {
        throw MacRuntimeError(code: "invalid")
      }
    }
    dispatchPrecondition(condition: .onQueue(.main))
    guard !stopped else { throw MacRuntimeError(code: "unavailable") }
    guard let entry = Self.catalog[id], (1...128).contains(requestId.utf8.count),
          requestId.utf8.allSatisfy({ (33...126).contains($0) }), storageKey.utf8.count == 64,
          storageKey.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }) else {
      throw MacRuntimeError(code: "invalid")
    }
    guard owner == nil || owner == storageKey else { throw MacRuntimeError(code: "stale_session") }
    if let key = requests[requestId] {
      guard let current = latest[id], current.key == key,
            (resume == nil || current.resumeSelection == resume) else { throw MacRuntimeError(code: "stale_session") }
      return acknowledgement(current, reused: true)
    }
    if let current = latest[id] {
      if current.state == .closing { throw MacRuntimeError(code: "busy") }
      if current.state.live {
        if resume != nil { throw MacRuntimeError(code: "game_busy") }
        remember(requestId, current)
        activate(current)
        return acknowledgement(current, reused: true)
      }
    }
    guard children.count < Self.catalog.count * 2 else { throw MacRuntimeError(code: "busy") }
    let executable = contents.appendingPathComponent("Helpers/PHub " + entry.helper + ".app/Contents/MacOS/PHub" + entry.helper)
    guard executable.resolvingSymlinksInPath().path == executable.standardizedFileURL.path,
          FileManager.default.isExecutableFile(atPath: executable.path),
          (try? executable.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true else {
      throw MacRuntimeError(code: "unavailable")
    }
    owner = storageKey
    generation += 1
    let s = Session(id: id, entry: entry, generation: generation)
    s.resumeSelection = resume
    let process = s.process
    process.executableURL = executable
    process.arguments = entry.helper == "Lynx" || entry.helper == "Web" || entry.helper == "Godot" ? [id, storageKey] : [id]
    // Inherited sandboxes keep the parent's container, but Foundation may
    // otherwise resolve the helper's application support outside that container.
    process.environment = ["HOME": NSHomeDirectory(), "TMPDIR": NSTemporaryDirectory(),
                           "CFFIXED_USER_HOME": NSHomeDirectory()]
    if approvedFile != nil || approvedHash != nil {
      guard ReviewedApp.lookup(id)?.acceptsScriptUpdate == true,
            let approvedFile, let approvedHash, approvedHash.count == 64,
            !approvedFile.isEmpty, approvedFile.count <= (4 << 20) + 1024 else {
        throw MacRuntimeError(code: "invalid")
      }
      // The helper inherits a sandbox, not the parent's application-support URL.
      // Stream the verified snapshot before any control frames, without passing a path.
      process.environment?["PHUB_APPROVED_FILE"] = approvedHash
      var length = UInt32(approvedFile.count).bigEndian
      s.initial = withUnsafeBytes(of: &length) { Data($0) }
      s.initial.append(approvedFile)
    }
    process.standardInput = s.input
    process.standardOutput = s.output
    process.standardError = FileHandle.nullDevice
    let input = s.input.fileHandleForWriting.fileDescriptor
    let output = s.output.fileHandleForReading.fileDescriptor
    guard fcntl(input, F_SETNOSIGPIPE, 1) == 0,
          fcntl(input, F_SETFL, fcntl(input, F_GETFL) | O_NONBLOCK) == 0,
          fcntl(output, F_SETFL, fcntl(output, F_GETFL) | O_NONBLOCK) == 0 else {
      throw MacRuntimeError(code: "unavailable")
    }
    if s.entry.role == .media { preferredMedia = s.key }
    latest[id] = s
    children[s.key] = s
    remember(requestId, s)
    let reaping = self.reaping
    reaping.enter()
    DispatchQueue.global(qos: .userInitiated).async { [weak self] in
      defer { reaping.leave() }
      do { try process.run() }
      catch {
        DispatchQueue.main.async { [weak self] in self?.exited(s, failure: "launch_failed") }
        return
      }
      DispatchQueue.main.async { [weak self] in
        if let self = self { self.started(s) }
        else { Self.requestExit(s, grace: 4) }
      }
      process.waitUntilExit()
      let failed = process.terminationStatus != 0
      DispatchQueue.main.async { [weak self] in self?.exited(s, failure: failed ? "runtime_failed" : nil) }
    }
    DispatchQueue.main.asyncAfter(deadline: .now() + timeout) { [weak self, weak s] in
      guard let s = s, s.state == .opening else { return }
      self?.stop(s, failure: "timeout")
    }
    publish(s)
    return acknowledgement(s, reused: false)
  }

  private func remember(_ request: String, _ s: Session) {
    if requestOrder.count >= 256 { requests.removeValue(forKey: requestOrder.removeFirst()) }
    requestOrder.append(request)
    requests[request] = s.key
  }

  private func acknowledgement(_ s: Session, reused: Bool) -> [String: Any] {
    var result = s.value
    result["reused"] = reused
    return result
  }

  private func publish(_ s: Session) {
    guard latest[s.id] === s else { return }
    seq += 1
    s.seq = seq
    onState?(s.value)
  }

  private func current(_ id: String, _ key: String, _ generation: Int) throws -> Session {
    guard let s = latest[id], s.key == key, s.generation == generation, s.state.live else {
      throw MacRuntimeError(code: "stale_session")
    }
    return s
  }

  func focus(id: String, sessionId: String, generation: Int) throws {
    dispatchPrecondition(condition: .onQueue(.main))
    activate(try current(id, sessionId, generation))
  }

  private func activate(_ s: Session) {
    if s.entry.role == .media { preferredMedia = s.key }
    if s.state == .opening { s.focusPending = true }
    else {
      write("focus", to: s)
      if s.state == .ready, let owner { onVisit?(owner, s.id, s.key, s.progress) }
    }
  }

  func close(id: String, sessionId: String, generation: Int) throws {
    dispatchPrecondition(condition: .onQueue(.main))
    stop(try current(id, sessionId, generation))
  }

  private let playerFocus = MediaRoute.Focus()
  private var preferredMedia: String? {
    didSet { if preferredMedia != oldValue { playerFocus.invalidate() } }
  }
  private var mediaRoutes: [MediaRoute] {
    latest.values.filter { $0.entry.role == .media && $0.state == .ready && $0.process.isRunning }
      .sorted { a, b in
        if (a.key == preferredMedia) != (b.key == preferredMedia) { return a.key == preferredMedia }
        return a.generation > b.generation
      }.map { session in
        let active = { [weak self, weak session] in
          guard let self, let session else { return false }
          return self.latest[session.id] === session && session.state == .ready && session.process.isRunning
        }
        return MediaRoute(current: active, video: { [weak self, weak session] op, key, reply in
          guard let self, let session, active() else { return reply(nil) }
          self.sendVideo(session, op, key, reply)
        }, permissions: { [weak self, weak session] revoke, reply in
          guard let self, let session, active() else { return reply(nil) }
          self.sendPermissions(session, revoke, reply)
        })
      }
  }

  func video(_ action: String, key: String, reply: @escaping ([String:Any]?) -> Void) {
    let focused = latest.values.contains { $0.key == preferredMedia && $0.entry.role == .media && $0.mediaVisible &&
      $0.state == .ready && $0.process.isRunning }
    MediaRoute.video(mediaRoutes, action, key, focus: focused ? playerFocus : nil, reply: reply)
  }

  func permissions(revoke: String?, reply: @escaping (Any?) -> Void) {
    MediaRoute.permissions(mediaRoutes, revoke, reply: reply)
  }

  private func sendVideo(_ s: Session, _ action: String, _ key: String, _ reply: @escaping ([String:Any]?) -> Void) {
    guard s.videoReplies.count < 8 else { return reply(nil) }
    let nonce = UUID().uuidString
    s.videoReplies[nonce] = reply
    write("videos " + nonce + " " + action + " " + (key.isEmpty ? "-" : key), to:s)
    DispatchQueue.main.asyncAfter(deadline:.now()+3) { [weak s] in
      s?.finishVideo(nonce, nil)
    }
  }

  private func sendPermissions(_ s: Session, _ revoke: String?, _ reply: @escaping (Any?) -> Void) {
    guard s.permissionRequest == nil else { return reply(nil) }
    let nonce = UUID().uuidString
    s.permissionRequest = nonce
    s.permissionReply = reply
    write("permissions " + nonce + (revoke.map { " " + $0 } ?? ""), to: s)
    DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak s] in
      if s?.permissionRequest == nonce { s?.finishPermissions(nil) }
    }
  }

  private func permissionsFrame(_ event: String, _ s: Session) {
    guard s.entry.role == .media, s.state == .ready, let nonce = s.permissionRequest,
          event.hasPrefix("permissions " + nonce + " ") else { return }
    let frame = String(event.dropFirst(13 + nonce.count))
    if frame == "revoked" || frame == "stale" { return s.finishPermissions(frame == "revoked") }
    if frame == "end empty" { return s.finishPermissions([[String: Any]]()) }
    if frame.hasPrefix("origin ") {
      let origin = String(frame.dropFirst(7))
      guard s.origins.count < 1024, origin.utf8.count <= 261,
        origin.range(of: #"^https://[a-z0-9.-]+$"#, options: .regularExpression) != nil else {
        return s.finishPermissions(nil)
      }
      s.origins.append(origin)
      return
    }
    let handle = String(frame.dropFirst(4))
    guard frame.hasPrefix("end "), UUID(uuidString: handle)?.uuidString == handle, !s.origins.isEmpty
    else { return s.finishPermissions(nil) }
    let row: [String: Any] = ["grantId": handle, "appId": s.id, "appName": s.entry.title ?? s.id,
      "group": "本页全部网络授权", "preview": true, "persist": false, "origins": s.origins]
    s.finishPermissions([row])
  }

  private func updateBackground(_ s: Session) {
    guard s.state == .ready, let owner, s.entry.game else { return }
    sendModel(s)
    guard s.entry.helper != "Godot" else { return }
    gameBackground?(owner, s.id) { [weak self, weak s] text in
      guard let self, let s, self.owner == owner, self.latest[s.id] === s, s.state == .ready,
        text.utf8.count <= 1024 else { return }
      s.background = text
      self.write("background " + Data(text.utf8).base64EncodedString(), to: s)
    }
  }

  func coachBackground(pid: Int32) -> String? { tableSession(pid)?.background }

  func refreshGameSearch() {
    for s in latest.values { updateBackground(s) }
  }

  func sendCoach(pid: Int32, payload: String) {
    dispatchPrecondition(condition: .onQueue(.main))
    guard pid > 0, let s = tableSession(pid), Self.frame(payload) != nil else { return }
    write("coach " + payload, to: s)
  }

  func revokeAll() {
    dispatchPrecondition(condition: .onQueue(.main))
    let sessions = Array(latest.values)
    preferredMedia = nil
    latest.removeAll()
    requests.removeAll()
    requestOrder.removeAll()
    owner = nil
    for s in sessions where s.state.live {
      if s.entry.helper == "Lynx" || s.entry.helper == "Godot", s.pid > 0 { write("revoke", to: s) }
      stop(s)
    }
  }

  func shutdown() {
    guard !stopped else { return }
    stopped = true
    revokeAll()
  }

  private func started(_ s: Session) {
    guard s.state == .opening, latest[s.id] === s else {
      Self.requestExit(s, grace: grace)
      return
    }
    s.pid = s.process.processIdentifier
    let handle = s.output.fileHandleForReading
    let source = DispatchSource.makeReadSource(fileDescriptor: handle.fileDescriptor, queue: .main)
    source.setEventHandler { [weak self, weak s] in
      if let s = s, s.state.live { self?.read(s, budget: 16384) }
    }
    source.setCancelHandler { handle.closeFile() }
    s.reader = source
    source.resume()
    if !s.initial.isEmpty { drain(s) }
    publish(s)
  }

  private func stop(_ s: Session, failure: String? = nil) {
    guard s.state.live else { return }
    s.state = .closing
    s.error = failure
    s.initial = Data()
    s.pending.removeAll()
    s.reader?.cancel()
    s.reader = nil
    Self.requestExit(s, grace: grace)
    detach(s)
    publish(s)
  }

  // EOF is the normal shutdown signal for every helper. In particular the
  // Godot wrapper needs time to stop and reap the engine it owns.
  private static func requestExit(_ s: Session, grace: TimeInterval) {
    s.input.fileHandleForWriting.closeFile()
    let process = s.process
    guard process.isRunning else { return }
    DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + grace) {
      guard process.isRunning else { return }
      process.terminate()
      DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + min(grace, 1)) {
        if process.isRunning { kill(process.processIdentifier, SIGKILL) }
      }
    }
  }

  private func detach(_ s: Session) {
    onRigClose?(s.key)
    s.companion.cancel()
    for nonce in Array(s.videoReplies.keys) { s.finishVideo(nonce, nil) }
    s.finishPermissions(nil)
    guard s.entry.role == .table, !s.detached, s.pid > 0 else { return }
    s.detached = true
    onCoachExit?(s.pid)
  }

  private func exited(_ s: Session, failure: String?) {
    guard children[s.key] === s else { return }
    // A final error frame may have reached the pipe before the exit callback.
    if s.reader != nil, s.state.live { read(s, budget: 65536) }
    if s.state.live { s.error = failure ?? (s.state == .opening ? "runtime_failed" : nil) }
    s.reader?.cancel()
    s.reader = nil
    s.input.fileHandleForWriting.closeFile()
    s.state = s.error == nil ? .closed : .failed
    children.removeValue(forKey: s.key)
    detach(s)
    s.pid = 0
    publish(s)
  }

  private func write(_ line: String, to s: Session) {
    guard s.state.live, s.pid > 0 else { return }
    guard s.pending.count + line.utf8.count + 1 <= (line.hasPrefix("rpc ") || line.hasPrefix("rpc+ ") ? 131072 : 65536) else { return stop(s, failure: "runtime_failed") }
    s.pending.append(contentsOf: line.utf8)
    s.pending.append(10)
    if !s.waiting { drain(s) }
  }

  private func drain(_ s: Session) {
    let fd = s.input.fileHandleForWriting.fileDescriptor
    while !s.initial.isEmpty || !s.pending.isEmpty {
      let initial = !s.initial.isEmpty
      let count = (initial ? s.initial : s.pending).withUnsafeBytes { Darwin.write(fd, $0.baseAddress!, $0.count) }
      if count > 0 {
        if initial {
          s.initial.removeFirst(count)
          if s.initial.isEmpty { s.initial = Data() }
        } else { s.pending.removeFirst(count) }
        continue
      }
      if count < 0 && errno == EINTR { continue }
      guard count < 0 && errno == EAGAIN else { return stop(s, failure: "runtime_failed") }
      s.waiting = true
      DispatchQueue.main.asyncAfter(deadline: .now() + 0.02) { [weak self, weak s] in
        guard let s = s, s.state.live else { return }
        s.waiting = false
        self?.drain(s)
      }
      return
    }
  }

  // Ignore diagnostics and overlong lines through the next LF. Reads per
  // dispatch, partial lines and queued commands all have independent bounds.
  private func read(_ s: Session, budget: Int) {
    let fd = s.output.fileHandleForReading.fileDescriptor
    var bytes = [UInt8](repeating: 0, count: 4096)
    var remaining = budget
    while remaining > 0, s.state.live {
      let n = Darwin.read(fd, &bytes, min(remaining, bytes.count))
      if n < 0 && errno == EINTR { continue }
      if n < 0 && errno == EAGAIN { return }
      guard n > 0 else {
        s.reader?.cancel()
        s.reader = nil
        if n < 0 { stop(s, failure: "runtime_failed") }
        return
      }
      remaining -= n
      for byte in bytes.prefix(n) {
        if byte == 10 {
          if !s.rejected, s.line.starts(with: "PHUB ".utf8) {
            consume(String(decoding: s.line.dropFirst(5), as: UTF8.self), s)
          }
          s.line.removeAll(keepingCapacity: true)
          s.rejected = false
          if !s.state.live { return }
        } else if !s.rejected {
          let defaultLimit = s.entry.role == .media ? 32832 : s.entry.companion ? 16400 : 8203
          let limit = s.line.starts(with: "PHUB rpc ".utf8) || s.line.starts(with: "PHUB rpc+ ".utf8) ? 87500 :
            s.line.starts(with: "PHUB studio ".utf8) ? 87396 : defaultLimit
          if (32...126).contains(byte), s.line.count < limit { s.line.append(byte) }
          else { s.rejected = true }
        }
      }
    }
  }

  private func consume(_ event: String, _ s: Session) {
    guard latest[s.id] === s else { return }
    if event == "error" || event.hasPrefix("error ") { return stop(s, failure: "runtime_failed") }
    if ["pet show", "pet hide", "pet reset"].contains(event) {
      if s.state == .ready && s.process.isRunning { onPet?(String(event.dropFirst(4))) }
      return
    }
    // The Godot helper has 64 KiB line limits, including base64 overhead.
    // Accept at most one prefix immediately followed by its matching nonce.
    if event.hasPrefix("rpc+ "), s.entry.helper == "Godot" {
      let prefix = String(event.dropFirst(5))
      s.rigPrefix = prefix.utf8.count == 60037 ? prefix : nil
      return
    }
    if event.hasPrefix("rpc ") {
      let godot = s.entry.helper == "Godot"
      guard (godot || s.entry.helper == "Lynx"), s.state.live, s.process.isRunning else { return }
      var frame = String(event.dropFirst(4))
      if let prefix = s.rigPrefix {
        s.rigPrefix = nil
        guard frame.hasPrefix(prefix.prefix(37)) else { return }
        frame = prefix + frame.dropFirst(37)
      }
      rigFrame(frame,app:s.id,instance:s.key,limit:godot ? 65535 : 96000) { [weak self,weak s] line in
        guard let self,let s,self.latest[s.id] === s else { return }
        if godot && line.utf8.count > 60041 {
          let head = line.prefix(41)
          let body = line.dropFirst(41)
          self.write("rpc+ " + head.dropFirst(4) + body.prefix(60000), to:s)
          self.write(String(head + body.dropFirst(60000)), to:s)
        } else { self.write(line,to:s) }
      }
      return
    }
    if event.hasPrefix("studio ") {
      if s.entry.helper == "Lynx", s.state == .ready, s.process.isRunning {
        studioFrame(String(event.dropFirst(7)))
      }
      return
    }
    if event.hasPrefix("progress ") {
      let frame = String(event.dropFirst(9))
      guard let owner, ["Lynx", "Godot", "Web", "Phaser"].contains(s.entry.helper), s.state.live,
            VisitProgressFrame.parse(frame) != nil, s.progress != frame else { return }
      s.progress = frame
      if s.state == .ready { onProgress?(owner, s.id, s.key, frame) }
      return
    }
    if event == "media-focus" || event == "media-hidden" {
      guard s.entry.role == .media, s.state.live, s.process.isRunning else { return }
      s.mediaVisible = event == "media-focus"
      if s.mediaVisible { preferredMedia = s.key }
      else if preferredMedia == s.key { playerFocus.invalidate() }
      return
    }
    if event.hasPrefix("videos ") {
      let nonce = String(event.dropFirst(7).prefix(36))
      guard s.entry.role == .media, s.state == .ready, s.videoReplies[nonce] != nil,
            event.hasPrefix("videos " + nonce + " ") else { return }
      let encoded = String(event.dropFirst(8 + nonce.count))
      guard encoded.count <= 32768, let bytes = Data(base64Encoded:encoded),
            let row = try? JSONSerialization.jsonObject(with:bytes) as? [String:Any] else { return s.finishVideo(nonce, nil) }
      return s.finishVideo(nonce, row)
    }
    if event.hasPrefix("permissions ") { return permissionsFrame(event, s) }
    if event.hasPrefix("companion ") {
      guard s.entry.companion, s.state == .ready,
            s.process.isRunning, let start = startCompanion else { return }
      s.companion.receive(String(event.dropFirst(10)), start: start) { [weak self, weak s] reply in
        guard let self, let s, self.latest[s.id] === s, s.state == .ready else { return }
        self.write("companion " + reply, to: s)
      }
      return
    }
    if event.hasPrefix("coach ") {
      guard s.entry.role == .table, s.state == .ready, s.process.isRunning else { return }
      let payload = String(event.dropFirst(6))
      guard let packet = Self.frame(payload), let op = packet["op"] as? String,
            ["start", "update", "stop"].contains(op),
            let request = packet["id"] as? String, UUID(uuidString: request) != nil,
            let stream = packet["stream"] as? String, UUID(uuidString: stream) != nil else { return }
      onCoach?(s.pid, payload)
      return
    }
    guard s.state == .opening else { return }
    if event == "firstScreen", !s.firstScreen { s.firstScreen = true }
    else if event == "bridge " + s.entry.bridge, !s.bridged { s.bridged = true }
    else { return }
    if s.firstScreen && s.bridged {
      s.state = .ready
      updateBackground(s)
      if let owner { onVisit?(owner, s.id, s.key, s.progress) }
      if s.focusPending { write("focus", to: s) }
      if let selection = s.resumeSelection {
        write("resume " + selection, to: s)
      }
    }
    if s.state.live { publish(s) }
  }

  private static func frame(_ payload: String) -> [String: Any]? {
    guard (1...8192).contains(payload.utf8.count), let data = Data(base64Encoded: payload),
          data.base64EncodedString() == payload, String(data: data, encoding: .utf8) != nil else { return nil }
    return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
  }
}
