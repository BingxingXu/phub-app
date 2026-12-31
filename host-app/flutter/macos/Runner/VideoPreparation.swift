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

  var searchURL: String { endpoint?.url.absoluteString ?? "" }
}


// Resolve the hosted model only from a consented worker. Catalog reads,
// previews and offline playback must never fetch credentials.
enum VideoEndpoint {
  case custom(HostCustomModel)
  case cloud(String?, () -> MacAccount?)

  var videoDestination: String {
    switch self {
    case .custom(let endpoint): return endpoint.videoDestination
    case .cloud(let id, _): return (id ?? "默认模型") + " · PHub 云端"
    }
  }

  static func model(_ access: MacAccount.ChatAccess) throws -> HostCustomModel {
    let base = access.base.lastPathComponent == "v1" ? access.base : access.base.appendingPathComponent("v1")
    return try HostCustomModel(address: base.absoluteString, model: access.model, secret: access.key)
  }

  private final class Pending: @unchecked Sendable {
    let ready = DispatchSemaphore(value: 0)
    var access: Result<MacAccount.ChatAccess, BusinessError>?
  }

  func resolve(for job: RigJob) throws -> HostCustomModel {
    if case .custom(let endpoint) = self { return endpoint }
    guard case .cloud(let id, let current) = self, !Thread.isMainThread else {
      throw BusinessError("unavailable")
    }
    let pending = Pending()
    DispatchQueue.main.async {
      guard let auth = current(), (try? job.check()) != nil else { pending.ready.signal(); return }
      auth.chatAccess(model: id) { result in
        if current() === auth { pending.access = result }
        pending.ready.signal()
      }
    }
    let deadline = ProcessInfo.processInfo.systemUptime + 30
    while pending.ready.wait(timeout: .now() + 0.1) == .timedOut {
      try job.check()
      guard ProcessInfo.processInfo.systemUptime < deadline else { throw BusinessError("unavailable") }
    }
    try job.check()
    guard let access = pending.access else { throw BusinessError("account_changed") }
    return try Self.model(access.get())
  }
}

// Owned by the current account and cancelled on loss of foreground. Only
// the worker touches the media, ASR callbacks and model response buffers.
final class VideoPreparation: RigJob, @unchecked Sendable {
  private let search: RigSearch?
  let key: String
  let ticket: AppleVideos.AnalysisTicket?
  private var endpoint: VideoEndpoint?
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
  var asrDirectory: URL?
  init(_ key: String, endpoint: VideoEndpoint, search: RigSearch? = nil,
       ticket: AppleVideos.AnalysisTicket? = nil) {
    self.ticket = ticket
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
  override func cancel() {
    super.cancel()
    search?.cancel()
  }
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
      var api = try endpoint.resolve(for: self).videoRequest(body)
      if !labels.isEmpty { api.timeoutInterval = 180 }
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

    private func scan(_ asset: AVAsset, audio: Bool) throws -> [Int]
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
        guard let dir = asrDirectory else { throw BusinessError("invalid") }
        try check()
        try pcm.withUnsafeBytes { try Data($0).write(to: dir.appendingPathComponent("input.pcm"), options: .atomic) }
        let result = dir.appendingPathComponent("result.json")
        let deadline = ProcessInfo.processInfo.systemUptime + 240
        while !FileManager.default.fileExists(atPath: result.path) {
          try check()
          guard FileManager.default.fileExists(atPath: dir.path),
            ProcessInfo.processInfo.systemUptime < deadline else { throw BusinessError("failed") }
          Thread.sleep(forTimeInterval: 0.1)
        }
        guard let rows = try JSONSerialization.jsonObject(with: Data(contentsOf: result)) as? [[Any]]
        else { throw BusinessError("failed") }
        try FileManager.default.removeItem(at: result)
        lines = rows
      } else if count == 0 {
        throw BusinessError("failed")
      }
      return cuts
    }

    func watch(_ evidence: [String: [[Any]]], at ms: Int, title: String, history: [String], persona: String, analysis: [Row] = []) throws -> String {
      let title = MediaMetadata.text(title) ?? ""
      let input = try JSONSerialization.data(withJSONObject: [
        "mode": "watch", "kind": "auto", "persona": persona,
        "webContext": search?.lookup("video", title) ?? "",
        "state": ["positionMs": ms, "title": String(title.prefix(160)), "analysis": analysis] as Row, "evidence": evidence, "history": history.joined(separator: "\n"),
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
        let revision = try MediaRevision.key(video, audio)
        let start = Date()
        let options = [
          AVURLAssetReferenceRestrictionsKey: AVAssetReferenceRestrictions.forbidAll.rawValue
        ]
        let source = AVURLAsset(url: video, options: options)
        let sound = audio.map { AVURLAsset(url: $0, options: options) } ?? source
        let length = source.duration.seconds
        guard length.isFinite, (10...86400).contains(length) else { return }
        let total = Int(length * 1000)
        let plan = try rig(JSONSerialization.data(withJSONObject: ["mode": "videoPlan", "durationMs": total]))
        guard let spans = plan["spans"] as? [[Int]], !spans.isEmpty else { throw BusinessError("invalid") }
        let count = spans.count
        error = "语音识别失败，请检查 ASR 设置"
        try check("检查语音模型")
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
        notes.mediaRevision = revision
        notes.durationMs = total
        notes.summaries = []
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
            guard spans[i].count == 2 else { throw BusinessError("invalid") }
            offset = spans[i][0]
            duration = spans[i][1] - offset
            progress = "\(i+1)/\(count)"
            error = "无法识别对白或解码画面"
            try check(progress + " · 本地识别对白")
            lines.removeAll()
            _ = try scan(sound, audio: true)
            try check(progress + " · 分析镜头")
            let shots = try scan(source, audio: false)
            error = "请检查网络及模型是否支持图片和工具调用"
            previous = try chunk(shots, previous: previous, notes: &notes)
            if !previous.isEmpty {
              notes.summaries?.append(.init(start: offset, end: offset + duration, text: String(previous.unicodeScalars.prefix(320))))
            }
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
        guard revision == (try MediaRevision.key(video, audio)) else { return }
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

// v3 uses one serial Rust mailbox across all pages. Only request.raw is
// supplied by a page. Scope, commands, pump results and keys stay in the host.
private extension BundledRig {
  typealias TaskCall = @convention(c) (UnsafePointer<UInt8>?, Int) -> UnsafeMutablePointer<CChar>?
  typealias TaskFree = @convention(c) (UnsafeMutablePointer<CChar>) -> Void
  static let taskCall = library.flatMap { dlsym($0,"phub_task_call") }.map { unsafeBitCast($0,to:TaskCall.self) }
  static let taskFree = library.flatMap { dlsym($0,"phub_task_free") }.map { unsafeBitCast($0,to:TaskFree.self) }
  static func task(_ args: RigJob.Row) -> String? {
    guard let taskCall, let taskFree, let bytes = try? JSONSerialization.data(withJSONObject:args),
      let output = bytes.withUnsafeBytes({ taskCall($0.bindMemory(to:UInt8.self).baseAddress,$0.count) })
    else { return nil }
    defer { taskFree(output) }
    return String(validatingUTF8:output)
  }
}

final class RigAgentJob: RigJob, @unchecked Sendable {
  private var httpStatus: Int?
  private var exceeded = false
  private(set) var failureCode = "model_failed"
  private let download: Bool
  init(download: Bool = false) { self.download = download; super.init() }

  // These signed objects are fetched without model credentials, redirects
  // or cookies. Restrict the original authority too, before URL normalization.
  static func imageURL(_ raw: String) -> URL? {
    guard raw.utf8.count <= 8192, !raw.contains("\\"),
      raw.range(of: #"^https://[a-f0-9]{32}\.r2\.cloudflarestorage\.com(:443)?[/?]"#,
                options:[.regularExpression,.caseInsensitive]) != nil,
      let parts = URLComponents(string: raw), parts.fragment == nil, parts.user == nil, parts.password == nil,
      parts.port == nil || parts.port == 443,
      parts.queryItems?.contains(where: { $0.name == "X-Amz-Signature" }) == true
    else { return nil }
    return parts.url
  }
  override func urlSession(
    _ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
  ) {
    httpStatus = (response as? HTTPURLResponse)?.statusCode
    if download && response.expectedContentLength > responseLimit {
      exceeded = true
      completionHandler(.cancel)
      return
    }
    super.urlSession(session, dataTask: dataTask, didReceive: response, completionHandler: completionHandler)
  }
  override func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
    if download {
      if let httpStatus, httpStatus != 200 { failureCode = "image_http_\(httpStatus)" }
      else if exceeded { failureCode = "too_large" }
      else { failureCode = error == nil ? "invalid_image" : "image_download" }
    } else {
      failureCode = BusinessError.rigFailure(
        status: httpStatus, network: (error as? URLError)?.code, exceeded: exceeded)
    }
    super.urlSession(session, task: task, didCompleteWithError: error)
  }
  override var responseLimit: Int { (download ? 12 : 18) << 20 }
  var emit: ((String) -> Void)?
  private var offset = 0
  override func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
    if response.count + data.count > responseLimit { exceeded = true }
    super.urlSession(session, dataTask: dataTask, didReceive: data)
    guard accepted, let emit else { return }
    while let end = response[offset...].firstIndex(of: 10) {
      let line = String(decoding: response[offset..<end], as: UTF8.self)
      offset = end + 1
      if line.hasPrefix("data:") { emit(line.trimmingCharacters(in: .newlines) + "\n\n") }
    }
  }
}

final class RigAgentChannel {
  private typealias Row = RigJob.Row
  private static let queue = DispatchQueue(label:"phub.rig.tasks", qos:.userInitiated)
  private final class Scope {
    let instance, owner, app: String
    var pumping = false
    var jobs = [String:RigJob]()
    init(_ instance: String, _ owner: String, _ app: String) {
      self.instance = instance
      self.owner = owner
      self.app = app
    }
    func call(_ cmd: String, _ args: Row = [:]) -> String? {
      var packet: Row = ["cmd":cmd,"instance":instance,"owner":owner,"app":app]
      packet.merge(args) { trusted, _ in trusted }
      return BundledRig.task(packet)
    }
  }
  private let identity: () -> String?
  private weak var auth: MacAccount?
  private var scopes = [String:Scope]()
  private let closed = #"{"ok":false,"error":"closed"}"#
  private let root: String

  init(_ auth: MacAccount?, _ identity: @escaping () -> String?) {
    self.auth = auth
    self.identity = identity
    var support = FileManager.default.urls(for:.applicationSupportDirectory,in:.userDomainMask)[0]
    #if os(macOS)
    // Match path_provider_foundation's existing Application Support path.
    if let bundle = Bundle.main.bundleIdentifier { support.appendPathComponent(bundle) }
    #endif
    root = support.path
  }
  private func live(_ scope: Scope) -> Bool {
    guard scopes[scope.instance] === scope else { return false }
    guard identity() == scope.owner else { close(scope.instance); return false }
    return true
  }
  func request(_ raw: String, app: String, instance: String, reply: @escaping (String) -> Void) {
    dispatchPrecondition(condition:.onQueue(.main))
    guard let owner = identity(), !owner.isEmpty, !app.isEmpty, !instance.isEmpty, raw.utf8.count <= 65536
    else { return reply(closed) }
    let scope = scopes[instance] ?? Scope(instance,owner,app)
    guard scope.owner == owner, scope.app == app else { return reply(closed) }
    scopes[instance] = scope
    Self.queue.async { [self] in
      let result = scope.call("request", ["root":root,"raw":raw])
      DispatchQueue.main.async { [self] in
        guard live(scope) else { return reply(closed) }
        guard let result else { return reply(#"{"ok":false,"error":"runtime"}"#) }
        reply(result)
        // Also wake on cancel/resolve, including when Rust was waiting for a tool.
        if !scope.pumping { pump(scope) }
      }
    }
  }
  func close(_ instance: String) {
    guard let scope = scopes.removeValue(forKey: instance) else { return }
    for job in scope.jobs.values { job.cancel() }
    scope.jobs.removeAll()
    Self.queue.async { _ = scope.call("close") }
  }
  func reset() { for instance in Array(scopes.keys) { close(instance) } }

  private func pump(_ scope: Scope) {
    guard live(scope) else { return }
    scope.pumping = true
    Self.queue.async { [self] in
      let packet = scope.call("pump").flatMap { try? JSONSerialization.jsonObject(with:Data($0.utf8)) as? Row }
      DispatchQueue.main.async { [self] in
        guard live(scope) else { return }
        guard let busy = packet?["busy"] as? Bool else { return close(scope.instance) }
        let job = packet?["job"] as? Row
        if let job { start(job, scope) }
        if !busy && job == nil { scope.pumping = false; return }
        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(job == nil ? 20 : 0)) { self.pump(scope) }
      }
    }
  }

  private func start(_ args: Row, _ scope: Scope) {
    guard let op = args["op"] as? String, let task = args["task"] as? String else { return close(scope.instance) }
    if op == "cancel" { scope.jobs.removeValue(forKey:task)?.cancel(); return }
    guard let id = args["id"] as? String else { return close(scope.instance) }
    func send(_ cmd: String, _ value: Row) {
      Self.queue.async {
        _ = scope.call(cmd, value.merging(["task":task,"id":id]) { _, v in v })
      }
    }
    guard scope.jobs[task] == nil else { return send("reply",["error":"busy"]) }
    func finish(_ job: RigJob, _ value: Row) {
      guard live(scope), scope.jobs[task] === job else { return }
      scope.jobs.removeValue(forKey:task)
      send("reply", value)
    }
    if op == "search", let query = args["query"] as? String {
      let job = RigSearch(scope.owner)
      scope.jobs[task] = job
      DispatchQueue.global().async {
        let value = job.lookup("chat", "/search " + query)
        DispatchQueue.main.async { finish(job, ["text":value]) }
      }
      return
    }
    let job = RigAgentJob(download: op == "download")
    scope.jobs[task] = job
    func perform(_ request: URLRequest) {
      DispatchQueue.global().async {
        let value: Row
        if let bytes = try? job.perform(request,timeout:request.timeoutInterval) {
          if op == "download" && bytes.count < 16 { value = ["error":"invalid_image"] }
          else { value = op == "stream" ? [:] : ["data":bytes.base64EncodedString()] }
        } else { value = ["error":job.failureCode] }
        DispatchQueue.main.async { finish(job,value) }
      }
    }
    if op == "download" {
      guard let raw = args["url"] as? String, let url = RigAgentJob.imageURL(raw)
      else { return finish(job,["error":"image_origin"]) }
      return perform(URLRequest(url:url,timeoutInterval:40))
    }
    guard let auth, auth.session != nil else { return finish(job,["error":"unauthorized"]) }
    guard let path = ["chat":"chat/completions","stream":"chat/completions","generate":"images/generations","edit":"images/edits"][op],
          let encoded = args["body"] as? String, let mime = args["mime"] as? String
    else { return finish(job,["error":"invalid_request"]) }
    if op == "stream" {
      job.emit = { [weak self, weak job] data in
        DispatchQueue.main.async {
          guard let self, let job, self.live(scope), scope.jobs[task] === job else { return }
          send("chunk",["text":data])
        }
      }
    }
    auth.chatAccess(model:"gpt-6-luna") { [self] result in
      guard live(scope), scope.jobs[task] === job else { return }
      guard case let .success(access) = result else { return finish(job,["error":"credentials_unavailable"]) }
      let base = access.base.lastPathComponent == "v1" ? access.base : access.base.appendingPathComponent("v1")
      let timeout: TimeInterval = path.hasPrefix("images/") ? 1200 : 300
      DispatchQueue.global().async {
        guard let body = Data(base64Encoded:encoded) else {
          return DispatchQueue.main.async { finish(job,["error":"invalid_request"]) }
        }
        var request = URLRequest(url:base.appendingPathComponent(path),timeoutInterval:timeout)
        request.httpMethod = "POST"
        request.setValue("Bearer " + access.key,forHTTPHeaderField:"Authorization")
        request.setValue(mime,forHTTPHeaderField:"Content-Type")
        request.httpBody = body
        perform(request)
      }
    }
  }
}
