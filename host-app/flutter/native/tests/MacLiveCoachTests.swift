import Foundation
import AVFoundation

private final class MockWire: CoachWire {
  var request: URLRequest?
  var receive: ((String?) -> Void)?
  var sent = [[String: Any]]()
  var closed = 0
  var block = false
  var completions = [(Bool) -> Void]()

  func open(_ request: URLRequest, receive: @escaping (String?) -> Void) {
    precondition(self.request == nil)
    self.request = request
    self.receive = receive
  }
  func send(_ message: String, completed: @escaping (Bool) -> Void) {
    precondition(closed == 0)
    let packet = try! JSONSerialization.jsonObject(with: Data(message.utf8)) as! [String: Any]
    precondition(packet["event_id"] is String && !message.contains("test-access"))
    sent.append(packet)
    if block { completions.append(completed) } else { completed(true) }
  }
  func close() { closed += 1 }
  func emit(_ type: String, _ values: [String: Any] = [:]) {
    var event = values
    event["type"] = type
    receive?(String(decoding: try! JSONSerialization.data(withJSONObject: event), as: UTF8.self))
  }
  func ready() {
    emit("session.created")
    emit("session.updated")
  }
  var types: [String] { sent.map { $0["type"] as! String } }
}

private final class MockAudio: CoachAudio {
  var permitted = true
  var playing = false
  var input: ((Data?) -> Void)?
  var output = [Data]()
  var cuts = 0
  var stopped = 0

  func start(_ frame: @escaping (Data?) -> Void) throws {
    precondition(input == nil)
    input = frame
  }
  func play(_ pcm: Data) throws {
    output.append(pcm)
    playing = true
  }
  func interrupt() { cuts += 1; playing = false }
  func stop() { stopped += 1; playing = false }
}

private final class Fixture {
  var wire = MockWire()
  var audio = MockAudio()
  var now = 0.0
  var current = true
  var status = [String]()
  var ended = [String]()
  lazy var coach = MacLiveCoach(wire: { [unowned self] in self.wire }, audio: { [unowned self] in self.audio },
                               clock: { [unowned self] in self.now })

  @discardableResult
  func start(_ origin: String = "https://server.invalid", token: String? = "test-access",
             consent: Bool = true, expiry: Double = Date().timeIntervalSince1970 + 3600) throws -> String {
    try coach.start(origin: URL(string: origin), token: token, expiresAt: expiry,
                    initial: ["state":["score":0]], consent: consent, current: { [weak self] in self?.current == true },
                    status: { [weak self] in self?.status.append($0) }, ended: { [weak self] in self?.ended.append($0) })
  }
}

@main
private struct LiveCoachTests {
  static func rejects(_ expected: String, _ work: () throws -> Void) {
    do { try work(); preconditionFailure("Unexpected success") }
    catch let error as BusinessError { precondition(error.code == expected, error.code) }
    catch { preconditionFailure("Unexpected error") }
  }

  static func syntheticPCM() throws -> Data {
    let format = AVAudioFormat(standardFormatWithSampleRate: 48000, channels: 2)!
    let source = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 4800)!
    source.frameLength = 4800
    for i in 0..<4800 {
      let sample = Float(sin(Double(i) * .pi * 880 / 48000) * 0.5)
      source.floatChannelData![0][i] = sample
      source.floatChannelData![1][i] = sample
    }
    let encoder = try CoachPCM(input: format)
    let combined = encoder.encode(source)! + encoder.encode(source)!
    precondition((6000...6400).contains(combined.count))
    let frame = Data(combined.prefix(3200))
    let decoded = try CoachPCM.decode(frame)
    precondition(decoded.format.sampleRate == 24000 && decoded.format.channelCount == 1 && decoded.frameLength == 1600)
    let samples = UnsafeBufferPointer(start: decoded.floatChannelData![0], count: 1600)
    precondition((0.45...0.55).contains(samples.max()!) && samples.min()! < -0.45)
    rejects("invalid_audio") { _ = try CoachPCM.decode(Data([1])) }
    print("PASS synthetic stereo 48 kHz → mono PCM16 16 kHz → 24 kHz playback buffer")
    return frame
  }

  static func permissions() throws {
    let f = Fixture()
    rejects("unauthorized") { try f.start(token: nil) }
    rejects("unauthorized") { try f.start(token: "a\r\nb") }
    rejects("unauthorized") { try f.start(consent: false) }
    rejects("unauthorized") { try f.start(expiry: 0) }
    rejects("unavailable") { try f.start("http://server.invalid") }
    rejects("unavailable") { try f.start("https://server.invalid/path") }
    rejects("unavailable") { try f.start("https://u:p@server.invalid") }
    f.current = false
    rejects("unauthorized") { try f.start() }
    f.current = true
    f.audio.permitted = false
    rejects("microphone_denied") { try f.start() }
    precondition(f.wire.request == nil && f.audio.input == nil && !f.coach.active)
    print("PASS missing/expired credential, invalid release, revoked session and denied microphone fail before transport")
  }

  static func lifecycle(_ pcm: Data) throws {
    let f = Fixture()
    let stream = try f.start()
    let wire = f.wire
    let audio = f.audio
    rejects("busy") { try f.start() }
    precondition(wire.request?.url?.absoluteString == "wss://server.invalid/api/host/live")
    precondition(wire.request?.value(forHTTPHeaderField: "Authorization") == "Bearer test-access")
    precondition(audio.input == nil)
    wire.emit("session.created")
    precondition(wire.types == ["session.update"] && audio.input == nil)
    let config = wire.sent[0]["session"] as! [String: Any]
    precondition((config["tools"] as? [Any])?.isEmpty == true && config["max_response_output_tokens"] as? Int == 256)
    precondition((config["turn_detection"] as? [String: String])?["type"] == "server_vad")
    wire.emit("session.updated")
    precondition(f.status.last == "正在准备麦克风…")
    audio.input?(Data())
    precondition(f.status.last == "正在准备麦克风…")
    audio.input?(Data(pcm.prefix(1600)))
    precondition(f.status.last == "正在听 · 说话即可打断")
    precondition(wire.sent.count == 1)
    audio.input?(Data(pcm.suffix(1600)))
    precondition(wire.sent.last?["audio"] as? String == pcm.base64EncodedString())
    wire.emit("response.created", ["response":["id":"one"]])
    let old = ["response_id":"one", "delta":pcm.base64EncodedString()]
    wire.emit("response.audio.delta", old)
    precondition(audio.output == [pcm] && audio.playing)
    wire.emit("input_audio_buffer.speech_started")
    precondition(audio.cuts == 1 && !audio.playing)
    wire.emit("input_audio_buffer.speech_stopped")
    wire.emit("response.created", ["response":["id":"one"]])
    wire.emit("response.audio.delta", old)
    precondition(audio.output == [pcm])
    wire.emit("response.created", ["response":["id":"two"]])
    wire.emit("response.audio.delta", old)
    wire.emit("response.done", ["response":["id":"one"]])
    wire.emit("response.audio_transcript.delta", ["response_id":"one", "delta":"stale"])
    precondition(!f.status.contains("stale") && audio.output == [pcm])
    wire.emit("response.audio_transcript.delta", ["response_id":"two", "delta":"new"])
    wire.emit("response.audio.delta", ["response_id":"two", "delta":pcm.base64EncodedString()])
    precondition(f.status.last == "new" && audio.output.count == 2)
    wire.block = true
    audio.input?(pcm)
    f.coach.cancel()
    f.coach.cancel()
    precondition(wire.closed == 1 && audio.stopped == 1 && f.ended == ["cancelled"])
    f.wire = MockWire()
    f.audio = MockAudio()
    _ = try f.start()
    f.wire.ready()
    audio.input?(pcm)
    wire.emit("error")
    wire.completions.first?(false)
    rejects("closed") { try f.coach.update(stream: stream, seq: 1, snapshot: ["state":[:]]) }
    precondition(f.coach.active && f.wire.types == ["session.update"])
    f.current = false
    f.audio.input?(pcm)
    precondition(!f.coach.active && f.wire.types == ["session.update"] && f.ended.last == "revoked")
    print("PASS WSS contract, delayed capture, barge-in, stale audio/subtitles, cancel, restart, late callbacks and logout")
  }

  static func updates() throws {
    let f = Fixture()
    let stream = try f.start()
    func offer(_ seq: Int, _ data: [String: Any]) throws {
      try f.coach.update(stream: stream, seq: seq, snapshot: data)
    }
    rejects("invalid") { try offer(1, ["state":[:], "private":"denied"]) }
    rejects("invalid") { try offer(1, ["state":["key":String(repeating:"汉", count:350)]]) }
    rejects("invalid") { try offer(1, ["state":[:], "announce":1]) }
    rejects("invalid") { try offer(1, ["state":[:], "announce":true]) }
    try offer(1, ["state":["turn":1]])
    try offer(2, ["state":["turn":2]])
    rejects("stale_turn") { try offer(1, ["state":[:]]) }
    f.wire.ready()
    precondition(f.wire.types == ["session.update", "conversation.item.create"])
    let item = f.wire.sent[1]["item"] as! [String: Any]
    let content = item["content"] as! [[String: String]]
    precondition(content.first?["text"] == #"游戏状态 {"state":{"turn":2}}"#)
    let update: [String: Any] = ["state":["turn":3], "event":"警告", "announce":true]
    try offer(3, update)
    precondition(f.wire.types.count == 2)
    f.now = 0.55
    try offer(4, update)
    precondition(f.wire.types.suffix(2) == ["conversation.item.create", "response.create"])
    f.wire.emit("response.created", ["response":["id":"answer"]])
    f.wire.emit("response.done", ["response":["id":"answer"]])
    f.now = 10
    f.wire.emit("input_audio_buffer.speech_started")
    try offer(5, ["state":["turn":4], "event":"警告", "announce":true])
    precondition(f.wire.types.last == "conversation.item.create")
    f.wire.emit("input_audio_buffer.speech_stopped")
    for i in 6...12 {
      f.now += 10
      try offer(i, ["state":["turn":i], "event":"警告", "announce":true])
      f.wire.emit("response.created", ["response":["id":String(i)]])
      f.wire.emit("response.done", ["response":["id":String(i)]])
    }
    precondition(f.wire.types.filter { $0 == "response.create" }.count == 6)
    f.now = 120
    RunLoop.main.run(until: Date().addingTimeInterval(0.35))
    precondition(!f.coach.active && f.ended == ["expired"])
    print("PASS state validation, latest-only delivery, stale sequence, speech suppression, six reminders and 120s deadline")
  }

  static func limits(_ pcm: Data) throws {
    let f = Fixture()
    try f.start()
    f.wire.ready()
    f.wire.block = true
    for _ in 0..<65 { f.audio.input?(pcm) }
    precondition(f.ended == ["backpressure"] && f.audio.stopped == 1)
    f.wire = MockWire()
    f.audio = MockAudio()
    try f.start()
    f.wire.ready()
    for i in 0...10 { f.wire.emit("response.created", ["response":["id":String(i)]]) }
    precondition(f.ended.last == "limit" && !f.coach.active)
    f.wire = MockWire()
    f.audio = MockAudio()
    try f.start()
    f.wire.ready()
    f.audio.permitted = false
    f.audio.input?(pcm)
    precondition(f.ended.last == "microphone_denied" && f.wire.types == ["session.update"])
    print("PASS blocked transport, reply quota and mid-call microphone permission loss")
  }

  // Reproduce a device that takes time to switch profiles, then posts an
  // input callback after stop. Neither operation may block the AppKit thread.
  private final class SlowDevice: CoachHardware {
    let installing = DispatchSemaphore(value: 0)
    let resume = DispatchSemaphore(value: 0)
    let stopped = DispatchSemaphore(value: 0)
    var output = 0
    func start(_ receive: @escaping (Data?) -> Void, current: @escaping () -> Bool) throws {
      precondition(!Thread.isMainThread)
      installing.signal()
      precondition(resume.wait(timeout: .now()+2) == .success)
      precondition(!current())
      receive(Data([1,2]))
    }
    func play(_ pcm: Data, finished: @escaping () -> Void) throws { output += 1 }
    func interrupt() { precondition(!Thread.isMainThread) }
    func stop() { precondition(!Thread.isMainThread); stopped.signal() }
  }

  static func responsiveness(_ pcm: Data) throws {
    let device = SlowDevice()
    let engine = CoachEngine(hardware: device, permission: { true })
    var frames = 0
    try engine.start { _ in frames += 1 }
    precondition(device.installing.wait(timeout: .now()+1) == .success)
    try engine.play(pcm)
    engine.interrupt()
    engine.stop()
    engine.stop()
    device.resume.signal()
    precondition(device.stopped.wait(timeout: .now()+1) == .success)
    RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.05))
    precondition(frames == 0 && device.output == 0 && !engine.playing)
    print("PASS stop while route is blocked, no UI wait, late input and queued playback discarded")
  }

  private final class StalledDevice: CoachHardware {
    var input: ((Data?) -> Void)?
    let ready = DispatchSemaphore(value: 0)
    let closed = DispatchSemaphore(value: 0)
    func start(_ deliver: @escaping (Data?) -> Void, current: @escaping () -> Bool) {
      input = deliver
      ready.signal()
    }
    func play(_ pcm: Data, finished: @escaping () -> Void) { finished() }
    func interrupt() {}
    func stop() { closed.signal() }
  }

  static func stalledCapture() throws {
    for started in [false, true] {
      let device = StalledDevice()
      var now = 0.0
      let engine = CoachEngine(hardware: device, permission: { true }, clock: { now })
      var errors = 0
      var frames = 0
      try engine.start { frame in
        if frame == nil { errors += 1; engine.stop() }
        else { frames += 1 }
      }
      precondition(device.ready.wait(timeout: .now()+1) == .success)
      now = 7
      if started {
        // Digital silence is still a healthy input device.
        device.input?(Data(repeating: 0, count: 3200))
        RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.05))
        now = 14
      }
      device.input?(Data())
      RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.35))
      precondition(errors == 0 && frames == (started ? 1 : 0))
      now += 1
      RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.35))
      precondition(errors == 1 && device.closed.wait(timeout: .now()+1) == .success)
      device.input?(Data([0, 0]))
      device.input?(nil)
      RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.05))
      precondition(errors == 1 && frames == (started ? 1 : 0))
    }
    print("PASS 8s capture timeout before and after first frame, silence accepted, empty and stale frames ignored")
  }

  static func disconnectWithFullQueue() throws {
    let device = StalledDevice()
    let engine = CoachEngine(hardware: device, permission: { true })
    var frames = 0
    var errors = 0
    try engine.start { frame in
      if frame == nil { errors += 1; engine.stop() }
      else { frames += 1 }
    }
    precondition(device.ready.wait(timeout: .now()+1) == .success)
    // Fill the pending callbacks before the main loop can consume any.
    for _ in 0..<32 { device.input?(Data([0, 0])) }
    device.input?(nil)
    device.input?(nil)
    RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.1))
    precondition(frames == 16 && errors == 1)
    precondition(device.closed.wait(timeout: .now()+1) == .success)
    print("PASS full input queue preserves terminal device error and stops only once")
  }

  static func main() throws {
    precondition(BundledRig.run != nil && MacLiveCoach.available)
    let pcm = try syntheticPCM()
    try responsiveness(pcm)
    try stalledCapture()
    try disconnectWithFullQueue()
    try permissions()
    try lifecycle(pcm)
    try updates()
    try limits(pcm)
  }
}
