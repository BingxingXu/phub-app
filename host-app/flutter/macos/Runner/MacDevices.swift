#if os(iOS)
import UIKit
#else
import Cocoa
#endif
/// Bookmarks are local to this owner. Reading them never instantiates CoreBluetooth.
struct SavedDevices {
  private static let maxDevices = 40
  private let file: URL
  private let owner: String
  private static func digest(_ value: String) -> String {
    SHA256.hash(data: Data(value.utf8)).map { String(format: "%02x", $0) }.joined()
  }

  init(owner: String, base: URL = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]) {
    self.owner = owner
    file = base.appendingPathComponent("PHub/Devices-v1/\(Self.digest(owner)).json")
  }

  func key(_ id: UUID) -> String { Self.digest(owner + "|" + id.uuidString) }

  private func records() throws -> [String: String] {
    guard FileManager.default.fileExists(atPath: file.path) else { return [:] }
    let data = try Data(contentsOf: file)
    guard data.count <= 65536 else { throw CocoaError(.fileReadCorruptFile) }
    let rows = try JSONDecoder().decode([String: String].self, from: data)
    guard rows.count <= 2 * Self.maxDevices,
          rows.keys.filter({ !$0.hasPrefix("service:") }).count <= Self.maxDevices
      else { throw CocoaError(.fileReadCorruptFile) }
    return rows
  }

  // The device key stays native. The optional installation digest is a label,
  // not a grant. Keep it in the same atomic write as the bookmark.
  func read() throws -> [String: String] {
    try records().filter { !$0.key.hasPrefix("service:") }
  }

  func bindings() throws -> [String: String] {
    let rows = try records()
    var result = [String: String]()
    for (key, value) in rows where key.hasPrefix("service:") {
      let device = String(key.dropFirst(8))
      if rows[device] != nil { result[device] = value }
    }
    return result
  }

  func update(_ key: String, name: String?, binding: String? = nil) throws {
    var rows = try records()
    if let binding {
      guard binding.utf8.count == 64, binding.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) })
        else { throw CocoaError(.fileWriteInvalidFileName) }
      rows["service:" + key] = binding
    }
    if name == nil { rows["service:" + key] = nil }
    rows[key] = name
    guard rows.keys.filter({ !$0.hasPrefix("service:") }).count <= Self.maxDevices
      else { throw CocoaError(.fileWriteOutOfSpace) }
    try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
    try JSONEncoder().encode(rows).write(to: file, options: .atomic)
  }

  func radioRecords() throws -> [[String: Any]] {
    let links = try bindings()
    return try read().sorted { $0.key < $1.key }.map { key, title in
      ["id":key, "title":title, "installation":links[key] ?? ""]
    }
  }
}

/// Flutter owns the radio session. Only opaque owner-scoped bookmarks cross this adapter.
final class MacDevices {
  private let saved: SavedDevices
  private let current: () -> Bool

  init(owner: String, current: @escaping () -> Bool) {
    saved = SavedDevices(owner:owner)
    self.current = current
  }

  func handle(_ args: [String: Any]) throws -> [String: Any]? {
    guard args["page"] as? String == "devices" else { return nil }
    // Keep existing per-owner bookmark keys without starting another CBCentralManager.
    if let op = args["action"] as? String, ["radioRecords", "radioSave", "radioForget"].contains(op) {
      let peers = args["peers"] as? [String] ?? []
      guard peers.count <= 256 else { return nil }
      var keys = [String:String]()
      for raw in peers {
        guard let uuid = UUID(uuidString: raw) else { return nil }
        keys[raw] = saved.key(uuid)
      }
      if op != "radioRecords" {
        guard current(), let key = args["key"] as? String else { return nil }
        if op == "radioForget" {
          guard try saved.read()[key] != nil else { return nil }
          try saved.update(key, name: nil)
        } else {
          guard keys.values.contains(key), let name = args["name"] as? String,
            !name.isEmpty, name.count <= 80 else { return nil }
          try saved.update(key, name: name, binding: args["binding"] as? String)
        }
      }
      let items = try saved.radioRecords()
      #if os(macOS)
      // A second instance with the same bundle ID can receive no advertisements
      // even when its window is active and CBCentralManager is powered on.
      if peers.isEmpty, args["checkInstances"] as? Bool == true,
         let bundle = Bundle.main.bundleIdentifier,
         NSRunningApplication.runningApplications(withBundleIdentifier: bundle)
          .contains(where: { !$0.isTerminated && $0.processIdentifier != ProcessInfo.processInfo.processIdentifier }) {
        return ["keys": keys, "items": items, "multipleInstances": true]
      }
      #endif
      return ["keys":keys, "items":items]
    }
    return nil
  }
}

// MARK: - Trusted, no-device MiniService

import CryptoKit

/// The account install stores the actual reviewed JS, not just a flag. The
/// service runtime checks the bytes again before evaluating them.
struct MacServiceInstallation {
  let counter: ReviewedCounter
  struct Package: Codable {
    let source: Data
    let enabled: Bool
    func verified(for counter: ReviewedCounter) -> Bool {
      source.count == counter.size && SHA256.hash(data: source).map { String(format: "%02x", $0) }.joined() ==
        counter.bundle
    }
  }

  enum Failure: Error { case unavailable, invalid, denied, busy }
  #if os(macOS)
  let worker: URL
  #endif
  private let resource: URL
  private let destination: URL

  init(owner: String, counter: ReviewedCounter, bundle: URL = Bundle.main.bundleURL, base: URL = FileManager.default.urls(
    for: .applicationSupportDirectory, in: .userDomainMask)[0]) {
    self.counter = counter
    #if os(macOS)
    worker = bundle.appendingPathComponent("Contents/Helpers/PHubService")
    resource = bundle.appendingPathComponent("Contents/Resources/\(counter.slug)/service.js")
    #else
    resource = bundle.appendingPathComponent("\(counter.slug)/service.js")
    #endif
    let ownerKey = SHA256.hash(data: Data(owner.utf8)).map { String(format: "%02x", $0) }.joined()
    destination = base.appendingPathComponent("PHub/Services-v1/\(ownerKey)/\(counter.slug).json")
  }

  private func bytes(_ url: URL, maximum: Int) throws -> Data {
    let info = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
    guard info.isRegularFile == true, info.isSymbolicLink == false,
          let size = info.fileSize, size <= maximum else { throw Failure.invalid }
    return try Data(contentsOf: url)
  }
  private func bundled() throws -> Package {
    let offer = Package(source: try bytes(resource, maximum: counter.size), enabled: true)
    guard offer.verified(for: counter) else { throw Failure.invalid }
    #if os(macOS)
    guard FileManager.default.isExecutableFile(atPath: worker.path) else { throw Failure.unavailable }
    #endif
    return offer
  }
  var available: Bool { (try? bundled()) != nil }
  var installed: Package? {
    guard let raw = try? bytes(destination, maximum: 4096),
          let package = try? JSONDecoder().decode(Package.self, from: raw), package.verified(for: counter) else { return nil }
    return package
  }
  private func write(_ pkg: Package) throws {
    try FileManager.default.createDirectory(at: destination.deletingLastPathComponent(),
      withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
    try JSONEncoder().encode(pkg).write(to: destination, options: .atomic)
  }
  func install() throws {
    guard installed == nil else { throw Failure.busy }
    try write(bundled())
  }
  func enable(_ enabled: Bool) throws {
    guard let pkg = installed else { throw Failure.unavailable }
    try write(Package(source: pkg.source, enabled: enabled))
  }
  func uninstall() throws { try FileManager.default.removeItem(at: destination) }
  func list(running: Bool) -> [[String: Any]] {
    guard let pkg = installed else { return [] }
    return [["id": counter.id,
      "title": counter.title, "description": "v\(counter.version) · API \(counter.apiVersion) · " + (running ? "运行中" : "已停止"),
      "connected": pkg.enabled, "version": counter.version, "apiVersion": counter.apiVersion, "running": running]]
  }
}

#if os(macOS)
/// One process and one in-flight request per grant. The only inputs from the
/// session are a score and its current revision. Closing the grant on the
/// main queue detaches all replies before requesting a graceful worker stop.
final class MacScoreboardWorker {
  struct Snapshot: Decodable {
    let score: Int
    let revision: Int
    let ready: Bool
  }
  private let process = Process()
  private let input = Pipe()
  private let output = Pipe()
  private let valid: () -> Bool
  private let changed: () -> Void
  private var deadline: DispatchWorkItem?
  private var reading: ((Snapshot?) -> Void)?
  private var buffer = Data()
  private(set) var snapshot: Snapshot?
  private(set) var closed = false
  var busy: Bool { deadline != nil }
  var alive: Bool { pid != nil }
  var pid: Int32? { process.isRunning ? process.processIdentifier : nil }

  private let counter: ReviewedCounter
  init(counter: ReviewedCounter, valid: @escaping () -> Bool, changed: @escaping () -> Void) {
    self.counter = counter
    self.valid = valid
    self.changed = changed
  }

  func start(_ install: MacServiceInstallation) throws {
    guard counter.id == install.counter.id, !closed && valid(), let package = install.installed, package.enabled,
          install.available, !process.isRunning else { throw MacServiceInstallation.Failure.denied }
    process.executableURL = install.worker
    process.environment = [:]
    process.standardInput = input
    process.standardOutput = output
    process.standardError = FileHandle.nullDevice
    process.terminationHandler = { [weak self] _ in
      DispatchQueue.main.async { self?.fail() }
    }
    try process.run()
    output.fileHandleForReading.readabilityHandler = { [weak self] handle in
      let bytes = handle.availableData
      if bytes.isEmpty { handle.readabilityHandler = nil }
      DispatchQueue.main.async { self?.consume(bytes) }
    }
    try send(["op": "start", "serviceId": counter.id, "package": package.source.base64EncodedString()])
  }

  func setScore(_ value: Int) throws {
    guard (counter.minimum...counter.maximum).contains(value), let previous = snapshot else { throw MacServiceInstallation.Failure.invalid }
    try send(["op": "set", "score": value, "revision": previous.revision])
  }

  // A real getState IPC round trip. Only the foreground service panel can mint
  // a read grant. A cached UI snapshot cannot be returned as a tool result.
  fileprivate func getState(_ reply: @escaping (Snapshot?) -> Void) {
    guard !busy, snapshot != nil else { return reply(nil) }
    do {
      try send(["op": "get"])
      reading = reply
    } catch { reply(nil) }
  }

  private func send(_ command: [String: Any]) throws {
    guard !closed && valid() && process.isRunning else { throw MacServiceInstallation.Failure.denied }
    guard !busy else { throw MacServiceInstallation.Failure.busy }
    let timeout = DispatchWorkItem { [weak self] in self?.fail() }
    deadline = timeout
    DispatchQueue.main.asyncAfter(deadline: .now() + 4, execute: timeout)
    do {
      var data = try JSONSerialization.data(withJSONObject: command)
      data.append(10)
      try write(data)
    } catch {
      close()
      throw error
    }
  }

  private func write(_ bytes: Data) throws {
    let descriptor = input.fileHandleForWriting.fileDescriptor
    try bytes.withUnsafeBytes { data in
      guard let pointer = data.baseAddress else { throw MacServiceInstallation.Failure.invalid }
      var offset = 0
      while offset < data.count {
        let n = Darwin.write(descriptor, pointer.advanced(by: offset), data.count - offset)
        if n == -1 && errno == EINTR { continue }
        guard n > 0 else { throw MacServiceInstallation.Failure.unavailable }
        offset += n
      }
    }
  }

  private func consume(_ bytes: Data) {
    guard !closed else { return }
    guard !bytes.isEmpty, busy, valid(), buffer.count + bytes.count <= 512 else { return fail() }
    buffer.append(bytes)
    guard buffer.last == 10 else { return }
    guard let state = try? JSONDecoder().decode(Snapshot.self, from: buffer), state.ready,
          (counter.minimum...counter.maximum).contains(state.score),
          state.revision == (snapshot?.revision ?? -1) + (reading == nil ? 1 : 0),
          reading == nil || snapshot?.score == state.score else { return fail() }
    buffer.removeAll(keepingCapacity: true)
    snapshot = state
    deadline?.cancel()
    deadline = nil
    let reply = reading
    reading = nil
    reply?(state)
    changed()
  }

  private func fail() {
    guard !closed else { return }
    close()
    changed()
  }

  func close() {
    guard !closed else { return }
    closed = true
    deadline?.cancel()
    deadline = nil
    output.fileHandleForReading.readabilityHandler = nil
    process.terminationHandler = nil
    if process.isRunning {
      try? write(Data("{\"op\":\"stop\"}\n".utf8))
      DispatchQueue.main.asyncAfter(deadline: .now() + 1) { [process] in
        if process.isRunning { process.terminate() }
      }
    }
    input.fileHandleForWriting.closeFile()
    let reply = reading
    reading = nil
    reply?(nil)
  }
  deinit { close() }
}

#else
// iOS has no child processes. Only the pinned, synchronous service can run
// in this private JSContext. No native hooks or application data are exposed.
final class MacScoreboardWorker {
  struct Snapshot {
    let score: Int
    let revision: Int
    let ready: Bool
  }
  private var service: Scoreboard?
  private let valid: () -> Bool
  private let changed: () -> Void
  private(set) var snapshot: Snapshot?
  private(set) var closed = false
  var alive: Bool { service != nil }
  let busy = false

  private let counter: ReviewedCounter
  init(counter: ReviewedCounter, valid: @escaping () -> Bool, changed: @escaping () -> Void) {
    self.counter = counter
    self.valid = valid
    self.changed = changed
  }

  private func perform(_ request: [String: Any]) throws {
    guard !closed, valid(), let result = service?.perform(request),
          let score = result["score"] as? Int, (counter.minimum...counter.maximum).contains(score),
          let revision = result["revision"] as? Int, revision >= 0,
          result["ready"] as? Bool == true else { throw MacServiceInstallation.Failure.invalid }
    snapshot = Snapshot(score: score, revision: revision, ready: true)
  }

  func start(_ install: MacServiceInstallation) throws {
    guard counter.id == install.counter.id, service == nil, let pkg = install.installed, pkg.enabled else { throw MacServiceInstallation.Failure.denied }
    service = Scoreboard()
    try perform(["op": "start", "serviceId": counter.id, "package": pkg.source.base64EncodedString()])
  }
  func setScore(_ value: Int) throws {
    guard let revision = snapshot?.revision else { throw MacServiceInstallation.Failure.invalid }
    try perform(["op": "set", "score": value, "revision": revision])
    guard snapshot?.revision == revision + 1, snapshot?.score == value else { throw MacServiceInstallation.Failure.invalid }
  }
  func getState(_ reply: @escaping (Snapshot?) -> Void) {
    do {
      try perform(["op": "get"])
      reply(snapshot)
    } catch {
      close()
      changed()
      reply(nil)
    }
  }
  func close() {
    closed = true
    _ = service?.perform(["op": "stop"])
    service = nil
    snapshot = nil
  }
}
#endif

/// The Rig transport receives only read(), never the worker, application
/// identifiers, write operations, or a persistent credential. A single eligible
/// turn can consume the grant. Expiration also invalidates pending completions.
final class MacScoreRead {
  private weak var worker: MacScoreboardWorker?
  private let role: String
  private let permitted: () -> Bool
  private let expiry: DispatchTime
  private var revoked = false
  private var callback: (() -> Void)?
  private var requested = false
  private(set) var value: Int?
  var claimed: Bool { callback != nil }
  var valid: Bool {
    !revoked && DispatchTime.now() < expiry && permitted() && worker?.alive == true && worker?.closed == false
  }

  init(worker: MacScoreboardWorker, role: String, expires: DispatchTime, permitted: @escaping () -> Bool) {
    self.worker = worker
    self.role = role
    self.expiry = expires
    self.permitted = permitted
  }

  func claim(role: String, local: Bool, onRevoke: @escaping () -> Void) -> Bool {
    guard !claimed && local && role == self.role && valid && worker?.busy == false else { return false }
    callback = onRevoke
    return true
  }

  func read(_ reply: @escaping ([String: Int]?) -> Void) {
    guard valid, claimed, !requested, let worker = worker else { return reply(nil) }
    requested = true
    worker.getState { [weak self] snapshot in
      guard let self = self, self.valid, let snapshot = snapshot else { return reply(nil) }
      self.value = snapshot.score
      reply(["score": snapshot.score, "revision": snapshot.revision])
    }
  }

  func close(cancel: Bool = true) {
    revoked = true
    let notify = callback
    callback = nil
    value = nil
    if cancel { notify?() }
  }
}

/// The Flutter control bar and the native worker share one owner-bound session.
/// Only the verified worker can supply a score. Grants never cross the channel.
final class MacServiceSession: NSObject {
  let id = UUID().uuidString
  #if os(macOS)
  private weak var host: NSWindow?
  #endif
  private var changed: (() -> Void)?
  private var sequence = 0
  private var notice = ""
  private let installation: MacServiceInstallation
  var counter: ReviewedCounter { installation.counter }
  private let current: () -> Bool
  private let localReady: () -> Bool
  private let role: String
  private var authorized = false
  private(set) var visible = false
  private var worker: MacScoreboardWorker?
  private var reader: MacScoreRead?
  var running: Bool { worker?.closed == false && worker?.snapshot != nil }
  private var live: Bool {
    #if os(macOS)
    visible && current() && NSApp.isActive && host?.isVisible == true &&
      host?.isMiniaturized == false
    #else
    visible && current()
    #endif
  }

  init(install: MacServiceInstallation, current: @escaping () -> Bool, role: String,
       localReady: @escaping () -> Bool) {
    self.installation = install
    self.current = current
    self.role = role
    self.localReady = localReady
    super.init()
  }

  #if os(iOS)
  func open(changed: @escaping () -> Void) {
    self.changed = changed
    visible = true
    for event in [UIApplication.willResignActiveNotification, UIApplication.didEnterBackgroundNotification,
                  UIApplication.willTerminateNotification, UIScene.willDeactivateNotification] {
      NotificationCenter.default.addObserver(self, selector: #selector(revoke), name: event, object: nil)
    }
  }
  #else
  func open(window parent: NSWindow, changed: @escaping () -> Void) {
    host = parent
    self.changed = changed
    visible = true
    let events = NotificationCenter.default
    for event in [NSApplication.willResignActiveNotification, NSApplication.willTerminateNotification,
                  NSApplication.willHideNotification] {
      events.addObserver(self, selector: #selector(revoke), name: event, object: nil)
    }
    // Monotonic dispatch timers can pause during sleep. End the grant before
    // suspending, including fast user switching while PHub is still visible.
    for event in [NSWorkspace.willSleepNotification, NSWorkspace.screensDidSleepNotification,
                  NSWorkspace.sessionDidResignActiveNotification] {
      NSWorkspace.shared.notificationCenter.addObserver(self, selector: #selector(revoke), name: event, object: nil)
    }
    events.addObserver(self, selector: #selector(revoke), name: NSWindow.willMiniaturizeNotification, object: parent)
    events.addObserver(self, selector: #selector(close), name: NSWindow.willCloseNotification, object: parent)
  }

  #endif

  func matches(_ request: [String:Any], engine: String, role: String) -> Bool {
    engine == "local" && role == MacRole.xiaopi.id &&
      request["session"] as? String == id && request["serviceId"] as? String == counter.id
  }

  func claim(role: String, local: Bool, onRevoke: @escaping () -> Void) -> MacScoreRead? {
    guard let entry = reader, entry.claim(role: role, local: local, onRevoke: onRevoke) else { return nil }
    publish("reading")
    return entry
  }

  func release(_ entry: MacScoreRead) {
    guard reader === entry else { return }
    reader = nil
    entry.close(cancel: false)
    if visible { publish("finished") }
  }

  func revokeReader() {
    let previous = reader
    reader = nil
    previous?.close()
    if visible { publish() }
  }

  private func allowRead() {
    if reader != nil { return revokeReader() }
    guard localReady() else { return publish("model_missing") }
    guard live, authorized, running, let worker = worker, !worker.busy else { return }
    let expiry = DispatchTime.now() + 60
    let entry = MacScoreRead(worker: worker, role: role, expires: expiry) { [weak self, weak worker] in
      guard let self = self else { return false }
      return self.live && self.authorized && self.localReady() && self.worker === worker &&
        self.installation.installed?.enabled == true
    }
    reader = entry
    DispatchQueue.main.asyncAfter(deadline: expiry) { [weak self, weak entry] in
      guard let self = self, let entry = entry, self.reader === entry else { return }
      self.revokeReader()
      self.publish("expired")
    }
    publish("granted")
  }

  func refresh() { publish() }

  private func publish(_ message: String = "") {
    notice = message
    sequence += 1
    changed?()
  }

  private var actions: [String] {
    let pkg = installation.installed
    let enabled = pkg?.enabled == true
    var result = [pkg == nil ? "install" : "uninstall"]
    if pkg != nil { result.append(enabled ? "disable" : "enable") }
    if enabled { result.append(authorized ? "revoke" : "authorize") }
    if enabled && authorized {
      result.append(worker == nil ? "start" : "stop")
      if running && worker?.busy == false && reader?.claimed != true {
        if let value = worker?.snapshot?.score, value + counter.step <= counter.maximum { result.append("increment") }
        result.append("reset")
        if reader == nil && localReady() { result.append("grantRead") }
      }
    }
    if reader != nil { result.append("revokeRead") }
    return result
  }

  var snapshot: [String: Any] {
    if !visible { return ["serviceId": counter.id, "session": id, "sequence": sequence, "closed": true, "actions": [String]()] }
    var value: [String: Any] = ["serviceId": counter.id, "session": id, "sequence": sequence, "installed": installation.installed != nil,
      "enabled": installation.installed?.enabled == true, "authorized": authorized, "running": running,
      "busy": worker?.busy == true, "reading": reader != nil, "actions": actions, "notice": notice,
      "localReady": localReady()]
    value["score"] = worker?.snapshot?.score
    value["revision"] = worker?.snapshot?.revision
    return value
  }

  func perform(_ action: String, sequence expected: Int) throws {
    guard live else { revoke(); throw MacServiceInstallation.Failure.denied }
    guard sequence == expected, actions.contains(action) else { throw MacServiceInstallation.Failure.invalid }
    do {
      switch action {
      case "install", "uninstall":
        revoke()
        if action == "install" { try installation.install() } else { try installation.uninstall() }
      case "enable", "disable":
        revoke()
        try installation.enable(action == "enable")
      case "authorize": authorized = true
      case "revoke": revoke()
      case "stop": stop()
      case "start":
          let next = MacScoreboardWorker(counter: counter, valid: { [weak self] in
            guard let self = self else { return false }
            return self.live && self.authorized && self.installation.installed?.enabled == true
          }, changed: { [weak self] in
            guard let self = self, self.visible else { return }
            if self.worker?.closed == true {
              self.revoke()
              self.publish("exited")
            } else { self.publish() }
          })
          worker = next
          try next.start(installation)
      case "grantRead": return allowRead()
      case "revokeRead": return revokeReader()
      case "increment", "reset":
        guard let worker, let value = worker.snapshot?.score else { throw MacServiceInstallation.Failure.invalid }
        try worker.setScore(action == "increment" ? value + counter.step : counter.minimum)
      default: throw MacServiceInstallation.Failure.invalid
      }
      publish()
    } catch {
      revoke()
      publish("failed")
      throw error
    }
  }

  private func stop() {
    revokeReader()
    worker?.close()
    worker = nil
  }

  @objc func revoke() {
    authorized = false
    stop()
    if visible { publish() }
  }

  @objc func close() {
    visible = false
    revoke()
    publish()
    changed = nil
    NotificationCenter.default.removeObserver(self)
    #if os(macOS)
    NSWorkspace.shared.notificationCenter.removeObserver(self)
    host = nil
    #endif
  }
}
