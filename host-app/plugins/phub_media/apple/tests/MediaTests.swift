import Foundation
import AVFoundation
import AppKit
import PHubSpeech

/// Runs on macOS without starting Flutter, a simulator, an app window or a network request.
@main enum MediaTests {
  typealias Row = [String: Any]
  static let owner = MacConversations.hash(UUID().uuidString)
  static let key = UUID().uuidString
  static let videos = AppleVideos()

  static func invoke(_ action: String, _ args: Row = [:], account: String = owner, file: URL? = nil) async throws -> Row {
    try await withCheckedThrowingContinuation { result in
      videos.handle(args.merging(["action": action, "id": key]) { value, _ in value }, owner: account,
                    presenter: nil, authorize: { ([MacRole.xiaopi], nil) }, pick: { $0(file) },
                    current: { true }, command: { method, _, done in
        precondition(method == "read")
        done([:])
      }) { result.resume(with: $0.mapError { $0 as Error }) }
    }
  }

  static func finished() async throws -> Row {
    for _ in 0..<100 {
      let data = try await invoke("read")
      if data["analysisBusy"] as? Bool == false { return data }
      try await Task.sleep(nanoseconds: 100_000_000)
    }
    throw BusinessError("timeout")
  }

  static func sessionTests() throws {
    let session = MediaSession(owner: owner, duration: 10000)
    session.emit("ready", position: 0, playing: false)
    let original = session.snapshot()
    try session.validate(original, owner: owner, reading: false)
    precondition((try? session.validate(original, owner: "other", reading: true)) == nil)
    session.remember("old", generation: session.generation)
    precondition(session.history.isEmpty)
    session.invalidate(clearHistory: true)
    session.emit("watch", position: 4500, playing: true, role: "second")
    precondition(session.history.isEmpty && session.roleID == "second")
    try session.validate(original, owner: owner, reading: true)
    precondition((try? session.validate(original, owner: owner, reading: false)) == nil)
    for i in 1...50 { session.emit("progress", position: i, playing: true) }
    precondition((session.snapshot(after: 0)["events"] as? [Row])?.count == 3)
    for i in 1...50 { session.emit("paused", position: i, playing: false) }
    let count = (session.snapshot(after: 0)["events"] as! [Row]).count
    precondition(count == 32)
    session.invalidate(clearHistory: true)
    session.emit("closed", position: 5000, playing: false)
    session.emit("progress", position: 6000, playing: true)
    precondition(session.closed && session.roleID == nil)
    precondition((try? session.validate(session.snapshot(), owner: owner, reading: false)) == nil)
    let event = session.snapshot()["player"] as! Row
    precondition(event["positionMs"] as? Int == 5000)
    print("session bounds, account and generation checks passed")
  }

  static func timelineTests() throws {
    var notes = VideoNotes()
    notes.narration = [.init(start: 10000, end: 17000, text: "key")]
    notes.dialogue = [.init(start: 10000, end: 12000, text: "spare key")]
    notes.summaries = [.init(start: 0, end: 30000, text: "summary")]
    try notes.validate()
    let hook: Row = ["producer": "fixture.event", "id": "digest", "name": "event",
      "output": ["kind": "event", "id": "dark"], "annotations": [["startMs": 0, "endMs": 5000, "text": "dark"] as Row]]
    let trace: Row = ["values": [Double](repeating: 0.5, count: 6), "duration": 30000, "extensions": [hook]]
    let timeline = MediaTimeline(duration: 30000, notes: notes, trace: trace)
    for ms in [9999, 10000, 11999, 12000, 17000, 17001, 11000, 9999] {
      let evidence = notes.evidence(ms)
      let dialogue = evidence["dialogue"]!
      precondition(dialogue.count == (ms >= 12000 ? 1 : 0), "unfinished dialogue leaked to watch")
      if let line = dialogue.first { precondition(line[1] as? Int == 12000) }
      let scene = evidence["narration"]!
      precondition(scene.count == (ms >= 10000 ? 1 : 0))
      if let item = scene.first {
        precondition(item[0] as? Int == 10000 && item[1] as? Int == min(ms, 17000),
                     "future scene end leaked to watch")
      }
      precondition(timeline.recent(ms).allSatisfy {
        ($0["availableAtMs"] as! Int) <= ms && ($0["endMs"] as! Int) <= ms
      })
    }
    print("watch clips ongoing scenes, withholds unfinished dialogue and future track ends across rewind")
    precondition(timeline.inputs(["dialogue"], start: 0, end: 11999).isEmpty)
    precondition(timeline.inputs(["dialogue"], start: 11999, end: 12000).count == 1)
    precondition(timeline.inputs(["dialogue"], start: 12000, end: 29999).isEmpty)
    let descriptions = ["scene.description"]
    precondition(timeline.inputs(descriptions, start: 0, end: 9999).isEmpty)
    let boundary = timeline.inputs(descriptions, start: 0, end: 10000)
    precondition(boundary.count == 1 && boundary[0]["endMs"] as? Int == 10000, "future scene end leaked to hook")
    precondition(timeline.inputs(descriptions, start: 10000, end: 12000).isEmpty)
    let inside = timeline.inputs(descriptions, start: 0, end: 11000)
    precondition(inside[0]["endMs"] as? Int == 11000 && inside[0]["availableAtMs"] as? Int == 10000)
    let display = try timeline.preview(["producer": MediaTimeline.preparation, "trackId": "scene.description",
                                        "startMs": 10000, "endMs": 11000, "limit": 1])
    precondition((display["entries"] as! [Row])[0]["endMs"] as? Int == 17000)
    print("plugin input clamps scene ends at the window boundary, preview retains original timing")
    let preview: Row = ["producer": "fixture.event", "trackId": "dark", "startMs": 0, "endMs": 5001, "limit": 1]
    for (field, value) in ["limit": true, "startMs": false] {
      let malformed = preview.merging([field: NSNumber(value: value)]) { _, v in v }
      precondition((try? timeline.preview(malformed)) == nil)
    }
    let early = try timeline.preview(preview.merging(["endMs": 5000]) { _, v in v })
    let visible = try timeline.preview(preview.merging(["startMs": 5000]) { _, v in v })
    precondition((early["entries"] as! [Row]).isEmpty && (visible["entries"] as! [Row]).count == 1)
    precondition(timeline.recent(4999).isEmpty)
    precondition(timeline.recent(5000).count == 2)
    precondition(timeline.recent(29999).count == 1 && timeline.recent(30000).count == 2)
    precondition(timeline.recent(11000).allSatisfy { ($0["availableAtMs"] as! Int) <= 11000 })
    precondition(MediaTimeline(duration: 30000, notes: nil, trace: trace).canWatch)
    let audio: Row = ["duration": 10_000, "audioCurves": [[Double](repeating: 0.25, count: 20)]]
    let sound = MediaTimeline(duration: 10_000, notes: nil, trace: audio)
    precondition(sound.recent(2499).isEmpty && sound.recent(2500).count == 1)
    precondition(sound.recent(2499).isEmpty, "rewind exposed future audio")
    var corrupted = notes
    corrupted.durationMs = Int.max
    precondition((try? corrupted.validate()) == nil, "unbounded notes duration accepted")
    print("curve, event, segment, summary and rewind boundaries passed")
  }

  static func pageTests() throws {
    // The first and last ten points fall outside this half-open window.
    let trace: Row = ["duration": 140_000, "values": (0..<140).map { Double($0) / 140 }]
    let timeline = MediaTimeline(duration: 140_000, notes: nil, trace: trace)
    let args: Row = ["producer": MediaTimeline.brightness, "trackId": "brightness",
                     "startMs": 11_000, "endMs": 131_000, "limit": 64]
    func page(_ changes: Row = [:]) throws -> Row {
      try timeline.preview(args.merging(changes) { _, v in v })
    }
    let first = try page()
    let firstRows = first["entries"] as! [Row]
    precondition(firstRows.count == 64 && first["nextOffset"] as? Int == 64, "missing first page continuation")
    let second = try page(["offset": first["nextOffset"]!, "digest": MediaTimeline.brightness])
    let secondRows = second["entries"] as! [Row]
    precondition(secondRows.count == 56 && second["nextOffset"] == nil)
    let times = (firstRows + secondRows).map { $0["availableAtMs"] as! Int }
    precondition(times == (11...130).map { $0 * 1000 })
    let exact = try page(["offset": 56])
    precondition((exact["entries"] as! [Row]).count == 64 && exact["nextOffset"] == nil)
    for offset in [120, 121, Int(Int32.max)] {
      let empty = try page(["offset": offset])
      precondition((empty["entries"] as! [Row]).isEmpty && empty["nextOffset"] == nil)
    }
    for value: Any in [-1, Int(Int32.max) + 1, Int.max, "0", 1.5, 1.0, true, NSNull()] {
      precondition((try? page(["offset": value])) == nil, "malformed preview offset accepted")
    }
    for value: Any in ["", "stale", 1, true, NSNull()] {
      precondition((try? page(["digest": value])) == nil, "malformed preview digest accepted")
    }
    // The final five audio samples share the same availability time.
    let audio: Row = ["duration": 10_000, "audioCurves": [[Double](repeating: 0.25, count: 20)]]
    let sound = MediaTimeline(duration: 10_000, notes: nil, trace: audio)
    var starts = [Int]()
    for offset in [0, 2, 4] {
      let result = try sound.preview(["producer": MediaTimeline.audio, "trackId": "activity", "startMs": 10_000,
                                      "endMs": 10_001, "offset": offset, "limit": 2])
      let rows = result["entries"] as! [Row]
      precondition(rows.allSatisfy { $0["availableAtMs"] as? Int == 10_000 })
      starts += rows.map { $0["startMs"] as! Int }
      precondition(result["nextOffset"] as? Int == (offset == 4 ? nil : offset + 2))
    }
    precondition(starts == [7500, 8000, 8500, 9000, 9500])
    print("preview 120 samples in 64+56, stable ties, exact tail, Int32 bounds and digest rejection passed")
  }

  @MainActor static func playerTests(_ video: URL) async throws {
    _ = NSApplication.shared.setActivationPolicy(.prohibited)
    var roles = [MacRole.xiaopi, MacRole(id: "test", name: "Test", description: "", persona: "fixture")]
    // The transport test uses a cloud provider that cannot issue credentials.
    let custom = try HostCustomModel(address: "https://example.invalid", model: "fixture", secret: "unused")
    precondition(VideoEndpoint.custom(custom).videoDestination == custom.videoDestination)
    let model = VideoEndpoint.cloud("fixture") { preconditionFailure("Unconsented credential lookup") }
    for path in ["", "/v1"] {
      let access = MacAccount.ChatAccess(base: URL(string: "https://example.invalid" + path)!,
                                         key: "fixture-only", model: "test-luna")
      let request = try VideoEndpoint.model(access).videoRequest(["model": "other"])
      precondition(request.url?.absoluteString == "https://example.invalid/v1/chat/completions")
      let body = try JSONSerialization.jsonObject(with: request.httpBody!) as! Row
      precondition(body["model"] as? String == "test-luna" && body["key"] == nil)
    }
    let curves: Row = ["duration": 12000, "values": [0.2, 0.4]]
    let timeline = MediaTimeline(duration: 12000, notes: nil, trace: curves)
    var authorizationChecks = 0
    let view = AppleMediaPlayer(asset: AVURLAsset(url: video), owner: owner, key: key, notes: nil, timeline: timeline) {
      authorizationChecks += 1
      return (roles, model)
    }
    view.observePlayer()
    func seen(_ event: String) -> Bool {
      (view.log.snapshot(after: 0)["events"] as! [Row]).contains { $0["type"] as? String == event }
    }
    func wait(_ event: String) async throws {
      for _ in 0..<100 {
        if seen(event) { return }
        try await Task.sleep(nanoseconds: 50_000_000)
      }
      throw BusinessError("missing " + event)
    }
    try view.command(["op": "volume", "value": 0.0])
    try view.command(["op": "play"])
    try await wait("ready")
    try await wait("playing")
    try await wait("progress")
    precondition(view.log.roleID == nil && authorizationChecks == 0)
    try view.command(["op": "pause"])
    var failures = [String]()
    view.log.remember("late ordinary reply", generation: view.log.generation)
    if !view.log.history.isEmpty { failures.append("ordinary playback retained history") }
    let fresh = MediaSession(owner: owner, duration: 1)
    let malformed: Row = ["id": fresh.id, "generation": NSNumber(value: true)]
    if (try? fresh.validate(["session": malformed], owner: owner, reading: false)) != nil {
      failures.append("boolean generation accepted")
    }
    try view.command(["op": "seek", "positionMs": 4500])
    try await wait("seeked")
    precondition((try? view.command(["op": "seek", "positionMs": -1])) == nil)
    precondition((try? view.command(["op": "speed", "value": 4.01])) == nil)
    precondition((try? view.command(["op": "volume", "value": 1.1])) == nil)
    precondition((try? view.command(["op": "speed", "value": NSNumber(value: true)])) == nil)
    try view.watch(roleID: roles[0].id, destination: model.videoDestination)
    let first = view.log.snapshot()
    let previous = view.log.generation
    view.log.remember("old reply", generation: previous)
    precondition(view.log.history == ["old reply"])
    try view.watch(roleID: roles[1].id, destination: model.videoDestination)
    view.log.remember("late previous role", generation: previous)
    precondition(view.log.history.isEmpty && view.log.roleID == "test")
    precondition((try? view.log.validate(first, owner: owner, reading: false)) == nil)
    precondition((view.log.snapshot()["player"] as! Row)["positionMs"] as? Int == 4500)
    let foreground = view.log.generation
    view.log.remember("foreground reply", generation: foreground)
    NotificationCenter.default.post(name: NSApplication.willResignActiveNotification, object: nil)
    view.log.remember("late background reply", generation: foreground)
    if !view.log.history.isEmpty || view.log.generation == foreground {
      failures.append("background retained history and generation")
    }
    NotificationCenter.default.post(name: NSApplication.didBecomeActiveNotification, object: nil)
    precondition(view.log.roleID == roles[1].id)
    let beforePause = view.log.generation
    view.log.remember("completed", generation: beforePause)
    try view.command(["op":"pause"])
    view.log.remember("stale pause", generation: beforePause)
    precondition(view.log.history == ["completed"])
    let beforeSeek = view.log.generation
    try view.command(["op":"seek", "positionMs": 500])
    view.log.remember("spoiler", generation: beforeSeek)
    precondition(view.log.history.isEmpty)
    view.log.remember("prior persona reply", generation: view.log.generation)
    let priorConsent = (generation: view.log.generation, persona: roles[1].instructions(firstTurn: false))
    roles[1] = MacRole(id: "test", name: "Test", description: "", persona: "new persona")
    precondition((try? view.watch(roleID: "test", destination: model.videoDestination, confirming: priorConsent)) == nil)
    // The first possible model request is at 6000 ms. Resuming must already
    // recheck the participant before any evidence becomes available.
    try view.command(["op": "play"])
    try await Task.sleep(nanoseconds: 350_000_000)
    try view.command(["op": "pause"])
    if view.log.roleID != nil || !view.log.history.isEmpty {
      failures.append("replacement persona inherited a previous watch")
    }
    if !failures.isEmpty { fatalError(failures.joined(separator: ", ")) }
    print("ordinary, inactive, stale role and malformed session isolation passed")
    roles.removeLast()
    precondition((try? view.watch(roleID: "test", destination: model.videoDestination)) == nil)
    precondition((try? view.watch(roleID: roles[0].id, destination: "changed")) == nil)
    try view.watch(roleID: roles[0].id, destination: model.videoDestination)
    let beforeDisable = authorizationChecks
    try view.watch(roleID: nil, destination: nil)
    precondition(authorizationChecks == beforeDisable, "disabling watch accessed model settings")
    try view.command(["op": "speed", "value": 4.0])
    try view.command(["op": "play"])
    try await wait("ended")
    precondition(authorizationChecks == beforeDisable, "ordinary playback accessed model settings")
    view.close()
    precondition(seen("closed"))
    print("AVPlayer ready, play, progress, pause, seek, switch at 4500ms, stale role rejection, speed, end and close passed")
  }

  @MainActor static func watchCancellationTest(_ video: URL) async throws {
    guard VideoPreparation.supported else { return }
    let roles = [MacRole.xiaopi, MacRole(id: "second", name: "Second", description: "", persona: "fixture")]
    let timeline = MediaTimeline(duration: 12000, notes: nil,
      trace: ["duration": 12000, "values": [Double](repeating: 0.3, count: 12)])
    weak var active: AppleMediaPlayer?
    var requests = 0
    let model = VideoEndpoint.cloud("fixture") {
      // Rig has already consumed the visible curve and scheduled model access.
      // Mutate playback before returning a failure. Never supply credentials.
      guard let view = active else { preconditionFailure("Missing watch") }
      requests += 1
      precondition(requests == 1 && view.log.roleID == roles[0].id)
      do {
        try view.command(["op": "pause"])
        try view.command(["op": "seek", "positionMs": 0])
        try view.watch(roleID: roles[1].id, destination: "fixture · PHub 云端")
      } catch { preconditionFailure("Cannot interrupt pending watch") }
      return nil
    }
    let view = AppleMediaPlayer(asset: AVURLAsset(url: video), owner: owner, key: key,
      notes: nil, timeline: timeline) { (roles, model) }
    active = view
    view.observePlayer()
    try view.watch(roleID: roles[0].id, destination: model.videoDestination)
    try view.command(["op": "play"])
    for _ in 0..<100 where requests == 0 { try await Task.sleep(nanoseconds: 50_000_000) }
    try await Task.sleep(nanoseconds: 350_000_000)
    let events = view.log.snapshot(after: 0)["events"] as! [Row]
    precondition(requests == 1 && view.log.roleID == roles[1].id && view.log.history.isEmpty)
    precondition(!events.contains { $0["error"] != nil })
    precondition(events.contains { $0["type"] as? String == "seeked" && $0["positionMs"] as? Int == 0 })
    view.close()
    print("real Rig worker interrupted at model access, stale failure discarded after pause, rewind and role switch")
  }

  @MainActor static func authorizedTests() async throws {
    let endpoint = VideoEndpoint.cloud("fixture-model") {
      preconditionFailure("Catalog and online control cannot request credentials")
    }
    precondition(endpoint.videoDestination == "fixture-model · PHub 云端")
    let route = MediaRoute.Focus()
    let item = UUID().uuidString
    var playing = false, current = true, position = 2250, jumps = 0
    var operations = [String]()
    let page = MediaRoute(current: { current }, video: { action, key, done in
      if action == "read" { return done(["authorizedSourceId": item]) }
      let values = action.components(separatedBy: ":")
      precondition(key == item && values.count == 5 && values[0] == "player")
      guard values[1] == owner else { return done(nil) }
      operations.append(values[2])
      switch values[2] {
      case "state": break
      case "play": playing = true
      case "pause": playing = false
      case "seek": position = Int(Double(values[3])!); jumps += 1
      default: preconditionFailure("Unexpected page command")
      }
      done(["type": playing ? "playing" : "paused", "durationMs": 8000, "positionMs": position, "jumps": jumps])
    }, permissions: { _, _ in preconditionFailure("Unexpected grant request") })
    let other = MediaRoute(current: { true }, video: { action, _, done in
      precondition(action == "read", "Cross-window command")
      done(["candidate":key, "authorizedSourceId": UUID().uuidString])
    }, permissions: { _, _ in preconditionFailure() })
    let host = AppleVideos()
    func call(_ args: Row, account: String = owner) async throws -> Row {
      try await withCheckedThrowingContinuation { reply in
        host.handle(args, owner: account, presenter: nil, authorize: {
          precondition(args["action"] as? String == "read", "Online player requested an AI endpoint")
          return ([], endpoint)
        }, pick: { _ in preconditionFailure() }, current: { true }, command: { action, key, done in
          MediaRoute.video([page, other], action, key, focus: route, reply: done)
        }) { reply.resume(with: $0.mapError { $0 as Error }) }
      }
    }
    func reject(_ args: Row, account: String = owner) async throws {
      do {
        _ = try await call(args, account: account)
        preconditionFailure("Invalid online command accepted")
      } catch is BusinessError {}
    }
    let snapshot = try await call(["action": "read"])
    precondition(snapshot["destination"] as? String == endpoint.videoDestination)
    precondition(snapshot["rigWatch"] as? Bool == VideoPreparation.supported)
    precondition(snapshot["prepSupported"] as? Bool == VideoPreparation.supported)
    print("PHub cloud model selection without credentials, preparation and watch supported=\(VideoPreparation.supported)")
    let id = snapshot["authorizedSourceId"] as! String
    precondition(id != key && id != item && snapshot["candidate"] as? String == key)
    let open: Row = ["action": "open", "authorizedSourceId": id]
    for extra: Row in [["id": key], ["roleId": "test"], ["destination": "cloud"], ["url": "https://example.invalid"]] {
      try await reject(open.merging(extra) { a, _ in a })
    }
    for invalid in [key, item, "https://example.invalid"] {
      try await reject(["action":"open", "authorizedSourceId":invalid])
    }
    try await reject(open, account: String(repeating: "b", count: 64))
    let bound = try await call(open)
    let first = bound["session"]!
    precondition(operations == ["state"] && !playing && (bound["player"] as! Row)["positionMs"] as? Int == 2250)
    try await reject(["action": "watch", "session":first, "roleId":"test", "destination":"cloud"])
    try await reject(["action": "command", "session":first, "op":"seek", "positionMs": 8001])
    try await reject(["action": "command", "session":first, "op":"volume", "value":true])
    let play: Row = ["action": "command", "session":first, "op":"play"]
    try await reject(play, account: "other")
    _ = try await call(play)
    precondition(playing)
    let seek = try await call(["action": "command", "session":first, "op":"seek", "positionMs":4200])
    try await reject(play)
    let update = try await call(["action":"events", "session":first, "after":0])
    precondition((update["events"] as! [Row]).contains { $0["type"] as? String == "seeked" })
    let count = operations.count
    let closed = try await call(["action":"close", "session":seek["session"]!])
    precondition((closed["player"] as! Row)["type"] as? String == "closed")
    precondition(operations.count == count && playing && position == 4200)
    // A slow earlier open must never replace a newer player when its page
    // callback arrives late. Both operations have the same owner and source.
    var delayed: ((Row?) -> Void)?
    var superseded = false
    host.handle(open, owner: owner, presenter: nil, authorize: { preconditionFailure() },
      pick: { _ in preconditionFailure() }, current: { true }, command: { _, _, reply in delayed = reply }) {
        if case .failure(let error) = $0 { superseded = error.code == "stale_session" }
      }
    let rebound = try await call(open)
    delayed?(["type": "playing", "positionMs": 4200, "durationMs": 8000, "jumps": 1])
    precondition(superseded, "late open replaced a newer session")
    print("delayed authorization cannot replace the current player")
    route.invalidate()
    let detached = try await call(["action":"events", "session":rebound["session"]!, "after":0])
    precondition((detached["player"] as! Row)["type"] as? String == "closed")
    try await reject(open)
    let newID = try await call(["action": "read"])["authorizedSourceId"] as! String
    precondition(id != newID)
    try await reject(open)
    current = false
    try await reject(["action": "open", "authorizedSourceId": newID])
    host.close()
    print("authorized bridge preserved position, rejected AI, URLs, cross-account/window and stale leases, detached without stopping")
  }

  static func rejectAnalysis(_ selection: [String], _ args: Row) async throws {
    do {
      _ = try await invoke("analyze", args.merging(["selected": selection]) { old, _ in old })
      preconditionFailure("invalid analysis accepted: \(args.keys.sorted())")
    } catch is BusinessError {}
  }

  // Create the same partial journal as a cancelled real worker, including
  // media identity, duration and a saved first sample.
  static func checkpoint(_ video: URL, digest: String, duration: Int64 = 12000) throws {
    let audio = video.deletingLastPathComponent().appendingPathComponent("audio.m4a")
    let sound = FileManager.default.fileExists(atPath: audio.path) ? audio : video
    guard let handle = phub_analysis_open(video.path, sound.path, "0" + digest, duration, 0)
    else { throw BusinessError("failed") }
    defer { phub_analysis_close(handle) }
    if digest == AppleVideos.brightnessID {
      precondition(phub_analysis_write(handle, 0, 0, 0.75, "") == 1)
    }
  }

  static func resumeTests(_ video: URL) async throws {
    let selected = [MediaTimeline.brightness]
    for invalid: Any in [NSNumber(value: 0), NSNumber(value: 1), "true", NSNull()] {
      try await rejectAnalysis(selected, ["restart": invalid])
    }
    let partial = URL(fileURLWithPath: video.path + ".analysis-partial")
    try await rejectAnalysis(selected, ["restart": false])
    precondition(!FileManager.default.fileExists(atPath: partial.path))
    try checkpoint(video, digest: String(repeating: "b", count: 64))
    try await rejectAnalysis(selected, ["restart": false])
    try checkpoint(video, digest: AppleVideos.brightnessID, duration: 11999)
    try await rejectAnalysis(selected, ["restart": false])
    try checkpoint(video, digest: AppleVideos.brightnessID)
    let before = try Data(contentsOf: partial)
    try await rejectAnalysis(selected, ["restart": false, "destination": "fixture"])
    try await rejectAnalysis(selected, ["restart": false, "asrDir": "fixture"])
    try await rejectAnalysis(selected, ["selectedDigests": [MediaTimeline.brightness: AppleVideos.brightnessID]])
    try await rejectAnalysis(selected, ["selectedDigests": NSNull()])
    try await rejectAnalysis(selected + [AppleVideos.brightnessID], [:])
    let unchanged = try Data(contentsOf: partial)
    precondition(before == unchanged)
    let started = try await invoke("analyze", ["selected": selected, "restart": false, "selectedDigests": [String:String]()])
    let token = started["jobId"] as! String
    precondition(token != key && token.utf8.count == 32 && token.allSatisfy { $0.isASCII && $0.isHexDigit })
    _ = try await finished()
    let result = try await invoke("preview", ["producer": MediaTimeline.brightness, "trackId": "brightness",
      "startMs": 0, "endMs": 12000, "limit": 2])
    precondition((result["entries"] as! [Row]).first?["value"] as? Double == 0.75)
    precondition(!FileManager.default.fileExists(atPath: partial.path))
    _ = try await invoke("removeTrack", ["producer": MediaTimeline.brightness])
    print("strict restart, missing, mismatched and valid local journal, digest scope and saved sample passed")
  }

  @MainActor static func fastProgress(_ request: Row) throws -> Row {
    var response: Result<Row, BusinessError>?
    var reads = 0
    videos.handle(["action": "read", "progressOnly": request], owner: owner, presenter: nil,
      authorize: { reads += 1; return nil }, pick: { _ in reads += 1 }, current: { true },
      command: { _, _, reply in reads += 1; reply(nil) }) { response = $0 }
    // No async library queue, no account/model settings, no live page query.
    precondition(reads == 0 && response != nil, "matched progress performed a full read")
    let value = try response!.get()
    precondition(value.count == 1)
    let progress = value["progress"] as! Row
    precondition(progress.count == 3 && progress["jobId"] as? String == request["jobId"] as? String &&
      progress["id"] as? String == key)
    return progress
  }

  static func expectSnapshot(_ request: Row, account: String = owner) async throws {
    let result = try await invoke("read", ["progressOnly": request], account: account)
    precondition(result["progress"] == nil && result["supportsAnalysisProgress"] as? Bool == true)
    let items = result["videos"] as! [Row]
    precondition(account == owner ? !items.isEmpty : items.isEmpty)
  }

  @MainActor static func ticketTests(reusing producer: String? = nil) async throws {
    guard VideoPreparation.supported else { return }
    let files = FileManager.default
    let dir = files.temporaryDirectory.appendingPathComponent("phub-asr-" + UUID().uuidString)
    try files.createDirectory(at: dir, withIntermediateDirectories: false)
    defer { try? files.removeItem(at: dir) }
    let endpoint = VideoEndpoint.cloud("fixture-analysis") { preconditionFailure("unexpected credential lookup") }
    var release: ((Row?) -> Void)?
    var authorized = true
    let args: Row = ["selected": [MediaTimeline.preparation, MediaTimeline.brightness],
                     "destination": endpoint.videoDestination, "asrDir": dir.path]
    func submit(_ request: Row, change: Bool = false) async throws -> Row {
      try await withCheckedThrowingContinuation { result in
        videos.handle(request.merging(["action": "analyze", "id": key]) { a, _ in a }, owner: owner,
          presenter: nil, authorize: { authorized ? ([], endpoint) : nil }, pick: { $0(nil) },
          current: { true }, command: { op, _, reply in
            if op == "prepStart" { release = reply; return }
            precondition(op == "read")
            if change { authorized = false }
            reply([:])
          }) { result.resume(with: $0.mapError { $0 as Error }) }
      }
    }
    do {
      _ = try await submit(args.merging(["restart": false]) { a, _ in a })
      preconditionFailure("AI resume accepted")
    } catch is BusinessError {}
    do {
      _ = try await submit(args, change: true)
      preconditionFailure("revoked destination accepted")
    } catch is BusinessError {}
    authorized = true
    var previous = key
    let trials = producer.map { [[MediaTimeline.preparation, $0]] }
      ?? [[MediaTimeline.preparation, MediaTimeline.brightness], [MediaTimeline.preparation]]
    for selection in trials {
      let response = try await submit(args.merging(["selected": selection, "reuseAudio": producer != nil]) { _, value in value })
      let token = response["jobId"] as! String
      precondition(token != key && token != previous)
      precondition((response["videos"] as! [Row])[0]["jobId"] as? String == token)
      for _ in 0..<100 where release == nil { try await Task.sleep(nanoseconds: 10_000_000) }
      precondition(release != nil)
      let request: Row = ["id": key, "jobId": token, "preparing": true]
      let read = try await invoke("read")
      let item = (read["videos"] as! [Row])[0]
      precondition(item["jobId"] as? String == token)
      let expected = (item["prep"] as! Row)["stage"] as! String
      // The worker is blocked in the test's prepStart callback. Temporarily
      // detach its isolated library so even a synchronous lookup cannot pass.
      let support = files.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
      let library = support.appendingPathComponent("PHub/Videos-v1/\(owner)")
      let detached = support.appendingPathComponent(UUID().uuidString)
      try files.moveItem(at: library, to: detached)
      do {
        defer { try! files.moveItem(at: detached, to: library) }
        precondition(!files.fileExists(atPath: library.path))
        let sample = try fastProgress(request)
        precondition(sample["stage"] as? String == expected)
      }
      var denied = false
      videos.handle(["action": "read", "progressOnly": request], owner: owner, presenter: nil,
        authorize: { preconditionFailure("inactive scope accessed a model") }, pick: { _ in },
        current: { false }, command: { _, _, _ in preconditionFailure("inactive scope read a page") }) {
          if case .failure = $0 { denied = true }
        }
      precondition(denied)
      print("in-memory progress succeeded without library; inactive scope denied")
      let start = ProcessInfo.processInfo.systemUptime
      var small = Row()
      for _ in 0..<200 {
        small = try fastProgress(request)
        precondition(small["stage"] as? String == expected && !expected.isEmpty && small["percent"] == nil)
      }
      let elapsed = 1000 * (ProcessInfo.processInfo.systemUptime - start)
      let compactBytes = try JSONSerialization.data(withJSONObject: ["progress": small]).count
      let fullBytes = try JSONSerialization.data(withJSONObject: read).count
      print(String(format: "200 synchronous stage reads, 0 model/page lookups, total %.2f ms, bytes %d vs %d", elapsed, compactBytes, fullBytes))
      for changes: Row in [["id": UUID().uuidString], ["jobId": previous], ["preparing": false],
                           ["preparing": NSNumber(value: 1)], ["preparing": NSNull()]] {
        try await expectSnapshot(request.merging(changes) { _, v in v })
      }
      try await expectSnapshot(request, account: String(repeating: "b", count: 64))
      for action in ["cancel", "cancelAnalysis", "cancelPrep"] {
        do {
          _ = try await invoke(action, ["jobId": previous])
          preconditionFailure("stale cancel accepted")
        } catch is BusinessError {}
      }
      do {
        _ = try await invoke("cancel", ["jobId": token], account: String(repeating: "b", count: 64))
        preconditionFailure("foreign cancellation accepted")
      } catch is BusinessError {}
      _ = try await invoke("cancel", ["jobId": token])
      try await expectSnapshot(request)
      release?(nil)
      release = nil
      _ = try await finished()
      try await expectSnapshot(request)
      previous = token
    }
    print("authorized combined job cancellation, stale token, owner, destination revocation and AI resume rejection passed")
  }

  #if PHUB_VIDEO_HOOKS
    static func reuseTests(_ video: URL, track: URL, temp: URL) async throws {
      let producer = "fixture.voice"
      let script = temp.appendingPathComponent("voice.js")
      try """
        // {"apiVersion":2,"id":"fixture.voice","name":"voice","version":"1","intervalMs":6000,"hook":"audio.ready","permissions":["video.audio.read"],"output":{"id":"readback","kind":"curve","name":"copy"}}
        export function createService(){return {methods:{analyze({audio}){return {value:audio.voice}}}}}
        """.write(to: script, atomically: true, encoding: .utf8)
      let catalog = try await invoke("import", file: script)
      let descriptor = (catalog["analysisExtensions"] as! [Row]).first { $0["id"] as? String == producer }!
      let digest = descriptor["digest"] as! String
      let args: Row = ["selected": [producer], "selectedDigests": [producer: digest], "reuseAudio": true]
      func read() throws -> Row { try JSONSerialization.jsonObject(with: Data(contentsOf: track)) as! Row }
      func write(_ row: Row) throws { try JSONSerialization.data(withJSONObject: row).write(to: track, options: .atomic) }
      func snapshot() async throws -> Row { (try await invoke("read")["videos"] as! [Row])[0] }
      var saved = try read()
      #if !TEST_VIDEO_AUDIO
        // No sound runtime in this build. Seed the same verified local
        // result as an earlier installation, without loading a model.
        precondition(catalog["audioModel"] == nil)
        precondition((catalog["videos"] as! [Row])[0]["audioReusable"] as? Bool != true)
        saved["audioCurves"] = [0.25, 0.5, 0.75].map { [Double](repeating: $0, count: 24) }
        saved["audioRevision"] = saved["mediaRevision"]
        try write(saved)
      #endif
      let initial = try await snapshot()
      precondition(initial["audioReusable"] as? Bool == true, "verified audio not reusable")
      precondition(initial["audioCurves"] == nil)
      let curves = saved["audioCurves"] as! [[Double]]
      let slot = saved["eventSlot"] as! Int
      let events = URL(fileURLWithPath: video.path + ".events-\(slot).jsonl")
      let eventStamp = MediaRevision.file(events)
      precondition(eventStamp != nil)
      try await rejectAnalysis([producer], [:])
      try await rejectAnalysis([producer], ["reuseAudio": false])
      try await rejectAnalysis([producer, MediaTimeline.audio], ["reuseAudio": true])
      try await rejectAnalysis([MediaTimeline.brightness], ["reuseAudio": true])
      for invalid: Any in [1, 0, "true", NSNull()] {
        try await rejectAnalysis([MediaTimeline.brightness], ["reuseAudio": invalid])
      }
      try await ticketTests(reusing: producer)
      let afterCancel = try read()
      precondition(afterCancel["audioCurves"] as? [[Double]] == curves && afterCancel["eventSlot"] as? Int == slot)
      var short = curves
      short[1].removeLast()
      var invalid = curves
      invalid[0][0] = 1.2
      var flags = curves.map { $0.map { $0 as Any } }
      flags[0][0] = true
      for changes: Row in [["audioCurves": NSNull()], ["audioCurves": Array(curves.prefix(2))],
                           ["audioCurves": short], ["audioCurves": invalid], ["audioCurves": flags],
                           ["mediaRevision": "stale"], ["duration": 12_001]] {
        try write(saved.merging(changes) { _, value in value })
        let row = try await snapshot()
        precondition(row["audioReusable"] as? Bool != true)
        let before = MediaRevision.file(track)
        try await rejectAnalysis([producer], args)
        precondition(MediaRevision.file(track) == before && MediaRevision.file(events) == eventStamp)
      }
      try write(saved)
      _ = try await invoke("analyze", args)
      _ = try await finished()
      let result = try await invoke("preview", ["producer": producer, "trackId": "readback",
        "startMs": 0, "endMs": 12_001, "limit": 2])
      let entries = result["entries"] as! [Row]
      precondition(entries.count == 2)
      for i in 0..<2 { precondition(abs((entries[i]["value"] as! Double) - curves[1][i * 12]) < 0.000001) }
      try checkpoint(video, digest: digest)
      let pending = try await snapshot()["analysisJournal"] as! Row
      precondition(pending["sound"] as? Bool == false && pending["reuseAudio"] == nil && pending["plugins"] as? [String] == [digest])
      let resume = args.merging(["restart": false]) { _, value in value }
      try write(saved.merging(["audioCurves": short]) { _, value in value })
      try await rejectAnalysis([producer], resume)
      try write(saved)
      _ = try await invoke("analyze", resume)
      let resumed = try await finished()
      precondition((resumed["videos"] as! [Row])[0]["analysisJournal"] == nil)
      let after = try read()
      precondition(after["audioCurves"] as? [[Double]] == curves && after["eventSlot"] as? Int == slot)
      precondition(MediaRevision.file(events) == eventStamp)
      _ = try await invoke("uninstall", ["id": digest])
      _ = try await invoke("removeTrack", ["producer": producer])
      print("audio-only QuickJS reused verified voice without replacing curves/events, malformed inputs rejected, resume passed")
    }
  #endif

  @MainActor static func previewTests(_ folder: URL) async throws {
    let files = FileManager.default
    let video = folder.appendingPathComponent("video.mp4")
    let notes = folder.appendingPathComponent("prep.json")
    let track = folder.appendingPathComponent(AppleVideos.brightnessID + ".track")
    let alias = String(repeating: "b", count: 64)
    let other = folder.deletingLastPathComponent().deletingLastPathComponent()
      .appendingPathComponent(alias).appendingPathComponent(key)
    try files.createDirectory(at: other, withIntermediateDirectories: true)
    defer { try? files.removeItem(at: other) }
    try files.copyItem(at: video, to: other.appendingPathComponent("video.mp4"))
    func write(_ name: String, at url: URL) throws {
      var saved = VideoNotes()
      saved.durationMs = 12_000
      saved.narration = [.init(start: 10, end: 3_000, text: name)]
      saved.dialogue = [.init(start: 10, end: 2_000, text: name)]
      try JSONEncoder().encode(saved).write(to: url, options: .atomic)
    }
    let args: Row = ["producer": MediaTimeline.preparation, "trackId": "dialogue",
                     "startMs": 2000, "endMs": 2001, "limit": 1]
    func expect(_ text: String, account: String = owner) async throws {
      let rows = try await invoke("preview", args, account: account)["entries"] as! [Row]
      precondition(rows.count == 1 && rows[0]["text"] as? String == text)
    }
    try write("first", at: notes)
    try await expect("first")
    let old = try files.attributesOfItem(atPath: notes.path)[.modificationDate]!
    try write("later", at: notes)
    try files.setAttributes([.modificationDate: old], ofItemAtPath: notes.path)
    try await expect("later")
    try write("other", at: other.appendingPathComponent("prep.json"))
    try await expect("other", account: alias)
    try await expect("later")
    let entry = args.merging(["startMs": 0, "endMs": 2000]) { _, value in value }
    let before = try await invoke("preview", entry)
    precondition((before["entries"] as! [Row]).isEmpty)
    for sample in [0.25, 0.75] {
      let content: Row = ["duration": 12_000, "values": [sample]]
      try JSONSerialization.data(withJSONObject: content).write(to: track, options: .atomic)
      let row = try await invoke("preview", ["producer": MediaTimeline.brightness, "trackId": "brightness",
        "startMs": 12_000, "endMs": 12_001, "limit": 1])
      precondition((row["entries"] as! [Row])[0]["value"] as? Double == sample)
    }
    let extensionID = String(repeating: "d", count: 64)
    let point: Row = ["id": extensionID, "producer": "fixture.paging", "name": "notes",
                      "output": ["id": "curve", "kind": "curve"], "values": [0.1, 0.2]]
    let content: Row = ["duration": 12_000, "values": [Double](), "extensions": [point]]
    try JSONSerialization.data(withJSONObject: content).write(to: track, options: .atomic)
    var request: Row = ["producer": "fixture.paging", "digest": extensionID, "trackId": "curve",
                        "startMs": 0, "endMs": 12_001, "limit": 1]
    let page = try await invoke("preview", request)
    precondition(page["nextOffset"] as? Int == 1)
    request["offset"] = page["nextOffset"]
    let last = try await invoke("preview", request)
    precondition(last["nextOffset"] == nil && (last["entries"] as! [Row])[0]["value"] as? Double == 0.2)
    let replacement = point.merging(["id": String(repeating: "e", count: 64)]) { _, v in v }
    let changed = content.merging(["extensions": [replacement]]) { _, v in v }
    try JSONSerialization.data(withJSONObject: changed).write(to: track, options: .atomic)
    do {
      _ = try await invoke("preview", request)
      preconditionFailure("page continued after extension replacement")
    } catch is BusinessError {}
    try files.removeItem(at: notes)
    try files.removeItem(at: track)
    let empty = try await invoke("listTracks")
    precondition((empty["tracks"] as! [Row]).isEmpty)
    try write("stale", at: notes)
    do {
      let _: Row = try await withCheckedThrowingContinuation { result in
        videos.handle(args.merging(["action": "preview", "id": key]) { a, _ in a }, owner: owner,
          presenter: nil, authorize: { preconditionFailure("preview accessed a model") }, pick: { _ in },
          current: { true }, command: { _, _, _ in preconditionFailure("preview accessed a page") }) {
            result.resume(with: $0.mapError { $0 as Error })
          }
        videos.close()
      }
      preconditionFailure("preview returned content after owner was closed")
    } catch is BusinessError {}
    try files.removeItem(at: notes)
    print("bounded preview, equal-size replacements, deletion, same key across owners and stale response rejected")
  }

  // A full day of synthetic timing data. The local fixture supplies a file
  // identity only. No media decoding, network access or model is required.
  static func benchmark(_ folder: URL) async throws {
    let duration = 86_400_000
    func cues(_ interval: Int, _ text: String) -> [VideoNotes.Cue] {
      stride(from: 0, to: duration, by: interval).map {
        .init(start: $0, end: $0 + interval, text: text)
      }
    }
    var notes = VideoNotes()
    notes.durationMs = duration
    notes.narration = cues(10_000, "visible scene")
    notes.dialogue = cues(2000, "completed line")
    notes.summaries = cues(60_000, "completed summary")
    let trace: Row = ["duration": duration, "values": [Double](repeating: 0.3, count: 8640),
      "audioCurves": [[Double]](repeating: [Double](repeating: 0.2, count: 4096), count: 3)]
    let data = try JSONEncoder().encode(notes)
    let curves = try JSONSerialization.data(withJSONObject: trace)
    try data.write(to: folder.appendingPathComponent("prep.json"))
    try curves.write(to: folder.appendingPathComponent(AppleVideos.brightnessID + ".track"))
    print("24h fixture notes=53280 brightness=8640 audio=12288 bytes=\(curves.count + data.count)")
    func now() -> Double { ProcessInfo.processInfo.systemUptime * 1000 }
    let start = now()
    let list = try await invoke("listTracks")
    let cold = now() - start
    precondition(list["durationMs"] as? Int == duration)
    let warm = now()
    for i in 0..<12 {
      let end = duration - i * 600_000
      let result = try await invoke("preview", ["producer": MediaTimeline.preparation, "trackId": "dialogue",
        "startMs": end - 128_000 + 1, "endMs": end + 1, "limit": 64])
      let rows = result["entries"] as! [Row]
      precondition(rows.count == 64 && rows.last?["availableAtMs"] as? Int == end)
    }
    print(String(format: "cold list ms=%.3f warm preview 12 total ms=%.3f", cold, now() - warm))
    let timeline = MediaTimeline(duration: duration, notes: notes, trace: trace)
    let begin = now()
    var count = 0
    for i in 0..<4000 {
      let ms = (i * 42_691) % duration
      let entries = timeline.recent(ms)
      let dialogue = notes.evidence(ms)["dialogue"]!
      precondition(entries.allSatisfy { ($0["availableAtMs"] as! Int) <= ms })
      precondition(dialogue.allSatisfy { ($0[1] as! Int) <= ms })
      count += entries.count + dialogue.count
    }
    print(String(format: "watch 4000 total ms=%.3f entries=%d", now() - begin, count))
    videos.close()
  }

  static func main() async throws {
    try sessionTests()
    try timelineTests()
    try pageTests()
    let files = FileManager.default
    let temp = URL(fileURLWithPath: CommandLine.arguments[1]).resolvingSymlinksInPath()
    let support = files.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].resolvingSymlinksInPath()
    precondition(support.path.hasPrefix(temp.path + "/"), "Requires an isolated CFFIXED_USER_HOME")
    let folder = support.appendingPathComponent("PHub/Videos-v1/\(owner)/\(key)")
    try files.createDirectory(at: folder, withIntermediateDirectories: true)
    let video = folder.appendingPathComponent("video.mp4")
    try files.copyItem(at: temp.appendingPathComponent("fixture.mp4"), to: video)
    if ProcessInfo.processInfo.environment["PHUB_TIMELINE_BENCH"] == "1" {
      try await benchmark(folder)
      return
    }
    try await previewTests(folder)
    let delayed = AVURLAsset(url: temp.appendingPathComponent("delayed.mp4"))
    let probe = AVAssetImageGenerator(asset: delayed)
    probe.maximumSize = CGSize(width:96,height:96)
    let frame = try AppleVideos.sample(probe, from: 0, until: 1000)
    precondition(frame.width <= 96 && frame.height <= 96)
    let background = folder.appendingPathComponent("background.json")
    try Data(#"{"video":{"title":"Fixture","description":"not on list"}}"#.utf8).write(to: background)
    let named = try await invoke("read")
    precondition(named["supportsAnalysisProgress"] as? Bool == true, "missing progress capability")
    try await expectSnapshot(["id": key, "jobId": UUID().uuidString, "preparing": false])
    precondition((named["videos"] as! [Row])[0]["title"] as? String == "Fixture")
    try Data(#"{"video":{"title":"https://private.invalid/"}}"#.utf8).write(to: background, options:.atomic)
    let hidden = try await invoke("read")
    precondition(((hidden["videos"] as! [Row])[0]["title"] as! String).hasPrefix("本地视频"))
    try files.removeItem(at: background)
    print("delayed first frame, visible title and unsafe title rejection passed")
    try await authorizedTests()
    try await playerTests(video)
    try await watchCancellationTest(video)
    #if TEST_VIDEO_AUDIO
      try files.copyItem(at: temp.appendingPathComponent("audio.m4a"), to: folder.appendingPathComponent("audio.m4a"))
    #endif
    try await resumeTests(video)
    try await ticketTests()
    let events = URL(fileURLWithPath: video.path + ".events-0.jsonl")
    try Data("[]".utf8).write(to: events)
    let oldID = String(repeating: "e", count: 64)
    let old: Row = ["name": "legacy", "id": oldID, "values": [0.1, 0.2], "labels": ["1": "retained"]]
    let track = folder.appendingPathComponent(AppleVideos.brightnessID + ".track")
    let legacy: Row = ["duration": 12000, "values": [Double](), "eventSlot": 0,
      "audioCurves": [[Double]](repeating: [Double](repeating: 0.25, count: 24), count: 3), "extensions": [old]]
    try JSONSerialization.data(withJSONObject: legacy).write(to: track)
    var notes = VideoNotes()
    notes.narration = [.init(start: 0, end: 8000, text: "legacy caption")]
    try JSONEncoder().encode(notes).write(to: folder.appendingPathComponent("prep.json"))
    let other = try await invoke("read", account: String(repeating: "b", count: 64))
    precondition((other["videos"] as! [Row]).isEmpty)
    do {
      _ = try await invoke("analyze", ["selected": [MediaTimeline.preparation]])
      preconditionFailure("Missing model consent accepted")
    } catch is BusinessError {}
    let running = try await invoke("analyze", ["selected": [MediaTimeline.brightness]])
    precondition(running["jobId"] as? String != key)
    let snapshot = try await finished()
    let row = (snapshot["videos"] as! [Row])[0]
    precondition(row["tracks"] as? Int == 8 && row["audioCurves"] == nil && row["extensionCurves"] == nil)
    let compact = try JSONSerialization.data(withJSONObject: row)
    precondition(compact.count < 2048 && files.fileExists(atPath: events.path))
    // Tiny media can finish while the host is assembling a snapshot. The first idle read
    // must already include the newly published curve, even if the caller stops polling.
    for _ in 0..<10 {
      let removed = try await invoke("removeTrack", ["producer": MediaTimeline.brightness])
      precondition((removed["videos"] as! [Row])[0]["tracks"] as? Int == 7)
      _ = try await invoke("analyze", ["selected": [MediaTimeline.brightness]])
      let idle = try await finished()
      precondition((idle["videos"] as! [Row])[0]["tracks"] as? Int == 8)
    }
    let listed = try await invoke("listTracks")
    let tracks = listed["tracks"] as! [Row]
    precondition(tracks.count == 8)
    func preview(_ producer: String, _ id: String, _ limit: Int = 64) async throws -> [Row] {
      let args: Row = ["producer": producer, "trackId": id, "startMs": 0, "endMs": 12001, "limit": limit]
      return try await invoke("preview", args)["entries"] as! [Row]
    }
    let samples = try await preview(MediaTimeline.brightness, "brightness")
    precondition(samples.count == 2 && samples[1]["availableAtMs"] as? Int == 12000)
    precondition(samples.allSatisfy { ($0["value"] as! Double) < 0.1 })
    let labels = try await preview(oldID, oldID)
    precondition(labels[1]["label"] as? String == "retained")
    do {
      _ = try await preview(oldID, oldID, 65)
      preconditionFailure("Invalid preview limit accepted")
    } catch is BusinessError {}
    print("12s AVAsset decoded, retained legacy labels and audio, compact row bytes=\(compact.count)")
    #if PHUB_VIDEO_HOOKS
      let script = temp.appendingPathComponent("event.js")
      try """
        // {"apiVersion":2,"id":"fixture.event","name":"event","version":"1","intervalMs":6000,"hook":"tracks.analyze","permissions":["video.tracks.read"],"inputs":["scene.description"],"output":{"id":"key","kind":"event","name":"key"}}
        export function createService(){return {methods:{analyze({tracks,endMs}){return tracks.length && tracks[0].endMs===endMs?{text:tracks[0].text}:{}}}}}
        """.write(to: script, atomically: true, encoding: .utf8)
      let catalog = try await invoke("import", file: script)
      let ext = (catalog["analysisExtensions"] as! [Row]).first { $0["id"] as? String == "fixture.event" }!
      let digest = ext["digest"] as! String
      let binding = ["fixture.event": digest]
      for invalid: Any in [[String:String](), ["fixture.event": oldID], ["other": digest],
                           ["fixture.event": digest, "other": oldID], ["fixture.event": 1], [digest]] {
        try await rejectAnalysis(["fixture.event"], ["selectedDigests": invalid])
      }
      try await rejectAnalysis(["fixture.event", digest], ["selectedDigests": binding])
      try checkpoint(video, digest: digest)
      let upgrade = temp.appendingPathComponent("event-next.js")
      try (String(contentsOf: script, encoding: .utf8) + "\n// updated").write(to: upgrade, atomically: true, encoding: .utf8)
      let updated = try await invoke("import", file: upgrade)
      let replacement = (updated["analysisExtensions"] as! [Row]).first { $0["id"] as? String == "fixture.event" }!
      precondition(replacement["digest"] as? String != digest)
      try await rejectAnalysis(["fixture.event"], ["selectedDigests": binding])
      try await rejectAnalysis(["fixture.event"], ["restart": false])
      _ = try await invoke("import", file: script)
      let prep = folder.appendingPathComponent("prep.json")
      try files.removeItem(at: prep)
      try await rejectAnalysis(["fixture.event"], ["selectedDigests": binding, "restart": false])
      try JSONEncoder().encode(notes).write(to: prep)
      print("changed extension under same producer, stale consent digest and missing local inputs rejected")
      _ = try await invoke("analyze", ["selected": ["fixture.event"], "selectedDigests": binding])
      _ = try await finished()
      try checkpoint(video, digest: digest)
      _ = try await invoke("analyze", ["selected": ["fixture.event"], "restart": false])
      _ = try await finished()
      let annotated = try await preview("fixture.event", "key")
      precondition(annotated.count == 1 && annotated[0]["text"] as? String == "legacy caption")
      precondition(annotated[0]["availableAtMs"] as? Int == 6000)
      let resultTracks = try await invoke("listTracks")["tracks"] as! [Row]
      let source = resultTracks.first { $0["id"] as? String == "key" }!["source"] as! [String: String]
      precondition(source == annotated[0]["source"] as! [String: String])
      precondition(source["digest"] == ext["digest"] as? String && source["extension"] == "fixture.event")
      _ = try await invoke("uninstall", ["id": ext["digest"]!])
      _ = try await invoke("removeTrack", ["producer": "fixture.event"])
      print("v2 QuickJS install, scoped track input, annotation, uninstall and remove passed")
    #endif
    #if TEST_VIDEO_AUDIO
      let submitted = try await invoke("analyze", ["selected": [MediaTimeline.audio]])
      let progressRequest: Row = ["id": key, "jobId": submitted["jobId"]!, "preparing": false]
      let update = try fastProgress(progressRequest)
      precondition((0...99).contains(update["percent"] as! Int) && update["stage"] == nil)
      try await expectSnapshot(progressRequest.merging(["preparing": true]) { _, value in value })
      let sound = try await finished()
      try await expectSnapshot(progressRequest)
      print("live audio percent read and full snapshots on phase mismatch or completion passed")
      let soundRow = (sound["videos"] as! [Row])[0]
      precondition(soundRow["error"] == nil && soundRow["sound"] as? Bool == true)
      let voice = try await preview(MediaTimeline.audio, "voice")
      let activity = try await preview(MediaTimeline.audio, "activity")
      let whisper = try await preview(MediaTimeline.audio, "whisper")
      let maxVoice = voice.compactMap { $0["value"] as? Double }.max() ?? 0
      precondition(maxVoice > 0 && activity.count == 24 && whisper.count == 24)
      precondition((voice[0]["availableAtMs"] as! Int) >= 2000)
      let activeSlot = URL(fileURLWithPath: video.path + ".events-1.jsonl")
      precondition(files.fileExists(atPath: activeSlot.path))
      _ = try await invoke("analyze", ["selected": [MediaTimeline.brightness]])
      _ = try await finished()
      precondition(files.fileExists(atPath: activeSlot.path))
      print("Sherpa Zipformer voice max=\(maxVoice) activity=\(activity.count) voice=\(voice.count) whisper=\(whisper.count), event slot retained")
    #endif
    #if PHUB_VIDEO_HOOKS
      try await reuseTests(video, track: track, temp: temp)
    #endif
    for producer in [MediaTimeline.audio, MediaTimeline.brightness, MediaTimeline.preparation] {
      _ = try await invoke("removeTrack", ["producer": producer])
    }
    let remaining = try await invoke("listTracks")
    precondition((remaining["tracks"] as! [Row]).count == 1 && !files.fileExists(atPath: events.path))
    let before = try MediaRevision.key(video, nil)
    try checkpoint(video, digest: AppleVideos.brightnessID)
    try Data(contentsOf: video).write(to: video, options: .atomic)
    try await rejectAnalysis([MediaTimeline.brightness], ["restart": false])
    let after = try MediaRevision.key(video, nil)
    precondition(before != after)
    let changed = try await invoke("read")
    precondition((changed["videos"] as! [Row])[0]["tracks"] as? Int == 0)
    videos.close()
    print("single producer deletion, media replacement, owner isolation and consent checks passed")
  }
}
