#if os(iOS)
import UIKit
#else
import Cocoa
#endif
import AVFoundation

/// The child has the game's public state. Only the signed parent can use
/// the account, request the microphone and open the live service connection.
final class MacCoachChannel {
  private final class Binding {
    let scope: String
    let pid: pid_t
    let stream: String
    let created = ProcessInfo.processInfo.systemUptime
    var nativeStream: String?
    var pending: ((String?) -> Void)?
    init(_ scope: String, _ pid: pid_t, _ stream: String) {
      self.scope = scope
      self.pid = pid
      self.stream = stream
    }
    func complete(_ error: String?) {
      let reply = pending
      pending = nil
      reply?(error)
    }
  }

  private let deliver: (Int32, String) -> Void
  private let account: MacAccount
  private let identity: () -> String?
  private let coach = MacLiveCoach()
  var gameBackground: (() -> String?)? {
    didSet { coach.gameBackground = gameBackground }
  }
  var activePID: Int32? { binding?.pid }
  private var binding: Binding?
  private var observers: [NSObjectProtocol] = []

  init(account: MacAccount, identity: @escaping () -> String?, deliver: @escaping (Int32, String) -> Void) {
    self.account = account
    self.identity = identity
    self.deliver = deliver
    #if os(iOS)
    for name in [UIApplication.willResignActiveNotification, UIApplication.didEnterBackgroundNotification,
                 UIScene.willDeactivateNotification, AVAudioSession.interruptionNotification] {
      observers.append(NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
        self?.stop()
      })
    }
    #else
    let center = NSWorkspace.shared.notificationCenter
    for event in [NSWorkspace.willSleepNotification, NSWorkspace.screensDidSleepNotification,
                  NSWorkspace.sessionDidResignActiveNotification, NSWorkspace.didActivateApplicationNotification] {
      observers.append(center.addObserver(forName: event, object: nil, queue: .main) { [weak self] note in
        guard let self = self, let b = self.binding else { return }
        if note.name != NSWorkspace.didActivateApplicationNotification || !self.current(b) { self.stop() }
      })
    }
    #endif
  }

  deinit {
    #if os(iOS)
    for observer in observers { NotificationCenter.default.removeObserver(observer) }
    #else
    for observer in observers { NSWorkspace.shared.notificationCenter.removeObserver(observer) }
    #endif
    stop()
  }

  func stop() {
    let old = binding
    binding = nil
    coach.cancel()
    old?.complete("closed")
    if let old = old { emit(old, event: "ended", value: "closed") }
  }

  private func current(_ b: Binding) -> Bool {
    #if os(iOS)
    // identity is supplied by the native owner of the verified foreground page.
    return binding === b && b.scope == identity() && account.session != nil && b.pid == getpid()
    #else
    guard binding === b, b.scope == identity(), account.session != nil,
          let app = NSWorkspace.shared.frontmostApplication, app.processIdentifier == b.pid,
          app.bundleIdentifier == "com.mydeepdesign.phub.desktopdemo.lynx",
          !app.isTerminated, !app.isHidden else { return false }
    let helper = Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/PHub Lynx.app")
    return app.bundleURL?.standardizedFileURL.path == helper.standardizedFileURL.path
    #endif
  }

  private static func encode(_ fields: [String: Any]) -> String? {
    guard let bytes = try? JSONSerialization.data(withJSONObject: fields), bytes.count <= 6144 else { return nil }
    return bytes.base64EncodedString()
  }

  private func emit(_ b: Binding, event: String, value: String) {
    guard b.scope == identity(),
          let payload = Self.encode(["stream": b.stream, "event": event, "value": String(value.prefix(800))]) else { return }
    deliver(b.pid, payload)
  }

  func detach(pid: Int32) {
    if binding?.pid == pid { stop() }
  }

  // Only the runtime manager may originate a request, from the exact pipe
  // bound to the signed helper. The Flutter renderer never supplies a PID.
  func request(pid: Int32, payload raw: String) {
    guard let owner = identity(), pid > 0, raw.utf8.count <= 8192,
          let data = Data(base64Encoded: raw),
          let packet = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
          let request = packet["id"] as? String, UUID(uuidString: request) != nil,
          let stream = packet["stream"] as? String, UUID(uuidString: stream) != nil,
          let op = packet["op"] as? String else { return }
    let reply: (String?) -> Void = { [weak self] code in
      var fields: [String: Any] = ["id": request, "ok": code == nil]
      fields["code"] = code
      if self?.identity() == owner, let data = Self.encode(fields) { self?.deliver(pid, data) }
    }
    guard owner == identity() else { return reply("closed") }
    if op == "start" {
      guard binding == nil else { return reply("busy") }
      guard MacLiveCoach.available else { return reply("unavailable") }
      guard account.configured, account.session != nil else { return reply("unauthorized") }
      guard packet.count == 4, let snapshot = packet["snapshot"] as? [String: Any] else { return reply("invalid_value") }
      let b = Binding(owner, pid, stream)
      binding = b
      b.pending = reply
      guard current(b) else { return fail(b, "closed") }
      DispatchQueue.main.asyncAfter(deadline: .now() + 25) { [weak self, weak b] in
        guard let self = self, let b = b, self.binding === b, b.pending != nil else { return }
        self.fail(b, "timeout")
      }
      // The helper sent this operation only after a dedicated in-window approval.
      switch AVCaptureDevice.authorizationStatus(for: .audio) {
      case .authorized: connect(b, snapshot)
      case .notDetermined:
        AVCaptureDevice.requestAccess(for: .audio) { [weak self] approved in
          DispatchQueue.main.async {
            guard let self = self, self.binding === b else { return }
            if approved { self.connect(b, snapshot) } else { self.fail(b, "microphone_denied") }
          }
        }
      default: fail(b, "microphone_denied")
      }
      return
    }
    guard let b = binding, b.pid == pid, b.stream == stream, b.scope == owner else { return reply("closed") }
    if op == "stop" { stop(); return reply(nil) }
    guard op == "update", packet.count == 5, let seq = packet["seq"] as? Int,
          let state = packet["snapshot"] as? [String: Any], let native = b.nativeStream else { return reply("invalid_value") }
    guard current(b) else { stop(); return reply("closed") }
    do { try coach.update(stream: native, seq: seq, snapshot: state); reply(nil) }
    catch let error as BusinessError { reply(error.code) }
    catch { reply("failed") }
  }

  private func fail(_ b: Binding, _ code: String) {
    guard binding === b else { return }
    binding = nil
    coach.cancel()
    b.complete(code)
  }

  private func connect(_ b: Binding, _ snapshot: [String: Any]) {
    guard current(b) else { return fail(b, "closed") }
    account.token { [weak self] outcome in
      guard let self = self, self.binding === b else { return }
      guard self.current(b), ProcessInfo.processInfo.systemUptime - b.created < 25 else {
        return self.fail(b, "closed")
      }
      guard case let .success(token) = outcome, let session = self.account.session else {
        return self.fail(b, "unauthorized")
      }
      do {
        b.nativeStream = try self.coach.start(origin: self.account.release, token: token,
            expiresAt: session.expiry, initial: snapshot, consent: true,
            current: { [weak self] in self?.current(b) == true },
            status: { [weak self] value in
              guard let self = self, self.current(b) else { return }
              self.emit(b, event: "caption", value: value)
            },
            ended: { [weak self] code in
              guard let self = self, self.binding === b else { return }
              self.binding = nil
              b.complete(code)
              self.emit(b, event: "ended", value: code)
            })
        b.complete(nil)
      } catch let error as BusinessError { self.fail(b, error.code) }
      catch { self.fail(b, "failed") }
    }
  }
}
