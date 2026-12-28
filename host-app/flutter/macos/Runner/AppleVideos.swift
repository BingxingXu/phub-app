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
    private var panel: NSWindow?
    private var windowObserver: NSObjectProtocol?
  #else
    typealias Presenter = UIViewController
    private weak var screen: AVPlayerViewController?
  #endif
  private var preparation: VideoPreparation?
  private var captionObserver: Any?
  private var watchJob: VideoPreparation?
  private var watchInactive: NSObjectProtocol?
  private var watchJump: NSObjectProtocol?
  private var watchRate: NSKeyValueObservation?
  private func cancelWatch() {
    watchJob?.cancel()
    watchJob = nil
  }
  // Accessed only from the library queue, keyed by the scoped local file.
  private var summaries = [URL: (Date, Int, Row)]()
  private func summary(_ file: URL) -> Row {
    guard let attrs = try? FileManager.default.attributesOfItem(atPath: file.path),
      let modified = attrs[.modificationDate] as? Date, let size = attrs[.size] as? Int
    else {
      summaries[file] = nil
      return [:]
    }
    if let (date, n, row) = summaries[file], date == modified, size == n { return row }
    let value = (try? VideoNotes.read(file).summary) ?? ["error": "备课文件无法读取，请重新生成"]
    summaries[file] = (modified, size, value)
    return value
  }
  private var preparationEpoch = UUID()
  func stopPreparation() {
    preparationEpoch = UUID()
    preparation?.cancel()
    preparation = nil
  }
  private var player: AVPlayer?
  private var playing: String?
  private var epoch = UUID()
  private let io = DispatchQueue(label: "phub.video.library", qos: .userInitiated)

  func close() {
    epoch = UUID()
    stopPreparation()
    io.async { [weak self] in self?.summaries.removeAll() }
    cancelWatch()
    watchRate = nil
    if let watchJump { NotificationCenter.default.removeObserver(watchJump) }
    watchJump = nil
    if let watchInactive { NotificationCenter.default.removeObserver(watchInactive) }
    watchInactive = nil
    if let captionObserver {
      player?.removeTimeObserver(captionObserver)
      self.captionObserver = nil
    }
    stopAnalysis()
    player?.pause()
    player?.replaceCurrentItem(with: nil)
    player = nil
    playing = nil
    #if os(macOS)
      if let windowObserver {
        NotificationCenter.default.removeObserver(windowObserver)
        self.windowObserver = nil
      }
      panel?.close()
      panel = nil
    #else
      screen?.dismiss(animated: false)
      screen = nil
    #endif
  }

  private func captions(_ notes: VideoNotes?, _ endpoint: HostCustomModel?, _ persona: String?, _ search: RigSearch, _ playback: AVPlayer, _ container: AnyObject?) {
    guard let notes, let endpoint, let persona else { return }
    #if os(macOS)
      guard let view = container as? NSView else { return }
      let label = NSTextField(wrappingLabelWithString: "")
      label.drawsBackground = true
      label.alignment = .center
      label.textColor = .white
      label.backgroundColor = NSColor.black.withAlphaComponent(0.72)
      label.font = NSFont.systemFont(ofSize: 18)
    #else
      guard let view = container as? UIView else { return }
      let label = UILabel()
      label.textAlignment = .center
      label.numberOfLines = 4
      label.textColor = .white
      label.backgroundColor = UIColor.black.withAlphaComponent(0.72)
      label.font = UIFont.preferredFont(forTextStyle: .body)
    #endif
    label.translatesAutoresizingMaskIntoConstraints = false
    view.addSubview(label)
    NSLayoutConstraint.activate([
      label.widthAnchor.constraint(equalTo: view.widthAnchor, multiplier: 0.9),
      label.centerXAnchor.constraint(equalTo: view.centerXAnchor),
      label.bottomAnchor.constraint(equalTo: view.bottomAnchor, constant: -60),
    ])
    #if canImport(PHubSpeech)
      var next = 0
      var hideAt = 0
      var failed = false
      var history = [String]()
      func remember(_ text: String) {
        history.append(text)
        if history.count > 4 { history.removeFirst() }
      }
      label.isHidden = true
      #if os(macOS)
        let inactive = NSApplication.willResignActiveNotification
      #else
        let inactive = UIApplication.willResignActiveNotification
      #endif
      watchInactive = NotificationCenter.default.addObserver(
        forName: inactive, object: nil, queue: .main
      ) { [weak self, weak label] _ in
        self?.cancelWatch()
        label?.isHidden = true
      }
      watchJump = NotificationCenter.default.addObserver(
        forName: AVPlayerItem.timeJumpedNotification, object: playback.currentItem, queue: .main
      ) { [weak self, weak label] _ in
        self?.cancelWatch()
        next = 0
        history.removeAll()
        label?.isHidden = true
      }
      watchRate = playback.observe(\.rate, options: [.new]) { [weak self] player, _ in
        if player.rate == 0 {
          DispatchQueue.main.async { [weak self, weak player] in
            if let player, self?.player === player { self?.cancelWatch() }
          }
        }
      }
      captionObserver = playback.addPeriodicTimeObserver(
        forInterval: CMTime(value: 1, timescale: 3), queue: .main
      ) { [weak self, weak playback, weak label] time in
        guard let self, let playback, self.player === playback, playback.rate > 0,
          time.seconds.isFinite, (0...86400).contains(time.seconds) else { return }
        #if os(macOS)
          guard NSApp.isActive else { return }
        #else
          guard UIApplication.shared.applicationState == .active else { return }
        #endif
        let ms = Int(time.seconds * 1000)
        if ms >= hideAt { label?.isHidden = true }
        guard !failed, ms >= next, self.watchJob == nil else { return }
        let evidence = notes.evidence(ms)
        guard evidence.values.contains(where: { !$0.isEmpty }) else { return }
        next = ms + 30000
        let job = VideoPreparation("watch", endpoint: endpoint, search: search)
        self.watchJob = job
        DispatchQueue.global(qos: .userInitiated).async { [weak self, weak playback, weak label, history] in
          let reply = try? job.watch(evidence, at: ms, title: notes.title ?? "", history: history, persona: persona)
          DispatchQueue.main.async {
            guard let self, self.watchJob === job else { return }
            self.watchJob = nil
            guard let playback, self.player === playback, playback.rate > 0 else { return }
            let current = playback.currentTime().seconds * 1000
            guard current >= Double(ms), current <= Double(ms + 12000) else { return }
            hideAt = Int(current) + 5000
            let message: String
            if let reply {
              guard !reply.isEmpty else { return }
              remember(reply)
              message = reply
            } else {
              failed = true
              message = "陪看模型连接失败，视频继续播放"
            }
            label?.isHidden = false
            #if os(macOS)
              label?.stringValue = message
            #else
              label?.text = message
            #endif
          }
        }
      }
    #endif
  }

  private func show(_ asset: AVAsset, key: String, notes: VideoNotes?, endpoint: HostCustomModel?, persona: String?, search: RigSearch, on presenter: Presenter)
    throws
  {
    #if os(iOS)
      guard presenter.presentedViewController == nil, presenter.viewIfLoaded?.window != nil else {
        throw BusinessError("busy")
      }
    #endif
    close()
    let playback = AVPlayer(playerItem: AVPlayerItem(asset: asset))
    playback.allowsExternalPlayback = false
    player = playback
    playing = key
    #if os(macOS)
      let view = AVPlayerView(frame: NSRect(x: 0, y: 0, width: 800, height: 480))
      view.player = playback
      captions(notes, endpoint, persona, search, playback, view.contentOverlayView)
      let window = NSWindow(
        contentRect: view.frame, styleMask: [.titled, .closable, .resizable, .miniaturizable],
        backing: .buffered, defer: false)
      panel = window
      window.isReleasedWhenClosed = false
      window.title = notes == nil ? "离线播放" : "AI 陪看"
      window.contentView = view
      windowObserver = NotificationCenter.default.addObserver(
        forName: NSWindow.willCloseNotification,
        object: window, queue: .main
      ) { [weak playback] _ in playback?.pause() }
      window.center()
      window.makeKeyAndOrderFront(nil)
      playback.play()
    #else
      let controller = AVPlayerViewController()
      controller.allowsPictureInPicturePlayback = false
      controller.player = playback
      controller.loadViewIfNeeded()
      captions(notes, endpoint, persona, search, playback, controller.contentOverlayView)
      screen = controller
      presenter.present(controller, animated: true) { [weak playback] in playback?.play() }
    #endif
  }

  // Mirror the Android bundled frames.analyze hook. Decode only finalized
  // local assets. Nothing from an imported extension runs in the host.
  static let brightnessID = "9febbf088b634dbaed843609ad72f53b56cf2fe2316f7aa45c0fea6d5b4f86bd"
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
        guard let id = try describe(data)["id"] as? String, id != AppleVideos.brightnessID else {
          throw BusinessError("invalid")
        }
        let file = try directory(owner).appendingPathComponent(id + ".js")
        let installed = try list(owner)
        guard FileManager.default.fileExists(atPath: file.path) || installed.count < 32 else {
          throw BusinessError("invalid")
        }
        try data.write(to: file, options: .atomic)
      }

      func run(
        _ generator: AVAssetImageGenerator, duration: Int64, audio: [[Float]]?,
        journal: Journal, track: Int, progress: (Int) throws -> Void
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
        var values = [Double]()
        var labels = [String: String]()
        for i in 0..<count {
          try progress(i * 100 / count)
          try autoreleasepool {
            let ms = Int64(i) * duration / Int64(count)
            if let (value, label) = try journal.read(track, ms) {
              values.append(value)
              if !label.isEmpty { labels[String(i)] = label }
              return
            }
            var args: Row = ["positionMs": ms, "durationMs": duration]
            if meta["frames"] as? Bool == true {
              let image = try generator.copyCGImage(
                at: CMTime(value: ms, timescale: 1000), actualTime: nil)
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
            if meta["audio"] as? Bool == true {
              guard let audio, audio.isEmpty || audio.count == 3 else {
                throw BusinessError("invalid")
              }
              var scores = [String: Float]()
              for (key, curve) in zip(["activity", "voice", "whisper"], audio) {
                scores[key] = curve[Int(ms * Int64(curve.count) / duration)]
              }
              args["audio"] = scores
            }
            let input = try JSONSerialization.data(withJSONObject: args)
            var output = [UInt8](repeating: 0, count: 2048)
            let n = input.withUnsafeBytes { raw in
              phub_hook_analyze(
                worker, raw.bindMemory(to: UInt8.self).baseAddress, input.count, &output, 2048)
            }
            guard n > 0,
              let result = try JSONSerialization.jsonObject(with: Data(output.prefix(n))) as? Row,
              let value = result["value"] as? Double
            else { throw BusinessError("failed") }
            values.append(value)
            let label = result["label"] as? String ?? ""
            if !label.isEmpty { labels[String(i)] = label }
            try journal.append(track, ms, value, label)
          }
        }
        return ["values": values, "labels": labels, "name": name, "id": id]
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
            id != AppleVideos.brightnessID, file.lastPathComponent == id + ".js"
          else { return nil }
          return Hook(id: id, file: file, meta: meta)
        }
      #else
        return []
      #endif
    }
  }

  private final class Analysis {
    let key: String
    private let lock = NSLock()
    private var stopped = false
    private var progress = 0
    private var failure = false
    private var hasExternal: Bool { selected.contains { $0 != AppleVideos.brightnessID } }
    let sound: Bool, frames: Bool
    let selected: [String]
    let resume: Bool
    init(key: String, sound: Bool, frames: Bool, selected: [String], resume: Bool) {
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
    private func begin(_ clip: Clip, duration: Int64) throws -> Journal {
      lock.lock()
      defer { lock.unlock() }
      guard !stopped else { throw BusinessError("cancelled") }
      return try Journal(clip, sound: sound, ids: selected, duration: duration, resume: resume)
    }
    func run(_ clip: Clip, hooks: [Hook]) {
      do {
        let asset = AVURLAsset(
          url: clip.video,
          options: [
            AVURLAssetReferenceRestrictionsKey: AVAssetReferenceRestrictions.forbidAll.rawValue
          ])
        let seconds = asset.duration.seconds
        guard seconds.isFinite, seconds > 0, seconds <= 86400 else {
          throw BusinessError("invalid")
        }
        let duration = Int64(seconds * 1000)
        guard duration > 0 else { throw BusinessError("invalid") }
        let journal = try begin(clip, duration: duration)
        let count = frames ? max(1, Int((duration + 9999) / 10000)) : 0
        let generator = AVAssetImageGenerator(asset: asset)
        generator.maximumSize = CGSize(width: 96, height: 96)
        generator.appliesPreferredTrackTransform = true
        generator.requestedTimeToleranceBefore = .zero
        generator.requestedTimeToleranceAfter = .zero
        var values = [Double]()
        var labels = [String: String]()
        for i in 0..<count {
          guard status.active else { return }
          let value = try autoreleasepool { () throws -> Double in
            let ms = Int64(i) * duration / Int64(count)
            if let cached = try journal.read(0, ms) { return cached.0 }
            let frame = try generator.copyCGImage(
              at: CMTime(value: ms, timescale: 1000), actualTime: nil)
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
        var result: Row = ["values": values, "labels": labels, "duration": duration]
        #if canImport(PHubSpeech)
          if sound {
            let prior = clip.trace()?["eventSlot"] as? Int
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
          var tracks = [Row]()
          var failed = [String]()
          for (index, hook) in hooks.enumerated() {
            do {
              let track = try hook.run(
                generator, duration: duration, audio: (result["audioCurves"] as? [[Float]]) ?? [],
                journal: journal, track: index + 1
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
        let bytes = try JSONSerialization.data(withJSONObject: result)
        guard bytes.count < 16 * 1024 * 1024 else { throw BusinessError("invalid") }
        try publish(
          bytes, to: clip.track, journal: journal, audio: result["eventSlot"] != nil,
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
        phub_events_commit(journal.handle, audio ? 1 : 0)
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
      func preview(_ values: [Double]) -> [Double] {
        let step = max(1, (values.count + 159) / 160)
        return stride(from: 0, to: values.count, by: step).map { i in
          let group = values[i..<min(i + step, values.count)]
          return group.reduce(0, +) / Double(group.count)
        }
      }
      var result: Row = [:]
      if !values.isEmpty {
        result["brightness"] =
          [
            "values": preview(values), "samples": values.count, "duration": duration,
            "dark": values.filter { $0 < 0.2 }.count,
          ] as Row
      }
      if let curves = row["audioCurves"] as? [[Double]], curves.count == 3,
        curves.allSatisfy({
          $0.count == min(4096, max(1, duration / 500)) && $0.allSatisfy { (0...1).contains($0) }
        })
      {
        result["audioCurves"] = curves.map(preview)
        result["eventSlot"] = row["eventSlot"] as? Int
      }
      if let tracks = row["extensions"] as? [Row], tracks.count <= 32 {
        let external = tracks.compactMap { item -> Row? in
          guard let id = item["id"] as? String, id.count == 64, id.allSatisfy({ $0.isHexDigit }),
            let name = item["name"] as? String, (1...32).contains(name.utf16.count),
            let samples = item["values"] as? [Double], (1...10000).contains(samples.count),
            samples.allSatisfy({ (0...1).contains($0) })
          else { return nil }
          return ["id": id, "name": name, "values": preview(samples)]
        }
        if !external.isEmpty { result["extensions"] = external }
      }
      guard !result.isEmpty else { return nil }
      if let ids = row["failedHooks"] as? [String], ids.count <= 32,
        ids.allSatisfy({ $0.count == 64 && $0.allSatisfy({ $0.isHexDigit }) })
      {
        result["failedHooks"] = ids
      }
      return result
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

  private static func clips(_ owner: String) throws -> [Clip] {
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
    let entries = try files.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)
    return entries.compactMap { folder -> Clip? in
      let name = folder.lastPathComponent
      let video = folder.appendingPathComponent("video.mp4")
      let audio = folder.appendingPathComponent("audio.m4a")
      guard UUID(uuidString: name)?.uuidString == name,
        let info = attributes(folder, .typeDirectory),
        let date = info[.modificationDate] as? Date,
        let size = attributes(video, .typeRegular)?[.size] as? Int, size > 0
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

  func handle(
    _ args: Row, builtin: MacRole, owner: String, presenter: Presenter?, endpoint: HostCustomModel?,
    pick: @escaping MacAccount.PickPhoto, current: @escaping () -> Bool,
    command: @escaping Command, done: @escaping (Result<Row, BusinessError>) -> Void
  ) {
    guard var action = args["action"] as? String, current() else {
      return done(.failure(BusinessError("invalid")))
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
        if !install, let id, analysis?.selected.contains(id) == true { stopAnalysis() }
        let update: (URL?) -> Void = { [weak self] url in
          guard let self, current() else { return done(.failure(BusinessError("account_changed"))) }
          self.io.async {
            do {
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
                  ["action": "read"], builtin: builtin, owner: owner, presenter: presenter, endpoint: endpoint,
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
      ].contains(action)
    else { return done(.failure(BusinessError("unavailable"))) }
    let key = args["id"] as? String ?? ""
    guard action == "read" || UUID(uuidString: key)?.uuidString == key else {
      return done(.failure(BusinessError("invalid")))
    }
    let audioModel = Self.modelState("VIDEO_AUDIO")
    let speechModel = Self.modelState("VIDEO_ASR")
    let persona = action == "playPrepared" ? builtin.instructions(firstTurn: false) : nil
    if action == "prepare" || action == "playPrepared" {
      guard VideoPreparation.supported, let endpoint,
        args["destination"] as? String == endpoint.videoDestination
      else { return done(.failure(BusinessError("invalid"))) }
    }
    if action == "cancelPrep" {
      if preparation?.key == key { preparation?.cancel() }
    } else if preparation?.active == true
      && (["prepare", "play", "playPrepared", "redo"].contains(action)
        || (preparation?.key == key && ["delete", "deletePrep"].contains(action)))
    {
      return done(.failure(BusinessError("busy")))
    }
    if action == "deletePrep" || action == "delete", preparation?.key == key { stopPreparation() }
    let sound = args["sound"] as? Bool == true
    let selection = args["plugins"] as? [String]
    let frames = selection?.contains(Self.brightnessID) == true
    let resume = args["continueAnalysis"] as? Bool == true
    if action == "redo" {
      guard args["sound"] is Bool, let selection, Set(selection).count == selection.count,
        !selection.isEmpty || sound,
        !sound || audioModel?["installed"] as? Bool == true
      else {
        return done(.failure(BusinessError("invalid")))
      }
    }
    if action == "cancelAnalysis" {
      guard analysis?.key == key else { return done(.failure(BusinessError("invalid"))) }
      stopAnalysis()
    }
    if let job = analysis,
      job.status.active
        && (["redo", "play", "playPrepared", "prepare"].contains(action)
          || (job.key == key && ["delete", "analysis"].contains(action)))
    {
      return done(.failure(BusinessError("busy")))
    }
    if action == "delete", playing == key { close() }
    if analysis?.key == key && ["delete", "analysis"].contains(action) { stopAnalysis() }
    let initial = epoch
    let generation = preparationEpoch
    let op =
      [
        "play", "delete", "analysis", "redo", "cancelAnalysis", "prepare", "cancelPrep",
        "deletePrep", "playPrepared",
      ].contains(action) ? "read" : action
    let restricted = op == "download" && args["wifi"] as? Bool == true
    command(restricted ? "downloadUnmetered" : op, key) { [weak self, action] live in
      guard let self, initial == self.epoch, current() else {
        return done(.failure(BusinessError("account_changed")))
      }
      guard let live else { return done(.failure(BusinessError("unavailable"))) }
      let job =
        action == "redo"
        ? Analysis(
          key: key, sound: sound, frames: frames, selected: selection ?? [], resume: resume)
        : self.analysis
      if action == "redo" { self.analysis = job }
      if action == "prepare", let endpoint {
        guard generation == self.preparationEpoch, self.preparation?.active != true else {
          return done(.failure(BusinessError("busy")))
        }
        guard let path = args["asrDir"] as? String,
              URL(fileURLWithPath: path).lastPathComponent.hasPrefix("phub-asr-")
        else { return done(.failure(BusinessError("invalid"))) }
        self.preparation = VideoPreparation(key, endpoint: endpoint, search: RigSearch(owner))
        self.preparation?.asrDirectory = URL(fileURLWithPath: path)
      }
      let prep = self.preparation
      self.io.async {
        do {
          let available = try Hook.list(owner)
          let selected = available.filter { selection?.contains($0.id) == true }
          if action == "redo" {
            guard selected.count + (frames ? 1 : 0) == selection?.count,
              sound || !selected.contains(where: { $0.meta["audio"] as? Bool == true })
            else { throw BusinessError("invalid") }
          }
          var items = try Self.clips(owner)
          var asset: AVAsset?
          var notes: VideoNotes?
          if ["delete", "play", "analysis", "redo", "prepare", "playPrepared", "deletePrep"]
            .contains(action)
          {
            guard let index = items.firstIndex(where: { $0.key == key }) else {
              throw BusinessError("invalid")
            }
            let clip = items[index]
            if action == "prepare", let prep {
              self.analysisQueue.async {
                prep.run(video: clip.video, audio: clip.audio, output: clip.notes, command: command)
              }
            } else if action == "deletePrep" {
              try FileManager.default.removeItem(at: clip.notes)
            } else if action == "play" || action == "playPrepared" {
              if action == "playPrepared" { notes = try VideoNotes.read(clip.notes) }
              asset = try clip.asset()
            } else if action == "analysis" {
              for file in [
                clip.track, clip.partial,
                URL(fileURLWithPath: clip.video.path + ".events-0.jsonl"),
                URL(fileURLWithPath: clip.video.path + ".events-1.jsonl"),
              ]
              where FileManager.default.fileExists(atPath: file.path) {
                try FileManager.default.removeItem(at: file)
              }
            } else if action == "redo" {
              guard let job else { throw BusinessError("invalid") }
              self.analysisQueue.async { job.run(clip, hooks: selected) }
            } else if action == "delete" {
              try FileManager.default.removeItem(at: items.remove(at: index).folder)
            }
          }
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
            let trace = item.trace()
            let status = item.key == job?.key ? job?.status : nil
            let active = status?.active == true
            let hasAudio = trace?["audioCurves"] != nil
            let hasFrames = trace?["brightness"] != nil
            let external = trace?["extensions"] as? [Row] ?? []
            let previous =
              (hasFrames ? [Self.brightnessID] : []) + external.compactMap { $0["id"] as? String }
            var row: Row = [
              "id": item.key, "title": "本地视频 · " + formatter.string(from: item.date),
              "active": active, "analyzing": active, "local": true, "bytes": item.bytes,
              "percent": status?.percent ?? 100, "tracks": previous.count + (hasAudio ? 3 : 0),
              "analysis": trace != nil,
              "state": active
                ? "分析中"
                : status?.failed == true ? "视频分析失败" : item.audio == nil ? "已下载" : "已下载 · 音视频分轨",
              "sound": active ? job?.sound == true : hasAudio,
              "plugins": active ? (job?.selected ?? []) : previous, "extensionCurves": external,
            ]
            if !active, status?.failed != true, let failed = trace?["failedHooks"] as? [String],
              !failed.isEmpty
            {
              row["state"] = "部分扩展分析失败"
              row["plugins"] = previous + failed
            }
            if !active { row["pendingAnalysis"] = Journal.pending(item) }
            row["brightness"] = trace?["brightness"]
            row["audioCurves"] = trace?["audioCurves"]
            var state = prep?.state(for: item.key) ?? [:]
            state.merge(self.summary(item.notes)) { original, _ in original }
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
          data["analysisBusy"] = job?.status.active == true || prep?.active == true
          data["audioModel"] = audioModel
          data["speechModel"] = speechModel
          data["rigWatch"] = true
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
          DispatchQueue.main.async { [weak self, asset, data, notes] in
            guard let self, initial == self.epoch, current() else {
              return done(.failure(BusinessError("account_changed")))
            }
            var data = data
            data["onPower"] = Self.onPower()
            data["networkConstraint"] = true
            if let asset {
              guard let presenter,
                (try? self.show(asset, key: key, notes: notes, endpoint: endpoint, persona: persona, search: RigSearch(owner), on: presenter)) != nil
              else {
                return done(.failure(BusinessError("unavailable")))
              }
            }
            done(.success(data))
          }
        } catch {
          DispatchQueue.main.async {
            if action == "prepare", self.preparation === prep { self.stopPreparation() }
            if action == "redo", self.analysis === job { self.stopAnalysis() }
            done(.failure(BusinessError("failed")))
          }
        }
      }
    }
  }
}
