import AVFoundation
import Foundation
import ImageIO

#if os(macOS)
  import AppKit
#else
  import UIKit
#endif
#if canImport(PHubSpeech)
  import PHubSpeech
#endif

struct VideoNotes: Codable {
  struct Cue: Codable {
    let start, end: Int
    let text: String
  }
  var title: String?
  var narration = [Cue]()
  var dialogue = [Cue]()
  var seconds = 0
  var tokens: Int? = 0

  static func read(_ path: URL) throws -> VideoNotes {
    let attrs = try FileManager.default.attributesOfItem(atPath: path.path)
    guard attrs[.type] as? FileAttributeType == .typeRegular, let n = attrs[.size] as? Int,
      n < 16 * 1024 * 1024
    else { throw BusinessError("invalid") }
    let notes = try JSONDecoder().decode(Self.self, from: Data(contentsOf: path))
    try notes.validate()
    return notes
  }

  func validate() throws {
    let notes = self
    guard !notes.narration.isEmpty else { throw BusinessError("invalid") }
    for list in [notes.narration, notes.dialogue] {
      var previous = 0
      for cue in list {
        guard previous <= cue.start, cue.start < cue.end, cue.end <= 86_400_000,
          !cue.text.isEmpty, cue.text.utf8.count <= 8192
        else { throw BusinessError("invalid") }
        previous = cue.end
      }
    }
  }

  var summary: [String: Any] {
    var value: [String: Any] = [
      "ready": true, "lines": narration.count, "dialogue": dialogue.count,
      "seconds": seconds,
      "preview": narration.prefix(3).map { ["ms": $0.start, "text": $0.text] as [String: Any] },
    ]
    value["tokens"] = tokens
    return value
  }

  func evidence(_ ms: Int) -> [String: [[Any]]] {
    func recent(_ list: [Cue]) -> [[Any]] {
      var lo = 0
      var hi = list.count
      while lo < hi {
        let i = (lo + hi) / 2
        if list[i].start <= ms { lo = i + 1 } else { hi = i }
      }
      return list[..<lo].suffix(8).filter { $0.end > ms - 8000 }
        .map { [$0.start, $0.end, String($0.text.prefix(160))] }
    }
    return ["dialogue": recent(dialogue), "narration": recent(narration)]
  }
}

class RigJob: NSObject, URLSessionDataDelegate, @unchecked Sendable {
  typealias Row = [String: Any]
  fileprivate let lock = NSLock()
  fileprivate var stopped = false
  fileprivate var stage: String? = "检查视频"
  fileprivate var failure: String?
  fileprivate var task: URLSessionDataTask?
  func cancel() {
    lock.lock()
    guard stage != nil else {
      lock.unlock()
      return
    }
    stopped = true
    let pending = task
    lock.unlock()
    pending?.cancel()
  }
  fileprivate func check(_ message: String? = nil) throws {
    lock.lock()
    defer { lock.unlock() }
    guard !stopped else { throw BusinessError("cancelled") }
    if let message { stage = message }
  }

  fileprivate let done = DispatchSemaphore(value: 0)
  fileprivate var responseLimit: Int { 512 * 1024 }
  fileprivate var response = Data()
  fileprivate var accepted = false
  func urlSession(
    _ session: URLSession, task: URLSessionTask,
    willPerformHTTPRedirection response: HTTPURLResponse,
    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
  ) { completionHandler(nil) }
  func urlSession(
    _ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
  ) {
    accepted = (response as? HTTPURLResponse)?.statusCode == 200
    completionHandler(accepted ? .allow : .cancel)
  }
  func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
    if response.count + data.count > responseLimit {
      accepted = false
      dataTask.cancel()
    } else {
      response.append(data)
    }
  }
  func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?)
  {
    if error != nil { accepted = false }
    done.signal()
  }
  func perform(_ api: URLRequest, timeout: TimeInterval) throws -> Data {
    let config = HostProxy.configuration()
    config.httpShouldSetCookies = false
    config.urlCredentialStorage = nil
    config.urlCache = nil
    config.timeoutIntervalForResource = timeout
    let session = URLSession(configuration: config, delegate: self, delegateQueue: nil)
    defer { session.invalidateAndCancel() }
    accepted = false
    response = Data()
    let call = session.dataTask(with: api)
    lock.lock()
    if stopped {
      lock.unlock()
      throw BusinessError("cancelled")
    }
    task = call
    call.resume()
    lock.unlock()
    done.wait()
    lock.lock()
    task = nil
    lock.unlock()
    try check()
    guard accepted, !response.isEmpty else { throw BusinessError("failed") }
    return response
  }
  func exchange(_ request: Row) throws -> Data { throw BusinessError("invalid") }
  fileprivate func rig(_ input: Data) throws -> Row {
    var buffer = [UInt8](repeating: 0, count: 512 * 1024)
    let callback: BundledRig.Exchange = { opaque, bytes, length, out, cap in
      guard let opaque, let bytes, let out else { return -1 }
      let job = Unmanaged<RigJob>.fromOpaque(opaque).takeUnretainedValue()
      guard
        let request = try? JSONSerialization.jsonObject(
          with: Data(bytes: bytes, count: length)) as? Row,
        let answer = try? job.exchange(request), answer.count <= cap
      else { return -1 }
      answer.copyBytes(to: out, count: answer.count)
      return answer.count
    }
    let n = input.withUnsafeBytes { raw -> Int in
      let bytes = raw.bindMemory(to: UInt8.self).baseAddress
      let context = Unmanaged.passUnretained(self).toOpaque()
      if let run = BundledRig.run {
        return run(bytes, raw.count, context, callback, &buffer, 512 * 1024)
      }
      #if canImport(PHubSpeech)
        return phub_video_chunk(bytes, raw.count, context, callback, &buffer, 512 * 1024)
      #else
        return -1
      #endif
    }
    guard n > 0, n <= buffer.count,
      let value = try JSONSerialization.jsonObject(with: Data(buffer.prefix(n))) as? Row
    else { throw BusinessError("invalid") }
    return value
  }
}

// A search has its own transport. The model key and media never enter it.
final class RigSearch: RigJob, @unchecked Sendable {
  fileprivate override var responseLimit: Int { 256 * 1024 }
  private let key: String
  init(_ owner: String) { key = "rig-search." + owner; super.init() }
  private var values: Row { UserDefaults.standard.dictionary(forKey: key) ?? [:] }
  private static func endpoint(_ address: String) -> URL? {
    guard address.utf8.count <= 512, var parts = URLComponents(string: address),
      parts.scheme?.lowercased() == "https", parts.host?.isEmpty == false,
      parts.user == nil, parts.password == nil, parts.query == nil, parts.fragment == nil
    else { return nil }
    while parts.path.last == "/" { parts.path.removeLast() }
    if !parts.path.hasSuffix("/search") { parts.path += "/search" }
    return parts.url
  }
  private struct Grant: Equatable {
    let url: URL
    let revision: String
  }
  private var endpoint: Grant? {
    let prefs = values
    guard prefs["enabled"] as? Bool == true, let address = prefs["address"] as? String else { return nil }
    guard let url = Self.endpoint(address) else { return nil }
    return Grant(url: url, revision: prefs["revision"] as? String ?? "")
  }
  func settings(_ args: Row, model: () throws -> Row) throws -> Row {
    var result = try model()
    if args["action"] as? String == "search" {
      guard let address = args["searchAddress"] as? String, let enabled = args["searchEnabled"] as? Bool
      else { throw BusinessError("invalid") }
      if (!enabled && address.isEmpty) || Self.endpoint(address) != nil {
        UserDefaults.standard.set(["address": address, "enabled": enabled, "revision": UUID().uuidString] as Row, forKey: key)
      } else {
        result["error"] = "请填写 SearXNG 的 HTTPS 地址，不含凭据、查询参数或片段"
      }
    }
    result["searchAvailable"] = BundledRig.run != nil || VideoPreparation.supported
    result["searchAddress"] = values["address"] as? String ?? ""
    result["searchEnabled"] = endpoint != nil
    return result
  }
  private var previous: (Grant, String, String, String)?
  private let lookupLock = NSLock()
  private var target: Grant?
  func lookup(_ kind: String, _ text: String) -> String {
    lookupLock.lock()
    defer { lookupLock.unlock() }
    guard !text.isEmpty, let url = endpoint, (try? check()) != nil else { return "" }
    if kind != "chat", let previous, previous.0 == url, previous.1 == kind, previous.2 == text { return previous.3 }
    target = url
    defer { target = nil }
    let input: Row = ["mode": "search", "kind": kind, "text": text, "enabled": true]
    guard let payload = try? JSONSerialization.data(withJSONObject: input),
      let result = try? rig(payload), let context = result["context"] as? String,
      endpoint == url else { return "" }
    if kind != "chat" { previous = (url, kind, text, context) }
    return context
  }

  override func exchange(_ request: Row) throws -> Data {
    guard let target, target == endpoint, request["op"] as? String == "web_search",
      let query = request["query"] as? String,
      var parts = URLComponents(url: target.url, resolvingAgainstBaseURL: false)
    else { throw BusinessError("invalid") }
    parts.queryItems = [URLQueryItem(name: "q", value: query), URLQueryItem(name: "format", value: "json")]
    parts.percentEncodedQuery = parts.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
    guard let url = parts.url else { throw BusinessError("invalid") }
    var call = URLRequest(url: url)
    call.setValue("application/json", forHTTPHeaderField: "Accept")
    return try perform(call, timeout: 3)
  }

  static func game(_ owner: String, id: String, then: @escaping (String) -> Void) {
    let search = RigSearch(owner)
    guard let app = ReviewedApp.lookup(id), app.role == .table || app.role == .companion else { return }
    let title = app.title
    guard let target = search.endpoint else { return then("") }
    DispatchQueue.global(qos: .utility).async {
      let data = search.lookup("game", title)
      DispatchQueue.main.async { if search.endpoint == target { then(data) } }
    }
  }

  func chat(_ text: String, then: @escaping (String) -> Void) {
    guard let target = endpoint else { return then(text) }
    DispatchQueue.global(qos: .userInitiated).async {
      let data = self.lookup("chat", text)
      let prompt = data + "\n" + text
      DispatchQueue.main.async {
        then(data.isEmpty || prompt.unicodeScalars.count > 2000 || self.endpoint != target ? text : prompt)
      }
    }
  }
}


// Owned by the current account and cancelled on loss of foreground. Only
// the worker touches the media, ASR callbacks and model response buffers.
final class VideoPreparation: RigJob, @unchecked Sendable {
  private let search: RigSearch?
  let key: String
  private var endpoint: HostCustomModel?
  private var observation: NSObjectProtocol?
  static var supported: Bool {
    #if canImport(PHubSpeech)
      return phub_video_prep_enabled() == 1
    #else
      return false
    #endif
  }
  static var cached: Bool {
    #if canImport(PHubSpeech)
      return phub_voice_state(VoiceModels.root.path, "VIDEO_ASR").installed != 0
    #else
      return false
    #endif
  }
  init(_ key: String, endpoint: HostCustomModel, search: RigSearch? = nil) {
    self.search = search
    self.key = key
    self.endpoint = endpoint
    super.init()
    #if os(macOS)
      let notice = NSApplication.willResignActiveNotification
    #else
      let notice = UIApplication.willResignActiveNotification
    #endif
    observation = NotificationCenter.default.addObserver(forName: notice, object: nil, queue: .main)
    { [weak self] _ in self?.cancel() }
  }
  deinit { if let observation { NotificationCenter.default.removeObserver(observation) } }
  var active: Bool {
    lock.lock()
    defer { lock.unlock() }
    return stage != nil
  }
  func state(for id: String) -> Row {
    lock.lock()
    defer { lock.unlock() }
    if id != key { return ["occupied": stage != nil] }
    if let stage { return ["stage": stage] }
    if let failure { return ["error": failure] }
    return [:]
  }
  #if canImport(PHubSpeech)
    private var offset = 0, duration = 0
    // Page tools are optional. Offline clips and closed pages retain the
    // small, sanitized download snapshot. Never wait on the UI queue.
    private final class TrackResponse: @unchecked Sendable {
      let ready = DispatchSemaphore(value: 0)
      var value: Row?
    }
    private var tracks = [String: [Row]]()
    private func readTracks(_ command: @escaping AppleVideos.Command) throws {
      let deadline = ProcessInfo.processInfo.systemUptime + 45
      var operation = "prepStart"
      var pages = 0, remaining = 20000
      while pages < 512 && remaining > 0 && ProcessInfo.processInfo.systemUptime < deadline {
        try check("读取字幕和弹幕")
        let response = TrackResponse()
        let action = operation
        DispatchQueue.main.async { [weak self] in
          guard let self, (try? self.check()) != nil else { return }
          command(action, self.key) { row in
            response.value = row
            response.ready.signal()
          }
        }
        guard response.ready.wait(timeout: .now() + 3) == .success, let page = response.value else { return }
        operation = "prepNext"
        if page["pending"] as? Bool == true {
          Thread.sleep(forTimeInterval: 0.1)
          continue
        }
        guard let kind = page["kind"] as? String, ["subtitles", "danmaku"].contains(kind),
              let rows = page["rows"] as? [Row], rows.count <= 256 else { return }
        let chunk = rows.prefix(remaining).compactMap { MediaMetadata.cue($0, timed: true) }
        tracks[kind, default: []].append(contentsOf: chunk)
        remaining -= min(rows.count, remaining)
        pages += 1
        if page["more"] as? Bool != true { return }
      }
    }

    private func chunkMetadata() -> Row {
      var meta = background
      for (kind, rows) in tracks where !rows.isEmpty {
        let current = rows.lazy.filter { [self] row in
          guard let from = row["from"] as? Double else { return false }
          return from * 1000 >= Double(offset) && from * 1000 < Double(offset + duration)
        }
        meta[kind] = Array(current.prefix(12))
      }
      return meta
    }
    private var background = Row()
    private var lines = [[Any]]()
    private var pictures = [String]()
    private var generator: AVAssetImageGenerator?
    private var progress = ""
    private func complete(_ request: Row) throws -> Data {
      guard var body = request["body"] as? Row, var messages = body["messages"] as? [Row],
        let labels = request["labels"] as? [String], labels.count == pictures.count
      else { throw BusinessError("invalid") }
      try check(progress + (labels.isEmpty ? " · 选择关键帧" : " · 生成解说"))
      if !labels.isEmpty {
        var content = [Row]()
        for (label, jpg) in zip(labels, pictures) {
          content.append(["type": "text", "text": label])
          content.append([
            "type": "image_url", "image_url": ["url": "data:image/jpeg;base64," + jpg],
          ])
        }
        messages.append(["role": "user", "content": content])
        body["messages"] = messages
        pictures.removeAll()
      }
      guard let endpoint else { throw BusinessError("cancelled") }
      let api = try endpoint.videoRequest(body)
      return try perform(api, timeout: 200)
    }
    override func exchange(_ request: Row) throws -> Data {
      try check()
      if request["op"] as? String == "model", let body = request["body"] as? Row,
        let messages = body["messages"] as? [Row] {
        return try complete(["body": ["messages": messages, "stream": false] as Row, "labels": [String]()])
      }
      if request["op"] as? String == "videoModel" { return try complete(request) }
      guard request["op"] as? String == "videoFrames", let picks = request["picks"] as? [[Int]],
        (1...18).contains(picks.count), let generator, pictures.isEmpty
      else { throw BusinessError("invalid") }
      try check(progress + " · 提取关键帧")
      var times = [Int]()
      for pick in picks {
        try check()
        guard pick.count == 2, (0..<duration).contains(pick[0]), [448, 832].contains(pick[1]) else {
          throw BusinessError("invalid")
        }
        let width = CGFloat(pick[1])
        generator.maximumSize = CGSize(width: width, height: width * 2)
        var actual = CMTime.zero
        let image = try generator.copyCGImage(
          at: CMTime(value: Int64(offset + pick[0]), timescale: 1000), actualTime: &actual)
        guard actual.seconds.isFinite, abs(actual.seconds) <= 86401 else {
          throw BusinessError("invalid")
        }
        let ms = Int((actual.seconds * 1000).rounded()) - offset
        guard (0..<duration).contains(ms), ms > (times.last ?? -1) else { continue }
        let bytes = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(bytes, "public.jpeg" as CFString, 1, nil)
        else { throw BusinessError("failed") }
        CGImageDestinationAddImage(
          dest, image, [kCGImageDestinationLossyCompressionQuality: 0.85] as CFDictionary)
        guard CGImageDestinationFinalize(dest), bytes.length < 2 * 1024 * 1024 else {
          throw BusinessError("failed")
        }
        pictures.append((bytes as Data).base64EncodedString())
        times.append(ms)
      }
      return try JSONSerialization.data(withJSONObject: ["times": times])
    }

    private var range: CMTimeRange {
      CMTimeRange(
        start: CMTime(value: Int64(offset), timescale: 1000),
        duration: CMTime(value: Int64(duration), timescale: 1000))
    }

    private func scan(_ asset: AVAsset, asr: UnsafeMutableRawPointer?, audio: Bool) throws -> [Int]
    {
      guard let track = asset.tracks(withMediaType: audio ? .audio : .video).first else {
        if audio { return [] }
        throw BusinessError("no_video")
      }
      let reader = try AVAssetReader(asset: asset)
      reader.timeRange = range
      let settings: [String: Any] =
        audio
        ? [
          AVFormatIDKey: kAudioFormatLinearPCM, AVSampleRateKey: 16000, AVNumberOfChannelsKey: 1,
          AVLinearPCMBitDepthKey: 16, AVLinearPCMIsFloatKey: false,
          AVLinearPCMIsBigEndianKey: false, AVLinearPCMIsNonInterleaved: false,
        ]
        : [
          kCVPixelBufferPixelFormatTypeKey as String:
            kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        ]
      let output = AVAssetReaderTrackOutput(track: track, outputSettings: settings)
      output.alwaysCopiesSampleData = false
      guard reader.canAdd(output) else { throw BusinessError("failed") }
      reader.add(output)
      guard reader.startReading() else { throw BusinessError("failed") }
      defer { reader.cancelReading() }
      var pcm = [Int16](repeating: 0, count: audio ? duration * 16 : 0)
      var cuts = [0]
      var previous = [Int]()
      var count = 0
      while let sample = output.copyNextSampleBuffer() {
        try check()
        let seconds = CMSampleBufferGetPresentationTimeStamp(sample).seconds
        guard seconds.isFinite, abs(seconds) <= 86401 else { throw BusinessError("invalid") }
        let ms = Int((seconds * 1000).rounded()) - offset
        if audio {
          guard let bytes = CMSampleBufferGetDataBuffer(sample) else {
            throw BusinessError("failed")
          }
          let dest = max(0, ms * 32)
          let src = max(0, -ms * 32)
          let length = min(CMBlockBufferGetDataLength(bytes) - src, pcm.count * 2 - dest)
          if length <= 0 { continue }
          let status = pcm.withUnsafeMutableBytes { raw in
            CMBlockBufferCopyDataBytes(
              bytes, atOffset: src, dataLength: length,
              destination: raw.baseAddress!.advanced(by: dest))
          }
          guard status == noErr else { throw BusinessError("failed") }
        } else if (0..<duration).contains(ms) {
          count += 1
          guard count <= 8000, let pixel = CMSampleBufferGetImageBuffer(sample),
            CVPixelBufferLockBaseAddress(pixel, .readOnly) == kCVReturnSuccess
          else { throw BusinessError("failed") }
          defer { CVPixelBufferUnlockBaseAddress(pixel, .readOnly) }
          let w = CVPixelBufferGetWidthOfPlane(pixel, 0)
          let h = CVPixelBufferGetHeightOfPlane(pixel, 0)
          let pitch = CVPixelBufferGetBytesPerRowOfPlane(pixel, 0)
          guard w > 0, h > 0,
            let base = CVPixelBufferGetBaseAddressOfPlane(pixel, 0)?.assumingMemoryBound(
              to: UInt8.self)
          else { throw BusinessError("failed") }
          var values = [Int]()
          values.reserveCapacity(800)
          var difference = 0
          for j in 0..<20 {
            let row = (2 * j + 1) * h / 40 * pitch
            for i in 0..<40 {
              let y = Int(base[row + (2 * i + 1) * w / 80])
              if !previous.isEmpty { difference += abs(y - previous[values.count]) }
              values.append(y)
            }
          }
          if ms - (cuts.last ?? 0) >= 300 && difference / 800 >= 34 { cuts.append(ms) }
          previous = values
        }
      }
      guard reader.status == .completed else { throw BusinessError("failed") }
      if audio {
        guard
          phub_transcript_read(
            asr, pcm, Int32(pcm.count),
            { opaque, start, end, text in
              guard let opaque else { return 0 }
              let job = Unmanaged<VideoPreparation>.fromOpaque(opaque).takeUnretainedValue()
              do { try job.check() } catch { return 0 }
              if let text,
                let line = String(validatingUTF8: text)?.trimmingCharacters(
                  in: .whitespacesAndNewlines),
                line.rangeOfCharacter(from: .alphanumerics) != nil
              {
                job.lines.append([Int(start), Int(end), line])
              }
              return 1
            }, Unmanaged.passUnretained(self).toOpaque()) == 1
        else { throw BusinessError("failed") }
      } else if count == 0 {
        throw BusinessError("failed")
      }
      return cuts
    }

    func watch(_ evidence: [String: [[Any]]], at ms: Int, title: String, history: [String], persona: String) throws -> String {
      let title = MediaMetadata.text(title) ?? ""
      let input = try JSONSerialization.data(withJSONObject: [
        "mode": "watch", "kind": "auto", "persona": persona,
        "webContext": search?.lookup("video", title) ?? "",
        "state": ["positionMs": ms, "title": String(title.prefix(160))] as Row, "evidence": evidence, "history": history.joined(separator: "\n"),
      ] as Row)
      let result = try rig(input)
      try check()
      guard let text = result["text"] as? String, let bullet = result["bullet"] as? Bool else {
        throw BusinessError("failed")
      }
      return bullet ? String(text.prefix(100)) : ""
    }

    private func chunk(_ shots: [Int], previous: String, notes: inout VideoNotes) throws -> String {
      let input = try JSONSerialization.data(
        withJSONObject: [
          "mode": "videoPreparation", "duration": duration,
          "webContext": search?.lookup("video", notes.title ?? "") ?? "", "offsetMs": offset, "meta": chunkMetadata(),
          "shots": shots, "dialogue": lines, "previous": previous,
        ] as Row)
      let value = try rig(input)
      guard
        let summary = value["summary"] as? String, let cues = value["narration"] as? [[Any]],
        let usage = value["usage"] as? [Row], usage.count == 2
      else { throw BusinessError("invalid") }
      func timed(_ row: [Any]) throws -> VideoNotes.Cue {
        guard row.count == 3, let start = row[0] as? Int, let end = row[1] as? Int,
          let text = row[2] as? String,
          start >= 0, end > start, end <= duration
        else { throw BusinessError("invalid") }
        return .init(start: start + offset, end: end + offset, text: text)
      }
      notes.narration += try cues.map(timed)
      notes.dialogue += try lines.map(timed)
      for row in usage {
        if let count = row["tokens"] as? Int, (0...100_000_000).contains(count) {
          notes.tokens? += count
        } else {
          notes.tokens = nil
        }
      }
      return summary
    }
  #endif

  func run(video: URL, audio: URL?, output: URL, command: @escaping AppleVideos.Command) {
    var error = "请检查视频文件与时长"
    defer {
      lock.lock()
      endpoint = nil
      failure = stopped ? "备课已停止" : error.isEmpty ? nil : error
      stage = nil
      lock.unlock()
    }
    #if canImport(PHubSpeech)
      defer {
        tracks.removeAll()
        generator = nil
        pictures.removeAll()
        lines.removeAll()
        response = Data()
      }
      do {
        let start = Date()
        let options = [
          AVURLAssetReferenceRestrictionsKey: AVAssetReferenceRestrictions.forbidAll.rawValue
        ]
        let source = AVURLAsset(url: video, options: options)
        let sound = audio.map { AVURLAsset(url: $0, options: options) } ?? source
        let length = source.duration.seconds
        guard length.isFinite, (10...86400).contains(length) else { return }
        let total = Int(length * 1000)
        let count = (total + 89999) / 90000
        error = "语音模型下载或校验失败"
        try check("检查语音模型")
        if !Self.cached {
          try VoiceModels.download("VIDEO_ASR", cancel: false)
          while true {
            let state = phub_voice_state(VoiceModels.root.path, "VIDEO_ASR")
            if state.downloading == 0 { break }
            do { try check("准备语音模型 · \(state.percent)%") } catch {
              phub_voice_cancel("VIDEO_ASR")
              throw error
            }
            Thread.sleep(forTimeInterval: 0.2)
          }
        }
        try check()
        guard let asr = phub_transcript_open(VoiceModels.root.path) else { return }
        defer { phub_transcript_close(asr) }
        var previous = ""
        background = [:]
        let sourceInfo = video.deletingLastPathComponent().appendingPathComponent("background.json")
        if let attrs = try? FileManager.default.attributesOfItem(atPath: sourceInfo.path),
          attrs[.type] as? FileAttributeType == .typeRegular, let n = attrs[.size] as? Int, n <= 16384,
          let bytes = try? Data(contentsOf: sourceInfo),
          let info = try? JSONSerialization.jsonObject(with: bytes) as? Row {
          background = MediaMetadata.sanitize(info)
        }
        try readTracks(command)
        var notes = VideoNotes()
        if let title = (background["video"] as? Row)?["title"] as? String {
          notes.title = String(title.prefix(160))
        }
        let image = AVAssetImageGenerator(asset: source)
        image.appliesPreferredTrackTransform = true
        image.requestedTimeToleranceBefore = CMTime(value: 100, timescale: 1000)
        image.requestedTimeToleranceAfter = CMTime(value: 100, timescale: 1000)
        generator = image
        for i in 0..<count {
          try autoreleasepool {
            offset = total * i / count
            duration = total * (i + 1) / count - offset
            progress = "\(i+1)/\(count)"
            error = "无法识别对白或解码画面"
            try check(progress + " · 本地识别对白")
            lines.removeAll()
            _ = try scan(sound, asr: asr, audio: true)
            try check(progress + " · 分析镜头")
            let shots = try scan(source, asr: nil, audio: false)
            error = "请检查网络及模型是否支持图片和工具调用"
            previous = try chunk(shots, previous: previous, notes: &notes)
          }
        }
        error = "解说保存失败"
        notes.seconds = max(0, Int(Date().timeIntervalSince(start)))
        try notes.validate()
        let data = try JSONEncoder().encode(notes)
        guard data.count < 16 * 1024 * 1024 else { return }
        try check("保存解说与字幕")
        lock.lock()
        defer { lock.unlock() }
        guard !stopped, FileManager.default.fileExists(atPath: video.path) else { return }
        try data.write(to: output, options: .atomic)
        stage = nil
        error = ""
      } catch { return }
    #endif
  }
}

#if canImport(PHubSpeech)
final class CompanionIndex: RigJob, @unchecked Sendable {
  private struct Document: Decodable {
    struct Model: Decodable {
      let version, size: Int
      let revision, sha256: String
    }
    let schema: Int
    let models: [Model]
  }
  private var redirects = 0
  fileprivate override var responseLimit: Int { 32768 }
  override func urlSession(_ session: URLSession, task: URLSessionTask,
    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
    completionHandler: @escaping (URLRequest?) -> Void) {
    redirects += 1
    guard redirects <= 6, let url = request.url, url.scheme == "https",
          url.user == nil, url.password == nil, let host = url.host?.lowercased(),
          ["huggingface.co","hf.co"].contains(where: { host == $0 || host.hasSuffix("." + $0) })
    else { return completionHandler(nil) }
    completionHandler(request)
  }

  func refresh(_ root: String) throws -> Bool {
    var request = URLRequest(url: URL(string: "https://huggingface.co/BingXingXu/PHub-Qwen3.5-0.8B-Companion-GGUF/resolve/main/phub-companion-v1.json")!)
    request.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
    let document = try JSONDecoder().decode(Document.self, from: perform(request, timeout: 12))
    guard document.schema == 1, (1...100).contains(document.models.count) else { return false }
    let rows = try document.models.map { model -> String in
      guard model.revision.utf8.count == 40, model.sha256.utf8.count == 64,
            (model.revision + model.sha256).utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) })
      else { throw BusinessError("invalid") }
      return "\(model.version) \(model.size) \(model.revision) \(model.sha256)"
    }
    try check()
    return phub_weight_catalog(root, rows.joined(separator: "\n")) != 0
  }
}
#endif
