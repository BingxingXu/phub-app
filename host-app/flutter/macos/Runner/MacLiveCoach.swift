import Foundation
import AVFoundation
import Darwin

// Load only the signed runtime at the fixed path in the app bundle. The
// library stays open as long as any session can hold a function pointer.
enum BundledRig {
  typealias Step = @convention(c) (UnsafePointer<UInt8>?, Int, UnsafeMutablePointer<UInt8>?, Int) -> Int
  typealias Exchange = @convention(c) (UnsafeMutableRawPointer?, UnsafePointer<UInt8>?, Int,
                                       UnsafeMutablePointer<UInt8>?, Int) -> Int
  typealias Run = @convention(c) (UnsafePointer<UInt8>?, Int, UnsafeMutableRawPointer?, Exchange,
                                  UnsafeMutablePointer<UInt8>?, Int) -> Int

  private static let library: UnsafeMutableRawPointer? = {
    #if PHUB_COACH_TEST
      let binary = Bundle.main.executableURL?.deletingLastPathComponent().appendingPathComponent("libPHubRig.dylib")
    #elseif os(iOS)
      let binary = Bundle.main.privateFrameworksURL?.appendingPathComponent("PHubRig.framework/PHubRig")
    #else
      let binary = Bundle.main.privateFrameworksURL?.appendingPathComponent("libPHubRig.dylib")
    #endif
    guard let binary else { return nil }
    return dlopen(binary.path, RTLD_LOCAL | RTLD_NOW | RTLD_FIRST)
  }()
  static let step: Step? = {
    guard let library, let symbol = dlsym(library, "phub_rig_coach") else { return nil }
    return unsafeBitCast(symbol, to: Step.self)
  }()
  static let run: Run? = {
    guard let library, let symbol = dlsym(library, "phub_rig_run") else { return nil }
    return unsafeBitCast(symbol, to: Run.self)
  }()
}

// All transport and audio callbacks enter the controller on the main queue.
// A stream never exposes a credential, action, or microphone data to a game.
protocol CoachWire: AnyObject {
  func open(_ request: URLRequest, receive: @escaping (String?) -> Void)
  func send(_ message: String, completed: @escaping (Bool) -> Void)
  func close()
}

protocol CoachAudio: AnyObject {
  var permitted: Bool { get }
  var playing: Bool { get }
  func start(_ frame: @escaping (Data?) -> Void) throws
  func play(_ pcm: Data) throws
  func interrupt()
  func stop()
}

private final class CoachSocket: NSObject, CoachWire, URLSessionTaskDelegate {
  private var socket: URLSessionWebSocketTask?
  private var session: URLSession?

  func open(_ request: URLRequest, receive: @escaping (String?) -> Void) {
    let config = HostProxy.configuration()
    config.urlCredentialStorage = nil
    config.httpCookieStorage = nil
    config.httpShouldSetCookies = false
    config.urlCache = nil
    config.timeoutIntervalForResource = 125
    let session = URLSession(configuration: config, delegate: self, delegateQueue: .main)
    let socket = session.webSocketTask(with: request)
    self.socket = socket
    self.session = session
    socket.maximumMessageSize = 65536
    socket.resume()
    listen(receive)
  }

  private func listen(_ receive: @escaping (String?) -> Void) {
    socket?.receive { [weak self] message in
      guard let self = self, self.socket != nil else { return }
      guard case let .success(.string(text)) = message else { return receive(nil) }
      receive(text)
      if self.socket != nil { self.listen(receive) }
    }
  }

  func send(_ message: String, completed: @escaping (Bool) -> Void) {
    guard let socket = socket else { return completed(false) }
    socket.send(.string(message)) { completed($0 == nil) }
  }

  func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                  newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
    completionHandler(nil)
  }

  func close() {
    socket?.cancel(with: .goingAway, reason: nil)
    socket = nil
    session?.invalidateAndCancel()
    session = nil
  }
}

// Stateful sample-rate conversion preserves fractional samples across taps.
// The wire accepts mono 16 kHz signed little-endian PCM, and returns 24 kHz.
final class CoachPCM {
  private let converter: AVAudioConverter
  private let output: AVAudioFormat

  init(input: AVAudioFormat) throws {
    guard input.sampleRate >= 8000, input.sampleRate <= 384000, input.channelCount > 0,
          let output = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 16000, channels: 1, interleaved: true),
          let converter = AVAudioConverter(from: input, to: output) else { throw BusinessError("audio_unavailable") }
    self.output = output
    self.converter = converter
  }

  func encode(_ input: AVAudioPCMBuffer) -> Data? {
    let count = ceil(Double(input.frameLength) * 16000 / converter.inputFormat.sampleRate) + 64
    guard input.frameLength > 0, count <= 32064,
          let buffer = AVAudioPCMBuffer(pcmFormat: output, frameCapacity: AVAudioFrameCount(count)) else { return nil }
    var supplied = false
    var error: NSError?
    let result = converter.convert(to: buffer, error: &error) { _, status in
      if supplied { status.pointee = .noDataNow; return nil }
      supplied = true
      status.pointee = .haveData
      return input
    }
    guard result != .error, let samples = buffer.int16ChannelData else { return nil }
    return Data(bytes: samples[0], count: Int(buffer.frameLength) * 2)
  }

  static func decode(_ pcm: Data) throws -> AVAudioPCMBuffer {
    guard pcm.count > 0, pcm.count <= 49152, pcm.count.isMultiple(of: 2),
          let format = AVAudioFormat(standardFormatWithSampleRate: 24000, channels: 1),
          let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(pcm.count / 2)),
          let samples = buffer.floatChannelData?[0] else { throw BusinessError("invalid_audio") }
    buffer.frameLength = buffer.frameCapacity
    pcm.withUnsafeBytes { (bytes: UnsafeRawBufferPointer) in
      for i in 0..<Int(buffer.frameLength) {
        let bits = UInt16(bytes[2*i]) | (UInt16(bytes[2*i+1]) << 8)
        samples[i] = Float(Int16(bitPattern: bits)) / 32768
      }
    }
    return buffer
  }
}

// Capture and playback have independent clocks. No hardware operation,
// including device teardown or Bluetooth negotiation, runs on the UI queue.
protocol CoachHardware: AnyObject {
  func start(_ deliver: @escaping (Data?) -> Void, current: @escaping () -> Bool) throws
  func play(_ pcm: Data, finished: @escaping () -> Void) throws
  func interrupt()
  func stop()
}

#if os(iOS)
private final class CoachDevice: CoachHardware {
  private let engine = AVAudioEngine()
  private let player = AVAudioPlayerNode()
  private var previous: (AVAudioSession.Category, AVAudioSession.Mode, AVAudioSession.CategoryOptions)?
  private var observing: NSObjectProtocol?
  private var tapped = false

  func start(_ deliver: @escaping (Data?) -> Void, current: @escaping () -> Bool) throws {
    guard current() else { return }
    let audio = AVAudioSession.sharedInstance()
    previous = (audio.category, audio.mode, audio.categoryOptions)
    do {
      try audio.setCategory(.playAndRecord, mode: .voiceChat, options: [.defaultToSpeaker])
      try audio.setActive(true)
      guard current(), audio.isInputAvailable else { throw BusinessError("audio_unavailable") }
      let input = engine.inputNode
      try input.setVoiceProcessingEnabled(true)
      let format = input.outputFormat(forBus: 0)
      let converter = try CoachPCM(input: format)
      guard let playback = AVAudioFormat(standardFormatWithSampleRate: 24000, channels: 1),
            engine.outputNode.outputFormat(forBus: 0).channelCount > 0 else { throw BusinessError("audio_unavailable") }
      engine.attach(player)
      engine.connect(player, to: engine.mainMixerNode, format: playback)
      input.installTap(onBus: 0, bufferSize: 1024, format: format) { buffer, _ in
        if current() { deliver(converter.encode(buffer)) }
      }
      tapped = true
      observing = NotificationCenter.default.addObserver(forName: .AVAudioEngineConfigurationChange,
        object: engine, queue: nil) { _ in deliver(nil) }
      guard current() else { return stop() }
      try engine.start()
    } catch {
      stop()
      throw error
    }
  }

  func play(_ pcm: Data, finished: @escaping () -> Void) throws {
    guard engine.isRunning else { throw BusinessError("audio_unavailable") }
    let buffer = try CoachPCM.decode(pcm)
    player.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { _ in finished() }
    if !player.isPlaying { player.play() }
  }

  func interrupt() { if player.isPlaying { player.stop() } }

  func stop() {
    if let observing { NotificationCenter.default.removeObserver(observing) }
    observing = nil
    if tapped { engine.inputNode.removeTap(onBus: 0); tapped = false }
    interrupt()
    engine.stop()
    if let previous {
      let audio = AVAudioSession.sharedInstance()
      try? audio.setActive(false, options: .notifyOthersOnDeactivation)
      try? audio.setCategory(previous.0, mode: previous.1, options: previous.2)
      self.previous = nil
    }
  }
}
#else
private final class CoachDevice: NSObject, CoachHardware, AVCaptureAudioDataOutputSampleBufferDelegate {
  private var session: AVCaptureSession?
  private var output: AVCaptureAudioDataOutput?
  private var graph: AVAudioEngine?
  private var player: AVAudioPlayerNode?
  private var observers: [NSObjectProtocol] = []
  private var deliver: ((Data?) -> Void)?
  private let samples = DispatchQueue(label: "phub.coach.samples")

  func start(_ deliver: @escaping (Data?) -> Void, current: @escaping () -> Bool) throws {
    // Pin one input. Opening the default Bluetooth microphone can reconfigure
    // the output. Only create the playback graph when a reply actually arrives.
    guard current(), let device = AVCaptureDevice.default(for: .audio) else {
      throw BusinessError("audio_unavailable")
    }
    let capture = AVCaptureSession()
    let input = try AVCaptureDeviceInput(device: device)
    let sink = AVCaptureAudioDataOutput()
    sink.audioSettings = [AVFormatIDKey: kAudioFormatLinearPCM, AVSampleRateKey: 16000,
      AVNumberOfChannelsKey: 1, AVLinearPCMBitDepthKey: 16, AVLinearPCMIsFloatKey: false,
      AVLinearPCMIsBigEndianKey: false, AVLinearPCMIsNonInterleaved: false]
    guard capture.canAddInput(input) else { throw BusinessError("audio_unavailable") }
    capture.addInput(input)
    guard capture.canAddOutput(sink) else { throw BusinessError("audio_unavailable") }
    capture.addOutput(sink)
    self.deliver = deliver
    session = capture
    output = sink
    sink.setSampleBufferDelegate(self, queue: samples)
    let center = NotificationCenter.default
    for (name, source) in [(AVCaptureSession.runtimeErrorNotification, capture as AnyObject),
                            (AVCaptureDevice.wasDisconnectedNotification, device as AnyObject)] {
      observers.append(center.addObserver(forName: name, object: source, queue: nil) { _ in deliver(nil) })
    }
    guard current() else { return }
    capture.startRunning()
    guard capture.isRunning else { throw BusinessError("audio_unavailable") }
  }

  func captureOutput(_ output: AVCaptureOutput, didOutput buffer: CMSampleBuffer, from connection: AVCaptureConnection) {
    guard CMSampleBufferDataIsReady(buffer), CMSampleBufferGetNumSamples(buffer) > 0 else { return }
    guard let format = CMSampleBufferGetFormatDescription(buffer),
          let desc = CMAudioFormatDescriptionGetStreamBasicDescription(format)?.pointee,
          desc.mFormatID == kAudioFormatLinearPCM, desc.mSampleRate == 16000,
          desc.mChannelsPerFrame == 1, desc.mBytesPerFrame == 2, desc.mBitsPerChannel == 16,
          desc.mFormatFlags & (kAudioFormatFlagIsBigEndian | kAudioFormatFlagIsFloat) == 0,
          let bytes = CMSampleBufferGetDataBuffer(buffer) else { deliver?(nil); return }
    let count = CMBlockBufferGetDataLength(bytes)
    guard count > 0, count <= 64000 else { deliver?(nil); return }
    var data = Data(count: count)
    let status = data.withUnsafeMutableBytes { dest in
      CMBlockBufferCopyDataBytes(bytes, atOffset: 0, dataLength: count, destination: dest.baseAddress!)
    }
    deliver?(status == noErr ? data : nil)
  }

  func play(_ pcm: Data, finished: @escaping () -> Void) throws {
    let buffer = try CoachPCM.decode(pcm)
    if graph?.isRunning != true {
      guard graph == nil else { throw BusinessError("audio_unavailable") }
      let engine = AVAudioEngine()
      let node = AVAudioPlayerNode()
      guard engine.outputNode.outputFormat(forBus: 0).channelCount > 0 else {
        throw BusinessError("audio_unavailable")
      }
      engine.attach(node)
      engine.connect(node, to: engine.mainMixerNode, format: buffer.format)
      try engine.start()
      graph = engine
      player = node
      observers.append(NotificationCenter.default.addObserver(forName: .AVAudioEngineConfigurationChange,
          object: engine, queue: nil) { [weak engine, deliver] _ in
        if engine?.isRunning == false { deliver?(nil) }
      })
    }
    guard let node = player else { throw BusinessError("audio_unavailable") }
    node.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { _ in finished() }
    if !node.isPlaying { node.play() }
  }

  func interrupt() { player?.stop() }
  func stop() {
    observers.forEach { NotificationCenter.default.removeObserver($0) }
    observers.removeAll()
    output?.setSampleBufferDelegate(nil, queue: nil)
    player?.stop()
    graph?.stop()
    session?.stopRunning()
    output = nil
    session = nil
    graph = nil
    player = nil
  }
}

#endif

final class CoachEngine: CoachAudio {
  private final class Gate {
    private let lock = NSLock()
    private var closed = false
    private var generation = 0
    func valid(_ epoch: Int? = nil) -> Bool {
      lock.lock(); defer { lock.unlock() }
      return !closed && (epoch == nil || generation == epoch)
    }
    func advance(close: Bool) {
      lock.lock(); defer { lock.unlock() }
      generation += 1
      closed = closed || close
    }
  }
  private let gate = Gate()
  // Finish releasing the previous hardware before a new call takes the audio session.
  private static let devices = DispatchQueue(label: "phub.coach.devices", qos: .userInitiated)
  private let io = CoachEngine.devices
  private let hardware: CoachHardware
  private let permission: () -> Bool
  private var deliver: ((Data?) -> Void)?
  private var scheduled = 0
  private var epoch = 0
  private let clock: () -> TimeInterval
  private var lastInput: TimeInterval = 0
  private var watchdog: DispatchSourceTimer?
  var playing: Bool { scheduled > 0 }
  var permitted: Bool { permission() }

  init(hardware: CoachHardware = CoachDevice(), permission: @escaping () -> Bool = {
    AVCaptureDevice.authorizationStatus(for: .audio) == .authorized
  }, clock: @escaping () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }) {
    self.hardware = hardware
    self.permission = permission
    self.clock = clock
  }

  deinit { watchdog?.cancel() }

  func start(_ frame: @escaping (Data?) -> Void) throws {
    guard permitted, deliver == nil, gate.valid() else { throw BusinessError("audio_unavailable") }
    deliver = frame
    // A route can stall without a disconnect notification even after capture
    // started. Track actual samples, not speech activity or network replies.
    lastInput = clock()
    let timer = DispatchSource.makeTimerSource(queue: .main)
    timer.schedule(deadline: .now() + 0.25, repeating: .milliseconds(250))
    timer.setEventHandler { [weak self] in
      guard let self = self, self.gate.valid(), self.clock() - self.lastInput >= 8 else { return }
      self.watchdog?.cancel()
      self.deliver?(nil)
    }
    watchdog = timer
    timer.resume()
    let slots = DispatchSemaphore(value: 16)
    let receive: (Data?) -> Void = { [weak self, gate] data in
      // A terminal device error must survive a full input buffer.
      guard gate.valid(), data?.isEmpty != true,
            data == nil || slots.wait(timeout: .now()) == .success else { return }
      DispatchQueue.main.async {
        defer { if data != nil { slots.signal() } }
        guard let self = self, gate.valid() else { return }
        if data != nil { self.lastInput = self.clock() }
        self.deliver?(data)
      }
    }
    io.async { [hardware, gate] in
      guard gate.valid() else { return }
      do { try hardware.start(receive, current: { gate.valid() }) }
      catch { receive(nil) }
    }
  }

  func play(_ pcm: Data) throws {
    guard gate.valid(), scheduled + pcm.count <= 480000 else { throw BusinessError("audio_unavailable") }
    scheduled += pcm.count
    let generation = epoch
    io.async { [weak self, gate, hardware] in
      guard gate.valid(generation) else { return }
      do {
        try hardware.play(pcm) { [weak self] in
          DispatchQueue.main.async {
            guard let self = self, gate.valid(generation) else { return }
            self.scheduled -= pcm.count
          }
        }
      } catch {
        DispatchQueue.main.async { [weak self] in
          if gate.valid(generation) { self?.deliver?(nil) }
        }
      }
    }
  }

  func interrupt() {
    epoch += 1
    gate.advance(close: false)
    scheduled = 0
    io.async { [hardware] in hardware.interrupt() }
  }

  func stop() {
    guard gate.valid() else { return }
    gate.advance(close: true)
    watchdog?.cancel()
    watchdog = nil
    deliver = nil
    scheduled = 0
    io.async { [hardware] in hardware.stop() }
  }
}

private struct CoachSnapshot {
  let text: String

  init(_ value: [String: Any]) throws {
    guard value["state"] is [String: Any], Set(value.keys).isSubset(of: ["state", "event", "announce"]),
          JSONSerialization.isValidJSONObject(value) else { throw BusinessError("invalid") }
    if let raw = value["event"] {
      guard let event = raw as? String, event.utf16.count <= 80,
            !event.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { throw BusinessError("invalid") }
    }
    if let raw = value["announce"] {
      guard let flag = raw as? NSNumber, CFGetTypeID(flag) == CFBooleanGetTypeID(),
            !flag.boolValue || value["event"] != nil else { throw BusinessError("invalid") }
    }
    let bytes = try JSONSerialization.data(withJSONObject: value, options: [.sortedKeys, .withoutEscapingSlashes])
    guard bytes.count <= 1024 else { throw BusinessError("invalid") }
    text = String(decoding: bytes, as: UTF8.self)
  }
}

/// Owned by one native foreground session. Only call start after native consent
/// and system authorization. expiresAt is an absolute Unix time in seconds.
final class MacLiveCoach {
  var gameBackground: (() -> String?)?
  static var available: Bool { BundledRig.step != nil }

  private func decide(_ c: Call, _ op: String, _ fields: [String: Any]) throws -> [String: Any] {
    guard let step = BundledRig.step else { throw BusinessError("unavailable") }
    var request = fields
    request["op"] = op
    request["state"] = c.policy
    request["now"] = Int(max(0, clock()) * 1000)
    let input = try JSONSerialization.data(withJSONObject: request)
    var output = [UInt8](repeating: 0, count: 128 * 1024)
    let size = input.withUnsafeBytes { raw in
      output.withUnsafeMutableBufferPointer { bytes in
        step(raw.bindMemory(to: UInt8.self).baseAddress, raw.count, bytes.baseAddress, bytes.count)
      }
    }
    guard size > 0, size <= output.count,
          let reply = try JSONSerialization.jsonObject(with: Data(output.prefix(size))) as? [String: Any]
    else { throw BusinessError("invalid_event") }
    if let code = reply["error"] as? String { throw BusinessError(code) }
    guard let state = reply["state"] as? [String: Any] else { throw BusinessError("invalid_event") }
    c.policy = state
    return reply
  }

  private final class Call {
    enum Phase { case connecting, configuring, listening }
    let stream = UUID().uuidString
    let wire: CoachWire
    let audio: CoachAudio
    let current: () -> Bool
    let status: (String) -> Void
    let ended: (String) -> Void
    let expiresAt: TimeInterval
    let started: TimeInterval
    var phase = Phase.connecting
    var timer: DispatchSourceTimer?
    var input = Data()
    var queued = 0
    var inputStarted = false
    var sent = 0
    var latest: CoachSnapshot
    var pending: CoachSnapshot?
    var sequence = 0
    var policy = [String: Any]()
    var transcript = ""

    init(wire: CoachWire, audio: CoachAudio, latest: CoachSnapshot, expiresAt: TimeInterval, started: TimeInterval,
         current: @escaping () -> Bool, status: @escaping (String) -> Void, ended: @escaping (String) -> Void) {
      self.wire = wire
      self.audio = audio
      self.latest = latest
      self.expiresAt = expiresAt
      self.started = started
      self.current = current
      self.status = status
      self.ended = ended
    }
    func stop() {
      timer?.cancel()
      timer = nil
      wire.close()
      audio.stop()
      input.removeAll()
      transcript = ""
    }
  }

  private let makeWire: () -> CoachWire
  private let makeAudio: () -> CoachAudio
  private let clock: () -> TimeInterval
  private var call: Call?
  var active: Bool { call != nil }

  convenience init() {
    self.init(wire: { CoachSocket() }, audio: { CoachEngine() }, clock: { ProcessInfo.processInfo.systemUptime })
  }

  init(wire: @escaping () -> CoachWire, audio: @escaping () -> CoachAudio, clock: @escaping () -> TimeInterval) {
    makeWire = wire
    makeAudio = audio
    self.clock = clock
  }

  deinit { call?.stop() }

  @discardableResult
  func start(origin: URL?, token: String?, expiresAt: TimeInterval, initial: [String: Any], consent: Bool,
             current: @escaping () -> Bool, status: @escaping (String) -> Void,
             ended: @escaping (String) -> Void) throws -> String {
    precondition(Thread.isMainThread)
    guard call == nil else { throw BusinessError("busy") }
    guard consent, current(), let token = token, !token.isEmpty, token.utf8.count <= 16384,
          token.utf8.allSatisfy({ $0 > 32 && $0 < 127 }),
          expiresAt.isFinite, expiresAt > Date().timeIntervalSince1970 else { throw BusinessError("unauthorized") }
    guard let origin = origin, MacAccount.origin(origin.absoluteString) != nil,
          var parts = URLComponents(url: origin, resolvingAgainstBaseURL: false) else {
      throw BusinessError("unavailable")
    }
    parts.scheme = "wss"
    parts.path = "/api/host/live"
    guard let endpoint = parts.url else { throw BusinessError("unavailable") }
    let first = try CoachSnapshot(initial)
    let audio = makeAudio()
    guard audio.permitted else { throw BusinessError("microphone_denied") }
    var request = URLRequest(url: endpoint)
    request.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
    let c = Call(wire: makeWire(), audio: audio, latest: first, expiresAt: expiresAt, started: clock(),
                 current: current, status: status, ended: ended)
    guard Self.available else { throw BusinessError("unavailable") }
    call = c
    let timer = DispatchSource.makeTimerSource(queue: .main)
    timer.schedule(deadline: .now() + 0.2, repeating: .milliseconds(200))
    timer.setEventHandler { [weak self, weak c] in
      guard let self = self, let c = c, self.valid(c) else { return }
      self.flush(c)
    }
    c.timer = timer
    timer.resume()
    c.wire.open(request) { [weak self, weak c] text in
      guard let self = self, let c = c, self.valid(c) else { return }
      guard let text = text else { return self.end(c, "disconnected") }
      do { try self.receive(c, text) }
      catch let error as BusinessError { self.end(c, error.code) }
      catch { self.end(c, "failed") }
    }
    if call === c { status("正在连接语音陪玩…") }
    return c.stream
  }

  func update(stream: String, seq: Int, snapshot: [String: Any]) throws {
    precondition(Thread.isMainThread)
    guard let c = call, c.stream == stream, valid(c) else { throw BusinessError("closed") }
    guard seq > c.sequence else { throw BusinessError("stale_turn") }
    let next = try CoachSnapshot(snapshot)
    c.sequence = seq
    c.pending = next.text == c.latest.text ? nil : next
    flush(c)
  }

  func cancel() {
    precondition(Thread.isMainThread)
    if let c = call { end(c, "cancelled") }
  }

  private func end(_ c: Call, _ reason: String) {
    guard call === c else { return }
    call = nil
    c.stop()
    c.ended(reason)
  }

  private func valid(_ c: Call) -> Bool {
    guard call === c else { return false }
    let elapsed = clock() - c.started
    let reason: String
    if !c.current() { reason = "revoked" }
    else if Date().timeIntervalSince1970 >= c.expiresAt || elapsed >= 120 { reason = "expired" }
    else if c.phase != .listening && elapsed >= 15 { reason = "timeout" }
    else if !c.audio.permitted { reason = "microphone_denied" }
    else { return call === c }
    end(c, reason)
    return false
  }

  private func send(_ c: Call, _ type: String, _ body: [String: Any] = [:]) {
    guard valid(c) else { return }
    var packet = body
    packet["type"] = type
    packet["event_id"] = "evt_" + UUID().uuidString
    guard let data = try? JSONSerialization.data(withJSONObject: packet, options: [.withoutEscapingSlashes]),
          c.queued + data.count <= 256000 else { return end(c, "backpressure") }
    let count = data.count
    c.queued += count
    c.wire.send(String(decoding: data, as: UTF8.self)) { [weak self, weak c] ok in
      guard let self = self, let c = c, self.call === c else { return }
      c.queued -= count
      if !ok { self.end(c, "disconnected") }
    }
  }

  private func capture(_ c: Call, _ bytes: Data?) {
    guard valid(c), c.phase == .listening else { return }
    guard let bytes = bytes, bytes.count.isMultiple(of: 2), bytes.count <= 64000 else { return end(c, "audio_unavailable") }
    if bytes.isEmpty { return }
    if !c.inputStarted {
      c.inputStarted = true
      c.status("正在听 · 说话即可打断")
      guard valid(c) else { return }
    }
    c.input.append(bytes)
    while c.input.count >= 3200, call === c {
      let frame = c.input.prefix(3200).base64EncodedString()
      c.input.removeFirst(3200)
      c.sent += frame.utf8.count
      guard c.sent <= 5200000 else { return end(c, "limit") }
      send(c, "input_audio_buffer.append", ["audio": frame])
    }
  }

  // Coalesce full states, never replay delayed announcements during speech.
  private func flush(_ c: Call) {
    guard c.phase == .listening, let next = c.pending else { return }
    do {
      let action = try decide(c, "poll", ["snapshot":next.text, "playing":c.audio.playing])
      guard let text = action["text"] as? String else { return }
      c.pending = nil
      c.latest = next
      let content = [["type":"input_text", "text":text]]
      let item: [String: Any] = ["type":"message", "role":"user", "content":content]
      send(c, "conversation.item.create", ["item":item])
      if action["speak"] as? Bool == true { send(c, "response.create") }
    } catch let error as BusinessError { end(c, error.code) }
    catch { end(c, "failed") }
  }

  private func receive(_ c: Call, _ text: String) throws {
    guard text.utf8.count <= 65536,
          let event = try JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any],
          let type = event["type"] as? String else { throw BusinessError("invalid_event") }
    if type == "error" { throw BusinessError("failed") }
    switch c.phase {
    case .connecting:
      guard type == "session.created" else { throw BusinessError("invalid_event") }
      c.phase = .configuring
      let reply = try decide(c, "config", [
        "snapshot": c.latest.text, "webContext": gameBackground?() ?? ""
      ])
      guard let config = reply["config"] as? [String: Any] else { throw BusinessError("invalid_event") }
      send(c, "session.update", ["session":config])
    case .configuring:
      guard type == "session.updated" else { throw BusinessError("invalid_event") }
      c.phase = .listening
      try c.audio.start { [weak self, weak c] frame in
        if let c = c { self?.capture(c, frame) }
      }
      guard valid(c) else { return }
      if !c.inputStarted { c.status("正在准备麦克风…") }
      if valid(c) { flush(c) }
    case .listening:
      let action = try decide(c, "event", ["event":event])
      if action["interrupt"] as? Bool == true {
        c.transcript = ""
        c.audio.interrupt()
        c.status("正在听…")
      }
      if action["reset"] as? Bool == true { c.transcript = "" }
      if action["play"] as? Bool == true {
        guard let delta = event["delta"] as? String, let audio = Data(base64Encoded: delta),
              !audio.isEmpty, audio.count.isMultiple(of: 2) else { throw BusinessError("invalid_audio") }
        try c.audio.play(audio)
      }
      if let delta = action["caption"] as? String {
        c.transcript = String((c.transcript + delta).suffix(180))
        c.status(c.transcript)
      }
    }
  }
}
