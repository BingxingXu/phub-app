import AVFoundation
import AVKit
import CoreGraphics
import Foundation

#if PHUB_VIDEO_HOOKS
  import PHubVideoHooks
#endif

#if canImport(PHubSpeech)
  import PHubSpeech
#endif
#if os(macOS)
  import AppKit
  import IOKit.ps
#else
  import UIKit
#endif

/// Live page commands carry opaque IDs only. A closed page cannot resume
/// network reads. Finalized files remain in the account's offline library.
final class AppleVideos {
  private static func onPower() -> Bool {
    #if os(macOS)
      guard let snapshot = IOPSCopyPowerSourcesInfo()?.takeRetainedValue(),
        let source = IOPSGetProvidingPowerSourceType(snapshot)?.takeUnretainedValue()
      else { return false }
      return source as String == kIOPSACPowerValue
    #else
      let device = UIDevice.current
      let monitoring = device.isBatteryMonitoringEnabled
      device.isBatteryMonitoringEnabled = true
      defer { device.isBatteryMonitoringEnabled = monitoring }
      return device.batteryState == .charging || device.batteryState == .full
    #endif
  }

  typealias Row = [String: Any]
  typealias Command = (String, String, @escaping (Row?) -> Void) -> Void
  #if os(macOS)
    typealias Presenter = NSWindow
  #else
    typealias Presenter = UIViewController
  #endif
  private var preparation: VideoPreparation?
  private weak var cancellingPreparation: VideoPreparation?
  private var playback: AppleMediaPlayer?
  private var online: AuthorizedPlayback?
  private var session: MediaSession?
  private var summaries = [URL: (String, Row)]()
  private var cachedHooks: (String, [Hook])?

  // Confined to io. Retain only the last opened or previewed clip. An
  // account path and the identities of all inputs must match for reuse.
  private struct TimelineStamp: Equatable {
    let folder: URL
    let revision: String
    let notes, track: String?
    init(_ clip: Clip) throws {
      folder = clip.folder
      revision = try clip.revision()
      notes = MediaRevision.file(clip.notes)
      track = MediaRevision.file(clip.track)
    }
  }
  private typealias LoadedTimeline = (VideoNotes?, MediaTimeline)
  private var cachedTimeline: (TimelineStamp, LoadedTimeline)?
  private func timeline(_ clip: Clip) throws -> LoadedTimeline {
    let stamp = try TimelineStamp(clip)
    if let (previous, loaded) = cachedTimeline, previous == stamp { return loaded }
    cachedTimeline = nil
    let loaded = try clip.timeline(revision: stamp.revision)
    // A worker can replace a file while its old contents are being parsed.
    guard try TimelineStamp(clip) == stamp else { throw BusinessError("invalid") }
    cachedTimeline = (stamp, loaded)
    return loaded
  }

  private func summary(_ file: URL, revision: String, load: () -> Row) -> Row {
    guard let stamp = MediaRevision.file(file) else {
      summaries[file] = nil
      return [:]
    }
    if let (version, row) = summaries[file], version == stamp + revision { return row }
    let row = load()
    summaries[file] = (stamp + revision, row)
    return row
  }
  private var preparationEpoch = UUID()
  func stopPreparation() {
    preparationEpoch = UUID()
    if preparation?.active == true, preparation?.ticket?.id == analysis?.ticket.id { stopAnalysis() }
    preparation?.cancel()
    preparation = nil
    playback?.revoke()
  }
  func roleChanged(_ id: String?) {
    if let id, playback?.log.roleID == id { playback?.revoke() }
  }
  private var epoch = UUID()
  // Both the page-state callback and the local asset read can finish out of
  // order. A superseded open may not close the current player or start AI.
  private var opening = UUID()
  private let io = DispatchQueue(label: "phub.video.library", qos: .userInitiated)

  func close() {
    epoch = UUID()
    playback?.close()
    online?.detach()
    online = nil
    session = nil
    stopPreparation()
    stopAnalysis()
    io.async { [weak self] in
      self?.summaries.removeAll()
      self?.cachedHooks = nil
      self?.cachedTimeline = nil
    }
  }

  private func attach(_ args: Row, owner: String, current: @escaping () -> Bool,
                      command: @escaping Command, done: @escaping (Result<Row, BusinessError>) -> Void) {
    guard args["action"] as? String == "open",
          args.keys.allSatisfy({ ["scope","page","action","authorizedSourceId"].contains($0) }),
          let source = args["authorizedSourceId"] as? String, UUID(uuidString: source)?.uuidString == source
    else { return done(.failure(BusinessError("invalid"))) }
    let initial = epoch
    let request = UUID()
    opening = request
    command(AuthorizedPlayback.request(owner), source) { [weak self] row in
      guard let self, initial == self.epoch, current() else { return done(.failure(BusinessError("account_changed"))) }
      guard self.opening == request else { return done(.failure(BusinessError("stale_session"))) }
      guard let state = AuthorizedPlayback.State(row) else { return done(.failure(BusinessError("stale_session"))) }
      self.playback?.close()
      self.online?.detach()
      let view = AuthorizedPlayback(source: source, owner: owner, state: state)
      self.online = view
      self.session = view.log
      done(.success(view.log.snapshot()))
    }
  }

  private func controlOnline(_ view: AuthorizedPlayback, _ action: String, args: Row, owner: String,
                             current: @escaping () -> Bool, command: @escaping Command,
                             done: @escaping (Result<Row, BusinessError>) -> Void) throws {
    let reading = action == "events"
    try view.log.validate(args, owner: owner, reading: reading)
    guard action != "watch" else { throw BusinessError("unavailable") }
    guard !view.pending else { throw BusinessError("busy") }
    if action == "close" {
      view.detach()
      online = nil
      return done(.success(view.log.snapshot()))
    }
    let after = args["after"] as? Int
    guard !reading || (after ?? -1) >= 0 else { throw BusinessError("invalid") }
    let (op, packet) = try reading ? ("state", AuthorizedPlayback.request(owner)) : view.request(args)
    view.pending = true
    command(packet, view.source) { [weak self] row in
      view.pending = false
      guard let self, self.online === view, current() else { return done(.failure(BusinessError("stale_session"))) }
      if row?["stale"] as? Bool == true { return done(.failure(BusinessError("stale_session"))) }
      guard let state = AuthorizedPlayback.State(row), state.duration == view.log.duration else {
        view.detach()
        self.online = nil
        return done(reading ? .success(view.log.snapshot(after: after)) : .failure(BusinessError("stale_session")))
      }
      view.accept(state, op: op)
      done(.success(view.log.snapshot(after: reading ? after : nil)))
    }
  }

  private func control(_ action: String, args: Row, owner: String) throws -> Row {
    guard let session else { throw BusinessError("stale_session") }
    try session.validate(args, owner: owner, reading: action == "events")
    if action == "events" {
      guard let after = args["after"] as? Int, after >= 0 else { throw BusinessError("invalid") }
      return session.snapshot(after: after)
    }
    guard let playback else { throw BusinessError("stale_session") }
    switch action {
    case "close": playback.close()
    case "command": try playback.command(args)
    case "watch": try playback.watch(roleID: args["roleId"] as? String, destination: args["destination"] as? String)
    default: throw BusinessError("invalid")
    }
    return session.snapshot()
  }

  private func open(_ args: Row, owner: String, presenter: Presenter?,
                    current: @escaping () -> Bool, authorize: @escaping AppleMediaPlayer.Authorization,
                    done: @escaping (Result<Row, BusinessError>) -> Void) {
    guard let key = args["id"] as? String, let presenter else { return done(.failure(BusinessError("invalid"))) }
    let role = args["roleId"] as? String
    let destination = args["destination"] as? String
    guard (role == nil) == (destination == nil), args["action"] as? String != "playPrepared" || role != nil
    else { return done(.failure(BusinessError("invalid"))) }
    let initial = epoch
    let request = UUID()
    opening = request
    io.async { [self] in
      do {
        guard let clip = try Self.clips(owner, matching: key).first else { throw BusinessError("invalid") }
        let asset = try clip.asset()
        let (notes, timeline) = try self.timeline(clip)
        DispatchQueue.main.async {
          guard self.opening == request else { return done(.failure(BusinessError("stale_session"))) }
          guard self.epoch == initial, current() else { return done(.failure(BusinessError("account_changed"))) }
          if let role {
            guard timeline.canWatch, let permission = authorize(), permission.endpoint?.videoDestination == destination,
                  permission.roles.contains(where: { $0.id == role }) else { return done(.failure(BusinessError("invalid"))) }
          }
          self.playback?.close()
          self.online?.detach()
          self.online = nil
          let view = AppleMediaPlayer(asset: asset, owner: owner, key: key, notes: notes, timeline: timeline, authorize: authorize)
          do {
            try view.present(on: presenter, roleID: role, destination: destination)
            view.didClose = { [weak self, weak view] in
              if self?.playback === view { self?.playback = nil }
            }
            self.playback = view
            self.session = view.log
            done(.success(view.log.snapshot()))
          } catch { done(.failure(BusinessError("unavailable"))) }
        }
      } catch { DispatchQueue.main.async { done(.failure(BusinessError("invalid"))) } }
    }
  }

  // Mirror the Android bundled frames.analyze hook. Decode only finalized
  // local assets. Nothing from an imported extension runs in the host.
  static let brightnessID = "9febbf088b634dbaed843609ad72f53b56cf2fe2316f7aa45c0fea6d5b4f86bd"
  // A muxed file can start with audio and no picture at t=0. Permit a short
  // forward gap, never a sample from the next analysis window.
  static func sample(_ generator: AVAssetImageGenerator, from ms: Int64, until end: Int64) throws -> CGImage {
    guard ms >= 0, end > ms else { throw BusinessError("invalid") }
    generator.requestedTimeToleranceBefore = .zero
    generator.requestedTimeToleranceAfter = CMTime(value: min(250, end - ms - 1), timescale: 1000)
    var actual = CMTime.invalid
    let frame = try generator.copyCGImage(at: CMTime(value: ms, timescale: 1000), actualTime: &actual)
    guard actual.isNumeric, CMTimeCompare(actual,CMTime(value: end,timescale: 1000)) < 0
    else { throw BusinessError("invalid") }
    return frame
  }
  private static func rgba(_ image: CGImage) throws -> [UInt8] {
    let w = image.width
    let h = image.height
    guard (1...96).contains(w), (1...96).contains(h),
      let space = CGColorSpace(name: CGColorSpace.sRGB)
    else { throw BusinessError("invalid") }
    var pixels = [UInt8](repeating: 0, count: 4 * w * h)
    try pixels.withUnsafeMutableBytes { buffer in
      guard
        let context = CGContext(
          data: buffer.baseAddress, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 4 * w,
          space: space,
          bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
            | CGBitmapInfo.byteOrder32Big.rawValue)
      else { throw BusinessError("failed") }
      context.draw(image, in: CGRect(x: 0, y: 0, width: w, height: h))
    }
    return pixels
  }
  static func brightness(_ image: CGImage) throws -> Double {
    let w = image.width
    let h = image.height
    let pixels = try rgba(image)
    var sum = 0.0
    for i in stride(from: 0, to: pixels.count, by: 4) {
      sum +=
        0.2126 * Double(pixels[i]) + 0.7152 * Double(pixels[i + 1]) + 0.0722 * Double(pixels[i + 2])
    }
    return min(1, sum / Double(255 * w * h))
  }

  private final class Journal {
    let handle: UnsafeMutableRawPointer?
    init(_ clip: Clip, sound: Bool, ids: [String], duration: Int64, resume: Bool) throws {
      #if canImport(PHubSpeech)
        let plan = (sound ? "1" : "0") + ids.sorted().joined()
        handle = phub_analysis_open(
          clip.video.path, (clip.audio ?? clip.video).path, plan,
          duration, resume ? 1 : 0)
        guard handle != nil else { throw BusinessError("invalid") }
      #else
        handle = nil
        if resume { throw BusinessError("unavailable") }
      #endif
    }
    deinit {
      #if canImport(PHubSpeech)
        phub_analysis_close(handle)
      #endif
    }
    static func pending(_ clip: Clip) -> Row? {
      #if canImport(PHubSpeech)
        var bytes = [CChar](repeating: 0, count: 2114)
        guard
          phub_analysis_plan(clip.video.path, (clip.audio ?? clip.video).path, &bytes, 2114) == 1
        else { return nil }
        let plan = String(cString: bytes)
        var ids = [String]()
        var remaining = plan.dropFirst()
        while remaining.count >= 64 {
          ids.append(String(remaining.prefix(64)))
          remaining = remaining.dropFirst(64)
        }
        return ["sound": plan.first == "1", "plugins": ids]
      #else
        return nil
      #endif
    }
    func read(_ track: Int, _ ms: Int64) throws -> (Double, String)? {
      #if canImport(PHubSpeech)
        var value = 0.0
        var label = [CChar](repeating: 0, count: 241)
        let result = phub_analysis_read(handle, Int32(track), ms, &value, &label)
        guard result >= 0 else { throw BusinessError("failed") }
        if result == 1 { return (value, String(cString: label)) }
      #endif
      return nil
    }
    func append(_ track: Int, _ ms: Int64, _ value: Double, _ label: String = "") throws {
      #if canImport(PHubSpeech)
        guard phub_analysis_write(handle, Int32(track), ms, value, label) == 1
        else { throw BusinessError("storage_error") }
      #endif
    }
  }

  private struct Hook {
    let id: String
    let file: URL
    let meta: Row
    var producer: String { meta["producer"] as? String ?? id }
    var readsAudio: Bool { meta["audio"] as? Bool == true }
    var inputs: [String] { meta["inputs"] as? [String] ?? [] }
    var descriptor: Row {
      var value = meta
      value["id"] = producer
      value["digest"] = id
      value["enabled"] = true
      value["inputs"] = inputs
      value["outputs"] = [meta["output"] as? Row ?? ["id": id, "name": meta["name"] as? String ?? id, "kind": "curve"]]
      value["requires"] = (inputs.isEmpty ? [] : [MediaTimeline.preparation])
        + (readsAudio ? [MediaTimeline.audio] : [])
      return value
    }
    #if PHUB_VIDEO_HOOKS
      static func describe(_ data: Data) throws -> Row {
        var output = [UInt8](repeating: 0, count: 2048)
        let n = data.withUnsafeBytes { raw in
          phub_hook_describe(raw.bindMemory(to: UInt8.self).baseAddress, data.count, &output, 2048)
        }
        guard n > 0,
          let meta = try JSONSerialization.jsonObject(with: Data(output.prefix(n))) as? Row
        else { throw BusinessError("invalid") }
        return meta
      }

      static func read(_ file: URL) throws -> Data {
        let attrs = try FileManager.default.attributesOfItem(atPath: file.path)
        guard attrs[.type] as? FileAttributeType == .typeRegular,
          let n = attrs[.size] as? Int, (1...262144).contains(n)
        else { throw BusinessError("invalid") }
        let input = try FileHandle(forReadingFrom: file)
        defer { input.closeFile() }
        let bytes = input.readData(ofLength: 262145)
        guard bytes.count == n else { throw BusinessError("invalid") }
        return bytes
      }

      static func directory(_ owner: String) throws -> URL {
        guard owner.utf8.count == 64, owner.allSatisfy({ $0.isHexDigit }) else {
          throw BusinessError("invalid")
        }
        let files = FileManager.default
        var folder = files.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        for part in ["PHub", "VideoHooks-v1", owner] {
          folder.appendPathComponent(part)
          try files.createDirectory(at: folder, withIntermediateDirectories: true)
          guard
            try files.attributesOfItem(atPath: folder.path)[.type] as? FileAttributeType
              == .typeDirectory
          else { throw BusinessError("storage_error") }
        }
        var flags = URLResourceValues()
        flags.isExcludedFromBackup = true
        try folder.setResourceValues(flags)
        return folder
      }

      static func install(_ selection: URL, owner: String) throws {
        let scoped = selection.startAccessingSecurityScopedResource()
        defer { if scoped { selection.stopAccessingSecurityScopedResource() } }
        let data = try read(selection)
        let meta = try describe(data)
        guard let id = meta["id"] as? String, id != AppleVideos.brightnessID,
              let producer = meta["producer"] as? String, !producer.hasPrefix("builtin.") else {
          throw BusinessError("invalid")
        }
        let file = try directory(owner).appendingPathComponent(id + ".js")
        let installed = try list(owner)
        let older = installed.filter { $0.producer == producer && $0.id != id }
        guard FileManager.default.fileExists(atPath: file.path) || installed.count - older.count < 32 else {
          throw BusinessError("invalid")
        }
        try data.write(to: file, options: .atomic)
        for hook in older { try FileManager.default.removeItem(at: hook.file) }
      }

      func run(
        _ generator: AVAssetImageGenerator, duration: Int64, audio: [[Float]]?,
        timeline: MediaTimeline?, journal: Journal, track: Int, progress: (Int) throws -> Void
      ) throws -> Row {
        let source = try Self.read(file)
        guard let interval = meta["intervalMs"] as? Int64, interval > 0,
          let name = meta["name"] as? String,
          let worker = source.withUnsafeBytes({ raw in
            phub_hook_open(raw.bindMemory(to: UInt8.self).baseAddress, source.count, id)
          })
        else { throw BusinessError("invalid") }
        defer { phub_hook_close(worker) }
        let count = min(10000, Int((duration + interval - 1) / interval))
        let outputSpec = meta["output"] as? [String: String]
        let curve = (outputSpec?["kind"] ?? "curve") == "curve"
        let v2 = meta["apiVersion"] as? Int == 2
        if v2 && duration > interval * 10000 { throw BusinessError("invalid") }
        var annotations = [Row]()
        var values = [Double]()
        var labels = [String: String]()
        for i in 0..<count {
          try progress(i * 100 / count)
          try autoreleasepool {
            let ms = Int64(i) * duration / Int64(count)
            let end = Int64(i + 1) * duration / Int64(count)
            if !v2, let (value, label) = try journal.read(track, ms) {
              values.append(value)
              if !label.isEmpty { labels[String(i)] = label }
              return
            }
            var args: Row = ["positionMs": ms, "durationMs": duration]
            if v2 {
              args["endMs"] = end
              if !inputs.isEmpty {
                guard let timeline else { throw BusinessError("invalid") }
                args["tracks"] = timeline.inputs(inputs, start: Int(ms), end: Int(end))
              }
            }
            if meta["frames"] as? Bool == true {
              let image = try AppleVideos.sample(generator, from: ms, until: end)
              let pixels = try AppleVideos.rgba(image)
              let digits = Array("0123456789abcdef".utf8)
              var rgb = [UInt8]()
              rgb.reserveCapacity(6 * image.width * image.height)
              for (j, byte) in pixels.enumerated() where j % 4 != 3 {
                rgb.append(digits[Int(byte >> 4)])
                rgb.append(digits[Int(byte & 15)])
              }
              args["frame"] =
                [
                  "width": image.width, "height": image.height,
                  "rgb": String(decoding: rgb, as: UTF8.self),
                ] as Row
            }
            if readsAudio {
              guard let audio, audio.isEmpty || audio.count == 3 else {
                throw BusinessError("invalid")
              }
              var scores = [String: Float]()
              for (key, curve) in zip(["activity", "voice", "whisper"], audio) {
                guard !curve.isEmpty else { throw BusinessError("invalid") }
                let cutoff = end >= duration ? end : max(0, end - 2000)
                let sample = min(ms * Int64(curve.count) / duration, ((cutoff + 1) * Int64(curve.count) - 1) / duration - 1)
                if sample >= 0 { scores[key] = curve[Int(sample)] }
              }
              args["audio"] = scores
            }
            var input = try JSONSerialization.data(withJSONObject: args)
            while input.count > 65536, var tracks = args["tracks"] as? [Row], !tracks.isEmpty {
              tracks.removeLast()
              args["tracks"] = tracks
              input = try JSONSerialization.data(withJSONObject: args)
            }
            var output = [UInt8](repeating: 0, count: 2048)
            let n = input.withUnsafeBytes { raw in
              phub_hook_analyze(
                worker, raw.bindMemory(to: UInt8.self).baseAddress, input.count, &output, 2048)
            }
            guard n > 0,
              let result = try JSONSerialization.jsonObject(with: Data(output.prefix(n))) as? Row
            else { throw BusinessError("failed") }
            if !curve {
              guard let text = result["text"] as? String, text.utf8.count <= 1280 else { throw BusinessError("failed") }
              if !text.isEmpty { annotations.append(["startMs": ms, "endMs": end, "text": text]) }
              return
            }
            guard let value = result["value"] as? Double, (0...1).contains(value)
            else { throw BusinessError("failed") }
            values.append(value)
            let label = result["label"] as? String ?? ""
            if !label.isEmpty { labels[String(i)] = label }
            if !v2 { try journal.append(track, ms, value, label) }
          }
        }
        var result: Row = ["values": values, "labels": labels, "name": name, "id": id, "producer": producer]
        result["version"] = meta["version"]
        result["output"] = outputSpec
        if !curve { result["annotations"] = annotations }
        return result
      }
    #endif
    static func list(_ owner: String) throws -> [Hook] {
      #if PHUB_VIDEO_HOOKS
        let folder = try directory(owner)
        let entries = try FileManager.default.contentsOfDirectory(
          at: folder, includingPropertiesForKeys: nil)
        return entries.sorted { $0.path < $1.path }.compactMap { file -> Hook? in
          guard file.pathExtension == "js", let data = try? read(file),
            let meta = try? describe(data), let id = meta["id"] as? String,
            id != AppleVideos.brightnessID, (meta["producer"] as? String)?.hasPrefix("builtin.") != true,
            file.lastPathComponent == id + ".js"
          else { return nil }
          return Hook(id: id, file: file, meta: meta)
        }
      #else
        return []
      #endif
    }
  }

  // One submission can span AI preparation and a local pass. Neither a
  // video ID nor a previous submission authorizes cancelling that work.
  struct AnalysisTicket {
    let id: String
    let owner: String
    let unified: Bool
  }

  private final class Analysis {
    let ticket: AnalysisTicket
    let key: String
    private let lock = NSLock()
    private var stopped = false
    private var progress = 0
    private var failure = false
    private var hasExternal: Bool { selected.contains { $0 != AppleVideos.brightnessID } }
    let sound: Bool, frames: Bool
    let selected: [String]
    let resume: Bool
    init(ticket: AnalysisTicket, key: String, sound: Bool, frames: Bool, selected: [String], resume: Bool) {
      self.ticket = ticket
      self.resume = resume
      self.selected = selected
      self.key = key
      self.sound = sound
      self.frames = frames
    }
    func cancel() {
      lock.lock()
      stopped = true
      lock.unlock()
    }
    var status: (active: Bool, failed: Bool, percent: Int) {
      lock.lock()
      defer { lock.unlock() }
      return (!stopped && !failure && progress < 100, failure, progress)
    }
    #if canImport(PHubSpeech)
      private func beginEvents(_ journal: Journal, slot: Int) throws {
        lock.lock()
        defer { lock.unlock() }
        guard !stopped else { throw BusinessError("cancelled") }
        guard phub_events_begin(journal.handle, Int32(slot)) == 1 else {
          throw BusinessError("storage_error")
        }
      }
      private func soundTracks(_ clip: Clip, duration: Int64, journal: Journal) throws -> [[Float]]
      {
        let asset = AVURLAsset(
          url: clip.audio ?? clip.video,
          options: [
            AVURLAssetReferenceRestrictionsKey: AVAssetReferenceRestrictions.forbidAll.rawValue
          ])
        guard let audio = asset.tracks(withMediaType: .audio).first else {
          return []
        }
        let reader = try AVAssetReader(asset: asset)
        let output = AVAssetReaderTrackOutput(
          track: audio,
          outputSettings: [
            AVFormatIDKey: kAudioFormatLinearPCM, AVSampleRateKey: 16000,
            AVNumberOfChannelsKey: 1, AVLinearPCMBitDepthKey: 16,
            AVLinearPCMIsFloatKey: false, AVLinearPCMIsBigEndianKey: false,
            AVLinearPCMIsNonInterleaved: false,
          ])
        guard reader.canAdd(output) else { throw BusinessError("failed") }
        reader.add(output)
        guard reader.startReading() else { throw BusinessError("failed") }
        defer { reader.cancelReading() }
        let start = audio.timeRange.start.seconds
        guard start.isFinite, abs(start) <= 86400,
          let analyzer = phub_audio_open(VoiceModels.root.path, Int64(max(0, start) * 1000))
        else { throw BusinessError("failed") }
        defer { phub_audio_close(analyzer) }
        phub_audio_resume(analyzer, journal.handle)
        var consumed: Int64 = 0
        var pcm = [Int16](repeating: 0, count: 8000)
        while let sample = output.copyNextSampleBuffer() {
          guard let bytes = CMSampleBufferGetDataBuffer(sample) else {
            throw BusinessError("failed")
          }
          let size = CMBlockBufferGetDataLength(bytes)
          guard size > 0, size % 2 == 0 else { throw BusinessError("failed") }
          for offset in stride(from: 0, to: size, by: 16000) {
            guard status.active else { throw BusinessError("cancelled") }
            let n = min(16000, size - offset)
            let ok = pcm.withUnsafeMutableBytes { raw in
              CMBlockBufferCopyDataBytes(
                bytes, atOffset: offset, dataLength: n,
                destination: raw.baseAddress!) == noErr
            }
            guard ok, phub_audio_push(analyzer, pcm, Int32(n / 2)) == 1 else {
              throw BusinessError("failed")
            }
            consumed += Int64(n / 2)
            lock.lock()
            progress =
              min(
                99, (frames ? 30 : 0) + Int(consumed * (frames ? 69 : 99) / (duration * 16)))
              / (hasExternal ? 2 : 1)
            lock.unlock()
          }
        }
        let bins = min(4096, max(1, Int(duration / 500)))
        var values = [Float](repeating: 0, count: 3 * bins)
        guard reader.status == .completed,
          phub_audio_finish(analyzer, duration, &values, Int32(bins)) == 1
        else {
          throw BusinessError("failed")
        }
        return (0..<3).map { Array(values[($0 * bins)..<(($0 + 1) * bins)]) }
      }
    #endif
    private func begin(_ clip: Clip, duration: Int64, ids: [String]) throws -> Journal {
      lock.lock()
      defer { lock.unlock() }
      guard !stopped else { throw BusinessError("cancelled") }
      return try Journal(clip, sound: sound, ids: ids, duration: duration, resume: resume)
    }
    private func digests(_ hooks: [Hook]) -> [String] {
      hooks.map(\.id) + (frames ? [AppleVideos.brightnessID] : [])
    }
    func validateResume(_ clip: Clip, hooks: [Hook]) throws {
      let ids = digests(hooks)
      // A read-only lookup first avoids creating a journal for a missing
      // checkpoint. Native open also checks exact duration and file identity.
      guard let plan = Journal.pending(clip), plan["sound"] as? Bool == sound,
            plan["plugins"] as? [String] == ids.sorted() else { throw BusinessError("invalid") }
      _ = try begin(clip, duration: clip.analysisSource().1, ids: ids)
    }
    func run(_ clip: Clip, hooks: [Hook], reuseStamp: String?) {
      do {
        guard status.active else { return }
        let revision = try clip.revision()
        let old = clip.trace()
        let (asset, duration) = try clip.analysisSource()
        if let reuseStamp {
          guard !sound, MediaRevision.file(clip.track) == reuseStamp,
                clip.canReuseAudio(old, duration: duration) else { throw BusinessError("invalid") }
        }
        let journal = try begin(clip, duration: duration, ids: digests(hooks))
        let needsNotes = hooks.contains { !$0.inputs.isEmpty }
        let notes = needsNotes ? try VideoNotes.read(clip.notes, revision: revision) : nil
        let timeline = notes.map { MediaTimeline(duration: Int(duration), notes: $0, trace: nil) }
        let count = frames ? max(1, Int((duration + 9999) / 10000)) : 0
        let generator = AVAssetImageGenerator(asset: asset)
        generator.maximumSize = CGSize(width: 96, height: 96)
        generator.appliesPreferredTrackTransform = true
        var values = [Double]()
        var labels = [String: String]()
        for i in 0..<count {
          guard status.active else { return }
          let value = try autoreleasepool { () throws -> Double in
            let ms = Int64(i) * duration / Int64(count)
            if let cached = try journal.read(0, ms) { return cached.0 }
            let frame = try AppleVideos.sample(generator, from: ms, until: Int64(i + 1) * duration / Int64(count))
            let value = try AppleVideos.brightness(frame)
            try journal.append(0, ms, value)
            return value
          }
          values.append(value)
          if value < 0.2 { labels[String(i)] = "暗场" }
          lock.lock()
          progress = (i + 1) * (sound ? 30 : 99) / count / (hasExternal ? 2 : 1)
          lock.unlock()
        }
        var result: Row = ["values": values, "labels": labels, "duration": duration, "mediaRevision": revision]
        #if canImport(PHubSpeech)
          if sound {
            let prior = old?["eventSlot"] as? Int
            let slot = prior == 0 ? 1 : 0
            try beginEvents(journal, slot: slot)
            let curves = try soundTracks(clip, duration: duration, journal: journal)
            if !curves.isEmpty {
              guard phub_events_seal(journal.handle) == 1 else {
                throw BusinessError("storage_error")
              }
              result["eventSlot"] = slot
              result["audioCurves"] = curves
            }
          }
        #endif
        #if PHUB_VIDEO_HOOKS
          let cachedAudio = reuseStamp == nil ? [] : (old?["audioCurves"] as? [[Double]])?.map { $0.map(Float.init) } ?? []
          var tracks = [Row]()
          var failed = [String]()
          for (index, hook) in hooks.enumerated() {
            do {
              let track = try hook.run(
                generator, duration: duration, audio: (result["audioCurves"] as? [[Float]]) ?? cachedAudio,
                timeline: timeline, journal: journal, track: index + 1
              ) { percent in
                self.lock.lock()
                defer { self.lock.unlock() }
                guard !self.stopped else { throw BusinessError("cancelled") }
                self.progress = 50 + (100 * index + percent) * 49 / (100 * hooks.count)
              }
              tracks.append(track)
            } catch {
              guard status.active else { return }
              failed.append(hook.id)
            }
          }
          if !tracks.isEmpty { result["extensions"] = tracks }
          if !failed.isEmpty { result["failedHooks"] = failed }
        #endif
        guard !values.isEmpty || result["audioCurves"] != nil || result["extensions"] != nil
        else { throw BusinessError("failed") }
        let publishingAudio = result["eventSlot"] != nil
        if let old, old["duration"] as? Int == Int(duration) {
          if !frames { result["values"] = old["values"]; result["labels"] = old["labels"] }
          if !sound {
            result["audioCurves"] = old["audioCurves"]
            result["audioRevision"] = old["audioRevision"]
            result["eventSlot"] = old["eventSlot"]
          }
          var merged = result["extensions"] as? [Row] ?? []
          let replaced = Set(merged.flatMap { [$0["id"] as? String, $0["producer"] as? String].compactMap { $0 } })
          for item in old["extensions"] as? [Row] ?? [] where !replaced.contains(item["id"] as? String ?? "") && !replaced.contains(item["producer"] as? String ?? "") {
            merged.append(item)
          }
          guard merged.count <= 32 else { throw BusinessError("invalid") }
          if !merged.isEmpty { result["extensions"] = merged }
        }
        let bytes = try JSONSerialization.data(withJSONObject: result)
        guard bytes.count < 16 * 1024 * 1024 else { throw BusinessError("invalid") }
        guard revision == (try clip.revision()), reuseStamp == nil || MediaRevision.file(clip.track) == reuseStamp
        else { throw BusinessError("invalid") }
        try publish(
          bytes, to: clip.track, journal: journal, audio: publishingAudio,
          clear: result["failedHooks"] == nil ? clip.partial : nil)
      } catch {
        lock.lock()
        failure = true
        lock.unlock()
      }
    }
    private func publish(_ data: Data, to url: URL, journal: Journal, audio: Bool, clear: URL?)
      throws
    {
      lock.lock()
      defer { lock.unlock() }
      guard !stopped else { return }
      try data.write(to: url, options: .atomic)
      #if canImport(PHubSpeech)
        if audio { phub_events_commit(journal.handle, 1) }
      #endif
      if let clear { try? FileManager.default.removeItem(at: clear) }
      progress = 100
    }
  }
  private var analysis: Analysis?
  private let analysisQueue = DispatchQueue(label: "phub.video.analysis", qos: .utility)
  func stopAnalysis() {
    analysis?.cancel()
    analysis = nil
  }

  private struct Clip {
    let folder: URL
    let video: URL
    let audio: URL?
    let date: Date
    let bytes: Int
    var key: String { folder.lastPathComponent }

    var partial: URL { URL(fileURLWithPath: video.path + ".analysis-partial") }
    var notes: URL { folder.appendingPathComponent("prep.json") }
    var track: URL { folder.appendingPathComponent(AppleVideos.brightnessID + ".track") }
    func revision() throws -> String { try MediaRevision.key(video, audio) }
    func analysisSource() throws -> (AVURLAsset, Int64) {
      let asset = AVURLAsset(url: video, options: [
        AVURLAssetReferenceRestrictionsKey: AVAssetReferenceRestrictions.forbidAll.rawValue
      ])
      let seconds = asset.duration.seconds
      guard seconds.isFinite, (0.001...86400).contains(seconds) else { throw BusinessError("invalid") }
      return (asset, Int64(seconds * 1000))
    }
    func timeline(revision: String) throws -> LoadedTimeline {
      let notes = try? VideoNotes.read(self.notes, revision: revision)
      let trace = trace()
      let duration: Int
      if let known = trace?["duration"] as? Int ?? notes?.durationMs {
        duration = known
      } else {
        let source = AVURLAsset(url: video, options: [AVURLAssetReferenceRestrictionsKey: AVAssetReferenceRestrictions.forbidAll.rawValue])
        let seconds = source.duration.seconds
        guard seconds.isFinite, seconds > 0, seconds <= 86_400 else { throw BusinessError("invalid") }
        duration = Int(seconds * 1000)
      }
      return (notes, MediaTimeline(duration: duration, notes: notes, trace: trace))
    }
    func trace() -> Row? {
      guard let attrs = try? FileManager.default.attributesOfItem(atPath: track.path),
        attrs[.type] as? FileAttributeType == .typeRegular, let length = attrs[.size] as? Int,
        length < 16 * 1024 * 1024,
        let data = try? Data(contentsOf: track),
        let row = try? JSONSerialization.jsonObject(with: data) as? Row,
        let values = row["values"] as? [Double], values.count <= 8640,
        values.allSatisfy({ (0...1).contains($0) }), let duration = row["duration"] as? Int,
        (1...86_400_000).contains(duration)
      else { return nil }
      if let saved = row["mediaRevision"] as? String, (try? revision()) != saved { return nil }
      var result: Row = ["duration": duration, "values": values]
      result["mediaRevision"] = row["mediaRevision"] as? String
      result["labels"] = row["labels"] as? [String: String]
      if let curves = row["audioCurves"] as? [[NSNumber]], curves.count == 3,
        curves.allSatisfy({
          $0.count == min(4096, max(1, duration / 500)) &&
            $0.allSatisfy { CFGetTypeID($0) != CFBooleanGetTypeID() && (0...1).contains($0.doubleValue) }
        })
      {
        result["audioCurves"] = curves.map { $0.map(\.doubleValue) }
        // A brightness-only write must not upgrade unverified legacy audio
        // just because the newly sampled brightness has a media revision.
        result["audioRevision"] = (row["audioRevision"] ?? row["mediaRevision"]) as? String ?? ""
        result["eventSlot"] = row["eventSlot"] as? Int
      }
      if let tracks = row["extensions"] as? [Row], tracks.count <= 32 {
        let external = tracks.compactMap { item -> Row? in
          guard let id = item["id"] as? String, id.count == 64, id.allSatisfy({ $0.isHexDigit }),
            let name = item["name"] as? String, (1...32).contains(name.utf16.count),
            let samples = item["values"] as? [Double], samples.count <= 10000,
            !samples.isEmpty || (item["annotations"] as? [Row])?.count ?? 10001 <= 10000,
            (item["producer"] as? String)?.hasPrefix("builtin.") != true,
            samples.allSatisfy({ (0...1).contains($0) })
          else { return nil }
          return item
        }
        if !external.isEmpty { result["extensions"] = external }
      }
      guard !values.isEmpty || result["audioCurves"] != nil || result["extensions"] != nil else { return nil }
      if let ids = row["failedHooks"] as? [String], ids.count <= 32,
        ids.allSatisfy({ $0.count == 64 && $0.allSatisfy({ $0.isHexDigit }) })
      {
        result["failedHooks"] = ids
      }
      return result
    }
    func canReuseAudio(_ trace: Row?, duration: Int64? = nil) -> Bool {
      // trace() already checked the current media identity and all samples.
      guard let trace, trace["audioCurves"] != nil, let saved = trace["mediaRevision"] as? String,
            trace["audioRevision"] as? String == saved,
            let actual = duration ?? (try? analysisSource().1) else { return false }
      return trace["duration"] as? Int == Int(actual)
    }
    func traceSummary() -> Row {
      guard let trace = trace() else { return [:] }
      var summary: Row = [
        "sound": trace["audioCurves"] != nil,
        "audioReusable": canReuseAudio(trace),
        "frames": !(trace["values"] as? [Double] ?? []).isEmpty,
      ]
      summary["extensions"] = (trace["extensions"] as? [Row] ?? []).map { item in
        item.filter { ["id", "producer", "name"].contains($0.key) }
      }
      summary["failedHooks"] = trace["failedHooks"]
      return summary
    }

    func remove(_ producer: String) throws {
      let files = FileManager.default
      if producer == MediaTimeline.preparation {
        try files.removeItem(at: notes)
        return
      }
      guard var row = trace() else { throw BusinessError("invalid") }
      switch producer {
      case MediaTimeline.brightness, AppleVideos.brightnessID:
        guard !(row["values"] as? [Double] ?? []).isEmpty else { throw BusinessError("invalid") }
        row["values"] = [Double]()
        row.removeValue(forKey: "labels")
      case MediaTimeline.audio:
        guard row.removeValue(forKey: "audioCurves") != nil else { throw BusinessError("invalid") }
        row.removeValue(forKey: "eventSlot")
        row.removeValue(forKey: "audioRevision")
      default:
        var extensions = row["extensions"] as? [Row] ?? []
        let count = extensions.count
        extensions.removeAll { $0["producer"] as? String == producer || $0["id"] as? String == producer }
        guard count > extensions.count else { throw BusinessError("invalid") }
        row["extensions"] = extensions.isEmpty ? nil : extensions
      }
      if (row["values"] as? [Double] ?? []).isEmpty && row["audioCurves"] == nil && row["extensions"] == nil {
        try files.removeItem(at: track)
      } else {
        try JSONSerialization.data(withJSONObject: row).write(to: track, options: .atomic)
      }
      if producer == MediaTimeline.audio {
        for slot in 0...1 { try? files.removeItem(at: URL(fileURLWithPath: video.path + ".events-\(slot).jsonl")) }
      }
      if let plan = Journal.pending(self) {
        let digests = plan["plugins"] as? [String] ?? []
        if producer == MediaTimeline.audio && plan["sound"] as? Bool == true ||
           digests.contains(producer == MediaTimeline.brightness ? AppleVideos.brightnessID : producer) {
          try? files.removeItem(at: partial)
        }
      }
    }

    func asset() throws -> AVAsset {
      let options = [
        AVURLAssetReferenceRestrictionsKey: AVAssetReferenceRestrictions.forbidAll.rawValue
      ]
      let picture = AVURLAsset(url: video, options: options)
      guard let v = picture.tracks(withMediaType: .video).first else {
        throw BusinessError("invalid")
      }
      guard let audio else { return picture }
      let sound = AVURLAsset(url: audio, options: options)
      let timeline = AVMutableComposition()
      guard let a = sound.tracks(withMediaType: .audio).first,
        let videoTrack = timeline.addMutableTrack(
          withMediaType: .video, preferredTrackID: kCMPersistentTrackID_Invalid),
        let audioTrack = timeline.addMutableTrack(
          withMediaType: .audio, preferredTrackID: kCMPersistentTrackID_Invalid)
      else { throw BusinessError("invalid") }
      let time = v.timeRange.intersection(a.timeRange)
      guard time.isValid, time.duration.isNumeric, time.duration.seconds > 0 else {
        throw BusinessError("invalid")
      }
      try videoTrack.insertTimeRange(time, of: v, at: .zero)
      try audioTrack.insertTimeRange(time, of: a, at: .zero)
      videoTrack.preferredTransform = v.preferredTransform
      return timeline
    }
  }

  private static func clips(_ owner: String, matching key: String? = nil) throws -> [Clip] {
    let files = FileManager.default
    guard owner.utf8.count == 64, owner.allSatisfy({ $0.isHexDigit }) else {
      throw BusinessError("invalid")
    }
    let root = files.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
      .appendingPathComponent("PHub/Videos-v1").appendingPathComponent(owner)
    if !files.fileExists(atPath: root.path) { return [] }
    func attributes(_ url: URL, _ type: FileAttributeType) -> [FileAttributeKey: Any]? {
      guard let info = try? files.attributesOfItem(atPath: url.path),
        info[.type] as? FileAttributeType == type
      else { return nil }
      return info
    }
    guard attributes(root, .typeDirectory) != nil else { throw BusinessError("storage_error") }
    let entries: [URL]
    if let key {
      guard UUID(uuidString: key)?.uuidString == key else { throw BusinessError("invalid") }
      entries = [root.appendingPathComponent(key, isDirectory: true)]
    } else {
      entries = try files.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)
    }
    return entries.compactMap { folder -> Clip? in
      let name = folder.lastPathComponent
      let video = folder.appendingPathComponent("video.mp4")
      let audio = folder.appendingPathComponent("audio.m4a")
      guard UUID(uuidString: name)?.uuidString == name,
        let info = attributes(folder, .typeDirectory),
        let media = attributes(video, .typeRegular),
        let date = media[.modificationDate] as? Date ?? info[.creationDate] as? Date,
        let size = media[.size] as? Int, size > 0
      else { return nil }
      let sound = attributes(audio, .typeRegular)?[.size] as? Int
      if files.fileExists(atPath: audio.path) && (sound ?? 0) <= 0 { return nil }
      return Clip(
        folder: folder, video: video, audio: sound == nil ? nil : audio, date: date,
        bytes: size + (sound ?? 0))
    }.sorted { $0.date > $1.date }
  }

  private static func modelState(_ id: String) -> Row? {
    #if canImport(PHubSpeech)
      let model = phub_voice_state(VoiceModels.root.path, id)
      if model.enabled != 0 {
        return [
          "installed": model.installed != 0, "downloading": model.downloading != 0,
          "percent": Int(model.percent), "failed": model.failed != 0,
        ]
      }
    #endif
    return nil
  }

  private static func descriptors(_ hooks: [Hook], audio: Bool) -> [Row] {
    func builtin(_ id: String, _ outputs: [String], _ grant: String, _ enabled: Bool) -> Row {
      ["id": id, "digest": id == MediaTimeline.brightness ? brightnessID : id, "name": MediaTimeline.names[id]!,
       "version": "1", "bundled": true, "enabled": enabled, "inputs": [String](), "grant": grant,
       "outputs": outputs.map(MediaTimeline.spec), "audio": false, "requires": [String]()]
    }
    return [
      builtin(MediaTimeline.preparation, MediaTimeline.noteIDs, "ASR、关键帧和大模型", VideoPreparation.supported),
      builtin(MediaTimeline.audio, MediaTimeline.audioIDs, "音轨", audio),
      builtin(MediaTimeline.brightness, ["brightness"], "缩略图", true)
    ] + hooks.map(\.descriptor)
  }

  private func hooks(_ owner: String, refresh: Bool) throws -> [Hook] {
    if !refresh, let (cached, entries) = cachedHooks, cached == owner { return entries }
    let all = try Hook.list(owner)
    var seen = Set<String>()
    let unique = all.filter { seen.insert($0.producer).inserted }
    cachedHooks = (owner, unique)
    return unique
  }

  private static func flag(_ raw: Any?) -> Bool? {
    guard let number = raw as? NSNumber, CFGetTypeID(number) == CFBooleanGetTypeID() else { return nil }
    return number.boolValue
  }

  // Read only the active worker. A combined submission has a queued local
  // job even while preparation is running, so the preparation stage wins.
  private func progress(_ request: Row, owner: String) -> Row? {
    guard request.count == 3, let key = request["id"] as? String,
          let token = request["jobId"] as? String, let preparing = Self.flag(request["preparing"])
    else { return nil }
    if let prep = preparation, prep.key == key, prep.ticket?.owner == owner, prep.ticket?.id == token {
      guard prep !== cancellingPreparation else { return nil }
      let state = prep.state(for: key)
      if let stage = state["stage"] as? String {
        guard preparing, !stage.isEmpty else { return nil }
        return ["id": key, "jobId": token, "stage": stage]
      }
      if state["error"] != nil { return nil }
    }
    guard !preparing, let job = analysis, job.key == key, job.ticket.owner == owner,
          job.ticket.id == token else { return nil }
    let status = job.status
    guard status.active, (0...99).contains(status.percent) else { return nil }
    return ["id": key, "jobId": token, "percent": status.percent]
  }

  private func cancel(_ action: String, key: String, owner: String, token: String?) -> Bool {
    func permits(_ ticket: AnalysisTicket, legacy: String) -> Bool {
      guard ticket.owner == owner else { return false }
      var input: Row = ["action":action, "job":ticket.id, "active":true, "id":key, "current":key,
                        "stage":legacy == "cancelPrep" ? "prepare" : "analysis", "unified":ticket.unified]
      input["jobId"] = token
      return (try? BundledRig.host("videoJob",input))?["allow"] as? Bool == true
    }
    var matched = false
    if let prep = preparation, prep.key == key, prep.active, let ticket = prep.ticket,
       permits(ticket, legacy: "cancelPrep") {
      cancellingPreparation = prep
      prep.cancel()
      matched = true
    }
    if let job = analysis, job.key == key, job.status.active, permits(job.ticket, legacy: "cancelAnalysis") {
      stopAnalysis()
      matched = true
    }
    return matched
  }

  func handle(
    _ args: Row, owner: String, presenter: Presenter?, authorize: @escaping AppleMediaPlayer.Authorization,
    pick: @escaping MacAccount.PickPhoto, current: @escaping () -> Bool,
    command: @escaping Command, done: @escaping (Result<Row, BusinessError>) -> Void
  ) {
    guard var action = args["action"] as? String, current() else {
      return done(.failure(BusinessError("invalid")))
    }
    if args["authorizedSourceId"] != nil {
      return attach(args, owner: owner, current: current, command: command, done: done)
    }
    if action == "read", let request = args["progressOnly"] as? Row,
       let update = progress(request, owner: owner) {
      return done(.success(["progress": update]))
    }
    if ["events", "watch", "command", "close"].contains(action) {
      do {
        if let online {
          return try controlOnline(online, action, args: args, owner: owner, current: current, command: command, done: done)
        }
        done(.success(try control(action, args: args, owner: owner)))
      }
      catch { done(.failure(error as? BusinessError ?? BusinessError("invalid"))) }
      return
    }
    if ["open", "play", "playPrepared"].contains(action) {
      return open(args, owner: owner, presenter: presenter, current: current, authorize: authorize, done: done)
    }
    if action == "listTracks" || action == "preview" {
      let preview = action == "preview"
      let initial = epoch
      io.async {
        do {
          guard let key = args["id"] as? String, let clip = try Self.clips(owner, matching: key).first
          else { throw BusinessError("invalid") }
          let (_, timeline) = try self.timeline(clip)
          let result: Row = preview ? try timeline.preview(args) : [
            "tracks": timeline.tracks.map(\.descriptor), "durationMs": timeline.duration
          ]
          DispatchQueue.main.async {
            done(initial == self.epoch && current() ? .success(result) : .failure(BusinessError("account_changed")))
          }
        } catch { DispatchQueue.main.async { done(.failure(BusinessError("invalid"))) } }
      }
      return
    }
    if action == "inspect" || action == "inspection" {
      guard let key = args["id"] as? String, UUID(uuidString:key)?.uuidString == key else {
        return done(.failure(BusinessError("invalid")))
      }
      command(action,key) { row in
        guard current(), let row else { return done(.failure(BusinessError("unavailable"))) }
        done(.success(row))
      }
      return
    }
    #if PHUB_VIDEO_HOOKS
      if action == "import" || action == "uninstall" {
        let install = action == "import"
        let id = args["id"] as? String
        if analysis?.status.active == true { return done(.failure(BusinessError("busy"))) }
        let update: (URL?) -> Void = { [weak self] url in
          guard let self, current() else { return done(.failure(BusinessError("account_changed"))) }
          self.io.async {
            do {
              self.cachedHooks = nil
              if install {
                if let url { try Hook.install(url, owner: owner) }
              } else {
                guard let hook = try Hook.list(owner).first(where: { $0.id == id }) else {
                  throw BusinessError("invalid")
                }
                try FileManager.default.removeItem(at: hook.file)
              }
              DispatchQueue.main.async {
                self.handle(
                  ["action": "read"], owner: owner, presenter: presenter, authorize: authorize,
                  pick: pick, current: current, command: command, done: done)
              }
            } catch {
              DispatchQueue.main.async { done(.failure(BusinessError("invalid"))) }
            }
          }
        }
        if install { pick(update) } else { update(nil) }
        return
      }
    #endif
    #if canImport(PHubSpeech)
      if ["audioInstall", "audioCancel", "speechInstall", "speechCancel"].contains(action) {
        let speech = action.hasPrefix("speech")
        guard !speech || VideoPreparation.supported else { return done(.failure(BusinessError("unavailable"))) }
        do { try VoiceModels.download(speech ? "VIDEO_ASR" : "VIDEO_AUDIO", cancel: action.hasSuffix("Cancel")) } catch {
          return done(.failure(BusinessError("failed")))
        }
        action = "read"
      }
    #endif
    guard
      [
        "read", "download", "pause", "resume", "play", "delete", "discard", "redo", "analysis",
        "cancelAnalysis", "prepare", "cancelPrep", "deletePrep", "playPrepared",
        "analyze", "cancel", "removeTrack",
      ].contains(action)
    else { return done(.failure(BusinessError("unavailable"))) }
    let key = args["id"] as? String ?? ""
    guard action == "read" || UUID(uuidString: key)?.uuidString == key else {
      return done(.failure(BusinessError("invalid")))
    }
    guard let (roles, endpoint) = authorize() else { return done(.failure(BusinessError("unavailable"))) }
    let audioModel = Self.modelState("VIDEO_AUDIO")
    let speechModel = Self.modelState("VIDEO_ASR")
    let unified = action == "analyze"
    let ids = args["selected"] as? [String] ?? []
    let prepare = action == "prepare" || unified && ids.contains(MediaTimeline.preparation)
    let sound = unified ? ids.contains(MediaTimeline.audio) : args["sound"] as? Bool == true
    let selection = unified ? ids.filter { ![MediaTimeline.preparation, MediaTimeline.audio].contains($0) }
      .map { $0 == MediaTimeline.brightness ? Self.brightnessID : $0 } : (args["plugins"] as? [String] ?? [])
    let frames = selection.contains(Self.brightnessID)
    let resume = unified ? Self.flag(args["restart"]) == false : Self.flag(args["continueAnalysis"]) == true
    let bindings = args["selectedDigests"] as? [String: String]
    let reuseAudio = unified && Self.flag(args["reuseAudio"]) == true
    let analyze = action == "redo" || unified && (sound || !selection.isEmpty)
    let deleting = ["delete", "deletePrep", "removeTrack", "analysis"].contains(action)
    if unified {
      guard !ids.isEmpty, Set(ids).count == ids.count, ids.count <= 35,
            args["restart"] == nil || Self.flag(args["restart"]) != nil,
            args["reuseAudio"] == nil || Self.flag(args["reuseAudio"]) != nil,
            !reuseAudio || !sound,
            args["selectedDigests"] == nil || bindings != nil,
            !resume || (!prepare && args["destination"] == nil && args["asrDir"] == nil)
      else { return done(.failure(BusinessError("invalid"))) }
    }
    if prepare {
      guard VideoPreparation.supported, let endpoint, args["destination"] as? String == endpoint.videoDestination,
            let path = args["asrDir"] as? String else { return done(.failure(BusinessError("invalid"))) }
      let dir = URL(fileURLWithPath: path).resolvingSymlinksInPath().standardizedFileURL
      let temp = FileManager.default.temporaryDirectory.resolvingSymlinksInPath().standardizedFileURL
      guard dir.deletingLastPathComponent().path == temp.path, dir.lastPathComponent.hasPrefix("phub-asr-"),
            (try? dir.resourceValues(forKeys: [.isDirectoryKey]).isDirectory) == true else {
        return done(.failure(BusinessError("invalid")))
      }
    }
    if analyze {
      guard unified || Self.flag(args["sound"]) != nil && args["plugins"] is [String] &&
              (args["continueAnalysis"] == nil || Self.flag(args["continueAnalysis"]) != nil),
            Set(selection).count == selection.count, !selection.isEmpty || sound,
            !sound || audioModel?["installed"] as? Bool == true
      else { return done(.failure(BusinessError("invalid"))) }
    }
    if action == "cancel" || action == "cancelPrep" || action == "cancelAnalysis" {
      guard args["jobId"] == nil || args["jobId"] is String,
            cancel(action, key: key, owner: owner, token: args["jobId"] as? String)
      else { return done(.failure(BusinessError("invalid"))) }
    }
    if prepare || analyze || deleting {
      guard preparation?.active != true, analysis?.status.active != true else { return done(.failure(BusinessError("busy"))) }
      if deleting && playback?.key == key { playback?.close() }
      if preparation?.key == key && deleting { preparation = nil }
      if analysis?.key == key && deleting { stopAnalysis() }
    }
    let initial = epoch
    let generation = preparationEpoch
    let op = (prepare || analyze || deleting || action.hasPrefix("cancel")) ? "read" : action
    let restricted = op == "download" && args["wifi"] as? Bool == true
    command(restricted ? "downloadUnmetered" : op, key) { [weak self, action] live in
      guard let self, initial == self.epoch, current() else {
        return done(.failure(BusinessError("account_changed")))
      }
      guard let live else { return done(.failure(BusinessError("unavailable"))) }
      let ticket: AnalysisTicket?
      if prepare || analyze {
        let input: Row = ["id":key, "busy":self.analysis?.status.active == true || self.preparation?.active == true,
                          "prepare":prepare, "analyze":analyze, "resume":resume, "mailbox":args["asrDir"] != nil]
        guard args["jobId"] == nil, prepare || args["destination"] == nil,
              let plan = try? BundledRig.host("videoBegin",input)
        else { return done(.failure(BusinessError("invalid"))) }
        guard let id = plan["jobId"] as? String else { return done(.failure(BusinessError("busy"))) }
        ticket = AnalysisTicket(id: id, owner: owner, unified: unified)
      } else {
        if deleting && (self.analysis?.status.active == true || self.preparation?.active == true) {
          return done(.failure(BusinessError("busy")))
        }
        ticket = nil
      }
      if let ticket, prepare, let endpoint, let path = args["asrDir"] as? String {
        guard generation == self.preparationEpoch, authorize()?.endpoint?.videoDestination == endpoint.videoDestination else {
          return done(.failure(BusinessError("invalid")))
        }
        self.preparation = VideoPreparation(key, endpoint: endpoint, search: RigSearch(owner), ticket: ticket)
        self.preparation?.asrDirectory = URL(fileURLWithPath: path)
        if !analyze, self.analysis?.key == key { self.analysis = nil }
      }
      if let ticket, analyze {
        if !prepare, self.preparation?.key == key { self.preparation = nil }
        self.analysis = Analysis(ticket: ticket, key: key, sound: sound, frames: frames, selected: selection, resume: resume)
      }
      let job = self.analysis?.ticket.owner == owner ? self.analysis : nil
      let prep = self.preparation?.ticket?.owner == owner ? self.preparation : nil
      self.io.async {
        do {
          let available = try self.hooks(owner, refresh: analyze)
          let selected = available.filter { selection.contains($0.producer) || (!unified && selection.contains($0.id)) }
          if analyze || unified {
            guard selected.count + (frames ? 1 : 0) == selection.count,
              sound || selected.contains(where: { $0.readsAudio }) == reuseAudio
            else { throw BusinessError("invalid") }
            if unified, let bindings {
              guard bindings.count == selected.count,
                    selected.allSatisfy({ bindings[$0.producer] == $0.id })
              else { throw BusinessError("invalid") }
            }
          }
          var items = try Self.clips(owner)
          if deleting || prepare || analyze {
            guard let index = items.firstIndex(where: { $0.key == key }) else {
              throw BusinessError("invalid")
            }
            let clip = items[index]
            if deleting, self.cachedTimeline?.0.folder == clip.folder { self.cachedTimeline = nil }
            if prepare || analyze {
              // Validate before starting any phase, including AI preparation.
              // Recheck the same file on the worker and just before publishing.
              let reuseStamp: String?
              if reuseAudio {
                guard let stamp = MediaRevision.file(clip.track), clip.canReuseAudio(clip.trace()),
                      stamp == MediaRevision.file(clip.track) else { throw BusinessError("invalid") }
                reuseStamp = stamp
              } else { reuseStamp = nil }
              if !prepare, selected.contains(where: { !$0.inputs.isEmpty }) {
                _ = try VideoNotes.read(clip.notes, revision: clip.revision())
              }
              if resume, analyze {
                guard let job else { throw BusinessError("invalid") }
                try job.validateResume(clip, hooks: selected)
              }
              self.analysisQueue.async {
                if prepare, let prep {
                  prep.run(video: clip.video, audio: clip.audio, output: clip.notes, command: command)
                  if prep.state(for: key)["error"] != nil {
                    if analyze { job?.cancel() }
                    return
                  }
                }
                if analyze { job?.run(clip, hooks: selected, reuseStamp: reuseStamp) }
              }
            } else if action == "deletePrep" || action == "removeTrack" {
              let producer = action == "deletePrep" ? MediaTimeline.preparation : args["producer"] as? String ?? ""
              try clip.remove(producer)
            } else if action == "analysis" {
              for file in [
                clip.track, clip.partial,
                URL(fileURLWithPath: clip.video.path + ".events-0.jsonl"),
                URL(fileURLWithPath: clip.video.path + ".events-1.jsonl"),
              ]
              where FileManager.default.fileExists(atPath: file.path) {
                try FileManager.default.removeItem(at: file)
              }
            } else if action == "delete" {
              try FileManager.default.removeItem(at: items.remove(at: index).folder)
            }
          }
          // Sample the job before reading its files. The worker publishes the track atomically
          // before marking itself idle. A snapshot with old tracks must request another poll.
          let jobStatus = job?.status
          let busy = jobStatus?.active == true || prep?.active == true
          let formatter = DateFormatter()
          formatter.dateFormat = "yyyy-MM-dd HH:mm:ss"
          var rows: [Row] = []
          for transfer in (live["jobs"] as? [Row] ?? []).prefix(8) {
            guard let id = transfer["id"] as? String, UUID(uuidString: id)?.uuidString == id,
              let active = transfer["active"] as? Bool, let bytes = transfer["bytes"] as? Int,
              let percent = transfer["percent"] as? Int,
              !items.contains(where: { $0.key == id })
            else { continue }
            rows.append([
              "id": id, "title": "视频下载 \(id.prefix(6))", "active": active, "local": false,
              "bytes": bytes, "percent": percent, "tracks": 0, "sound": false,
              "plugins": [String](),
              "state": transfer["waitingNetwork"] as? Bool == true ? "等待非计费网络" : transfer["queued"] as? Bool == true
                ? "等待下载" : active ? "下载中" : transfer["failed"] as? Bool == true ? "下载失败" : "已暂停",
            ])
          }
          for item in items {
            let revision = try item.revision()
            let trace = self.summary(item.track, revision: revision, load: item.traceSummary)
            let status = item.key == job?.key ? jobStatus : nil
            var state = prep?.state(for: item.key) ?? [:]
            state.merge(self.summary(item.notes, revision: revision) {
              (try? VideoNotes.read(item.notes, revision: revision).summary) ?? ["error": "备课文件无法读取，请重新生成"]
            }) { original, _ in original }
            let preparing = state["stage"] != nil
            let active = status?.active == true || preparing
            let hasAudio = trace["sound"] as? Bool == true
            let hasFrames = trace["frames"] as? Bool == true
            let external = trace["extensions"] as? [Row] ?? []
            let previous = (hasFrames ? [Self.brightnessID] : []) + external.compactMap { $0["id"] as? String }
            var producers: [Any] = []
            let prepared = state["ready"] as? Bool == true
            if prepared { producers.append(MediaTimeline.preparation) }
            if hasAudio { producers.append(MediaTimeline.audio) }
            if hasFrames { producers.append(MediaTimeline.brightness) }
            for ext in external {
              guard let digest = ext["id"] as? String, let name = ext["name"] as? String else { continue }
              producers.append(["id": ext["producer"] as? String ?? digest, "name": name])
            }
            let background = item.folder.appendingPathComponent("background.json")
            let details = self.summary(background, revision: revision) {
              guard let attrs = try? FileManager.default.attributesOfItem(atPath: background.path),
                attrs[.type] as? FileAttributeType == .typeRegular, let n = attrs[.size] as? Int, n <= 16384,
                let data = try? Data(contentsOf: background),
                let info = try? JSONSerialization.jsonObject(with: data) as? Row,
                let title = (MediaMetadata.sanitize(info)["video"] as? Row)?["title"] as? String
              else { return [:] }
              return ["title":String(title.prefix(160))]
            }
            var row: Row = [
              "id": item.key, "title": details["title"] as? String ?? ("本地视频 · " + formatter.string(from: item.date)),
              "active": active, "analyzing": active, "local": true, "bytes": item.bytes,
              "percent": preparing ? -1 : status?.percent ?? 100,
              "tracks": previous.count + (hasAudio ? 3 : 0) + (prepared ? 3 : 0),
              "analysis": !trace.isEmpty, "resultSources": producers,
              "state": active ? "分析中" : status?.failed == true ? "分析失败" : item.audio == nil ? "已下载" : "已下载 · 音视频分轨",
              "sound": active ? (status?.active == true && job?.sound == true) : hasAudio,
              "plugins": active ? (status?.active == true ? job?.selected ?? [] : []) : previous
            ]
            if trace["audioReusable"] as? Bool == true { row["audioReusable"] = true }
            if active { row["jobId"] = preparing ? prep?.ticket?.id : job?.ticket.id }
            if status?.failed == true { row["error"] = "分析失败" }
            if !active, status?.failed != true, let failed = trace["failedHooks"] as? [String], !failed.isEmpty {
              row["state"] = "部分失败，其他轨道已保存"
              row["error"] = "部分扩展分析失败"
              row["plugins"] = previous + failed
            }
            if !active, let plan = Journal.pending(item) {
              row["analysisJournal"] = plan
            }
            if VideoPreparation.supported || !state.isEmpty { row["prep"] = state }
            rows.append(row)
          }
          let hook: Row = [
            "id": Self.brightnessID, "name": "画面亮度", "version": "1.0.0",
            "grant": "缩略图", "bundled": true, "audio": false,
          ]
          var data: Row = [
            "videos": rows, "hooks": [hook] + available.map { $0.meta }, "pageDownloads": true,
          ]
          #if PHUB_VIDEO_HOOKS
            data["extensions"] = true
          #endif
          data["mediaVersion"] = 2
          data["supportsAnalysisProgress"] = true
          if let source = live["authorizedSourceId"] as? String, UUID(uuidString: source)?.uuidString == source {
            data["authorizedSourceId"] = source
          }
          data["analysisExtensions"] = Self.descriptors(available, audio: audioModel != nil)
          if unified { data["jobId"] = ticket?.id }
          data["analysisBusy"] = busy
          data["audioModel"] = audioModel
          data["speechModel"] = speechModel
          data["watchRoles"] = roles.map { ["id": $0.id, "name": $0.name] }
          data["rigWatch"] = VideoPreparation.supported
          data["prepSupported"] = VideoPreparation.supported
          data["speechCached"] = VideoPreparation.cached
          data["destination"] = endpoint?.videoDestination
          data["queueFull"] = (live["jobs"] as? [Row] ?? []).count >= 8
          if let candidate = live["candidate"] as? String,
            UUID(uuidString: candidate)?.uuidString == candidate
          {
            data["candidate"] = candidate
            data["metaTool"] = live["metaTool"] as? Bool == true
            data["mediaTitle"] = live["mediaTitle"] as? String
            data["split"] = live["split"] as? Bool == true
          }
          DispatchQueue.main.async { [data] in
            guard initial == self.epoch, current() else {
              return done(.failure(BusinessError("account_changed")))
            }
            var data = data
            data["onPower"] = Self.onPower()
            data["networkConstraint"] = true
            done(.success(data))
          }
        } catch {
          DispatchQueue.main.async {
            if prepare, self.preparation === prep { prep?.cancel(); self.preparation = nil }
            if analyze, self.analysis === job { self.stopAnalysis() }
            done(.failure(error as? BusinessError ?? BusinessError("failed")))
          }
        }
      }
    }
  }
}
