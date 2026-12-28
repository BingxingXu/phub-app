// Run from flutter/ after packaging PHub Desktop:
// bash native/tests/check-service.sh
// PHUB_SERVICE_RIG=1 bash native/tests/check-service.sh
// PHUB_SERVICE_PANEL=1 bash native/tests/check-service.sh
import AppKit

@main
private struct MacServiceTests {
  static func awaitState(timeout: Double = 5, _ condition: () -> Bool) {
    let deadline = Date(timeIntervalSinceNow: timeout)
    while !condition(), Date() < deadline {
      RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.01))
    }
    precondition(condition(), "service deadline exceeded")
  }

  static func denied(_ attempt: () throws -> Void) {
    do { try attempt(); preconditionFailure("unexpected success") } catch {}
  }

  static func testRead(_ worker: MacScoreboardWorker) throws {
    let role = "phub.builtin.xiaopi"
    let expired = MacScoreRead(worker: worker, role: role, expires: .now()) { true }
    precondition(!expired.claim(role: role, local: true, onRevoke: {}))
    var live = true
    var revokes = 0
    func grant() -> MacScoreRead {
      MacScoreRead(worker: worker, role: role, expires: .now() + 60) { live }
    }
    let once = grant()
    once.read { precondition($0 == nil) }
    precondition(!worker.busy && !once.claim(role: role, local: false, onRevoke: {}))
    precondition(!once.claim(role: "local:other", local: true, onRevoke: {}))
    precondition(once.claim(role: role, local: true) { revokes += 1 })
    precondition(!once.claim(role: role, local: true, onRevoke: {}))
    var replies = 0
    once.read { result in
      precondition(result == ["score":7, "revision":1])
      replies += 1
    }
    precondition(worker.busy)
    once.read { precondition($0 == nil) }
    awaitState { replies == 1 }
    precondition(once.value == 7 && worker.snapshot?.revision == 1)
    once.read { precondition($0 == nil) }
    precondition(!worker.busy)
    once.close(cancel: false)
    precondition(!once.valid && once.value == nil && revokes == 0)

    let revoked = grant()
    precondition(revoked.claim(role: role, local: true) { revokes += 1 })
    revoked.read { result in
      precondition(result == nil)
      replies += 1
    }
    revoked.close()
    revoked.close()
    precondition(revokes == 1)
    awaitState { replies == 2 }
    precondition(!revoked.valid && revoked.value == nil && !worker.closed)
    let oldSession = grant()
    precondition(oldSession.claim(role: role, local: true) { revokes += 1 })
    oldSession.read { result in
      precondition(result == nil)
      replies += 1
    }
    live = false
    awaitState { replies == 3 }
    precondition(oldSession.value == nil && !worker.busy)
    print("Verified real getState, one-shot scope, role and local gates, expiry, late revocation, unchanged revision")
  }

  #if MAC_SERVICE_RIG
  static func testRig(_ worker: MacScoreboardWorker) throws {
    let rig = MacRig()
    let role = "phub.builtin.xiaopi"
    precondition(rig.localReady)
    let access = MacScoreRead(worker: worker, role: role, expires: .now() + 60) { true }
    precondition(access.claim(role: role, local: true) { rig.cancel() })
    var result: Result<String, BusinessError>?
    var reads = 0
    rig.send(prompt: "/score", context: [], role: role, persona: "你是小皮。", token: nil, origin: nil,
             scoreRead: { callback in
      reads += 1
      access.read(callback)
    }, delta: { _ in preconditionFailure("Score must not stream before verification") },
       completion: { result = $0 })
    awaitState(timeout: 60) { result != nil }
    guard let result = result else { preconditionFailure("No model result") }
    let reply = try result.get()
    precondition(reply == "7" && reads == 1 && access.value == 7 && worker.snapshot?.revision == 1)
    access.close(cancel: false)
    print("Signed app: local Rig score_get requested once, JSC returned score=7 revision=1, model confirmed 7")

    // Revoke after the service has replied but before Rig processes the
    // receipt. No partial text or late answer may survive cancellation.
    let pending = MacScoreRead(worker: worker, role: role, expires: .now() + 60) { true }
    precondition(pending.claim(role: role, local: true) { rig.cancel() })
    var cancelled = 0
    rig.send(prompt: "/score", context: [], role: role, persona: "", token: nil, origin: nil,
             scoreRead: { callback in
      pending.read { receipt in
        precondition(receipt == ["score":7, "revision":1])
        callback(receipt)
        pending.close()
      }
    }, delta: { _ in preconditionFailure("Revoked score must not stream") }, completion: { reply in
      guard case let .failure(error) = reply, error.code == "cancelled" else {
        preconditionFailure("Revoked score must not return an answer")
      }
      cancelled += 1
      precondition(cancelled == 1)
    })
    awaitState(timeout: 60) { cancelled == 1 }
    precondition(!pending.valid && pending.value == nil && !worker.busy)
    print("Signed app: revocation after a real tool read cancelled the local model, without deltas or final text")
  }
  #endif

  /// Opt-in because a real AppKit activation briefly moves keyboard focus.
  @MainActor
  static func testPanel(_ installation: MacServiceInstallation) throws {
    enum Failure: Error { case inactive, missingControl(String), timeout }
    let app = NSApplication.shared
    let host = NSWindow(contentRect: NSRect(x: 120, y: 240, width: 420, height: 340),
                        styleMask: [.titled, .miniaturizable], backing: .buffered, defer: false)
    host.isReleasedWhenClosed = false
    host.title = "PHub · 计分板授权测试"
    defer { host.close() }
    host.makeKeyAndOrderFront(nil)
    app.activate(ignoringOtherApps: true)
    func wait(_ condition: () -> Bool) throws {
      let limit = Date(timeIntervalSinceNow: 5)
      while !condition() {
        guard Date() < limit else { throw app.isActive ? Failure.timeout : Failure.inactive }
        if let event = app.nextEvent(matching: .any, until: Date(timeIntervalSinceNow: 0.01),
                                     inMode: .default, dequeue: true) { app.sendEvent(event) }
        app.updateWindows()
      }
    }
    try wait { app.isActive && host.isKeyWindow }
    let role = "phub.builtin.xiaopi"
    let panel = MacServiceSession(install: installation, current: { true }, role: role, localReady: { true })
    panel.open(window: host) {}
    defer { panel.close() }
    func action(_ command: String) throws {
      try panel.perform(command, sequence: panel.snapshot["sequence"] as! Int)
    }
    try action("install")
    do {
      try panel.perform("authorize", sequence: 0)
      preconditionFailure("stale service state accepted")
    } catch MacServiceInstallation.Failure.invalid {}
    try action("authorize")
    try action("start")
    try wait { panel.running }
    try action("increment")
    try wait { panel.snapshot["score"] as? Int == 1 }
    try action("grantRead")
    host.makeKeyAndOrderFront(nil)
    try wait { host.isKeyWindow }
    var revoked = 0
    guard let read = panel.claim(role: role, local: true, onRevoke: { revoked += 1 }) else {
      throw Failure.missingControl("grant")
    }
    var state: [String: Int]?
    read.read { state = $0 }
    try wait { state != nil }
    precondition(state == ["score": 1, "revision": 1] && revoked == 0)
    precondition(panel.claim(role: role, local: true, onRevoke: {}) == nil)
    try action("revokeRead")
    precondition(revoked == 1 && !read.valid && panel.running)
    try action("revoke")
    precondition(!panel.running)
    try action("uninstall")
    panel.close()
    precondition(installation.installed == nil && host.childWindows?.isEmpty != false)
    print("Verified foreground service session install, score=1, host refocus, single read, revoke, stop and uninstall")
  }

  @MainActor
  static func main() {
    do { try run() }
    catch { print("Service check failed: \(error)"); exit(1) }
  }

  @MainActor
  static func run() throws {
    signal(SIGPIPE, SIG_IGN)
    let files = FileManager.default
    let temp = files.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? files.removeItem(at: temp) }
    let sandboxed = Bundle.main.bundleIdentifier == "com.mydeepdesign.phub.test.services"
    let bundle = sandboxed ? Bundle.main.bundleURL : temp
    let first = MacServiceInstallation(owner: "first", counter: ReviewedCounter.all[0], bundle: bundle, base: temp)
    let second = MacServiceInstallation(owner: "second", counter: ReviewedCounter.all[0], bundle: bundle, base: temp)
    let package = temp.appendingPathComponent("Contents/Resources/scoreboard/service.js")
    try files.createDirectory(at: package.deletingLastPathComponent(), withIntermediateDirectories: true)
    if !sandboxed {
      try files.createDirectory(at: first.worker.deletingLastPathComponent(), withIntermediateDirectories: true)
      try files.copyItem(at: URL(fileURLWithPath: CommandLine.arguments[1]), to: first.worker)
    }
    let script = try Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[2]))
    var fake = script
    fake[0] ^= 1
    try fake.write(to: package)
    let tampered = MacServiceInstallation(owner: "first", counter: ReviewedCounter.all[0], bundle: temp, base: temp)
    denied { try tampered.install() }
    try script.write(to: package)
    precondition(first.available, "Bundled service missing or invalid")
    if sandboxed && ProcessInfo.processInfo.environment["PHUB_SERVICE_PANEL"] == "1" {
      let app = NSApplication.shared
      app.setActivationPolicy(.regular)
      // The worker replies on the main queue. Keep the nested event pump
      // outside a main-queue callback so those replies can actually run.
      app.finishLaunching()
      try testPanel(first)
    }
    try first.install()
    denied { try first.install() }
    precondition(first.list(running: false).count == 1 && second.list(running: false).isEmpty)
    try first.enable(false)
    precondition(first.installed?.enabled == false)
    denied { try MacScoreboardWorker(counter: first.counter, valid: { true }, changed: {}).start(first) }
    try first.enable(true)
    denied { try MacScoreboardWorker(counter: first.counter, valid: { false }, changed: {}).start(first) }
    print("Verified package integrity, duplicate installation, account isolation, disabled and unauthorized gates")

    var authorized = true
    let worker = MacScoreboardWorker(counter: first.counter, valid: { authorized }, changed: {})
    try worker.start(first)
    awaitState { worker.snapshot?.revision == 0 }
    precondition(worker.pid != nil && worker.pid != getpid())
    try worker.setScore(7)
    denied { try worker.setScore(8) }
    awaitState { worker.snapshot?.score == 7 }
    precondition(worker.snapshot?.revision == 1)
    denied { try worker.setScore(1000) }
    for profile in ReviewedCounter.all.dropFirst() {
      let other = MacServiceInstallation(owner: "first", counter: profile, bundle: bundle, base: temp)
      precondition(other.installed == nil)
      try other.install()
      let sibling = MacScoreboardWorker(counter: profile, valid: { true }, changed: {})
      denied { try sibling.start(first) }
      try sibling.start(other)
      awaitState { sibling.snapshot?.revision == 0 }
      try sibling.setScore(profile.maximum)
      awaitState { sibling.snapshot?.score == profile.maximum }
      sibling.close()
      try other.uninstall()
      precondition(other.installed == nil && first.installed != nil && worker.snapshot?.score == 7)
      print("Verified independent installation, worker binding, state and uninstall for \(profile.slug)")
    }
    try testRead(worker)
    #if MAC_SERVICE_RIG
    try testRig(worker)
    #endif
    try worker.setScore(8)
    authorized = false
    awaitState { worker.closed }
    precondition(worker.snapshot?.score == 7)
    denied { try worker.setScore(9) }
    awaitState { worker.pid == nil }
    let next = MacScoreboardWorker(counter: first.counter, valid: { true }, changed: {})
    try next.start(first)
    awaitState { next.snapshot?.score == 0 }
    next.close()
    next.close()
    awaitState { next.pid == nil }
    try first.uninstall()
    precondition(first.installed == nil)
    print("Verified isolated JS worker, read/control, single flight, late reply revocation, stop/restart and uninstall")

    let child = Process()
    let input = Pipe()
    child.executableURL = first.worker
    child.standardInput = input
    child.standardOutput = FileHandle.nullDevice
    try child.run()
    let forged = ["op":"start","serviceId":first.counter.id,"package":fake.base64EncodedString()]
    var data = try JSONSerialization.data(withJSONObject: forged)
    data.append(10)
    input.fileHandleForWriting.write(data)
    input.fileHandleForWriting.closeFile()
    child.waitUntilExit()
    precondition(child.terminationStatus == 65)
    print("Worker independently rejected modified service source")
  }
}
