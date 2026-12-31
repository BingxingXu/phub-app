#if canImport(PHubSpeech)
import Foundation
import AVFoundation
import PHubSpeech

// A blocking fetch is only used by the pack installer queue. URLSession
// serializes delegate callbacks until completion, then the transfer expires.
private final class VoiceTransfer: NSObject, URLSessionDataDelegate, @unchecked Sendable {
  private let transfer: UnsafeMutableRawPointer
  private let offset: Int64, size: Int64
  private let done = DispatchSemaphore(value: 0)
  private var accepted = false, success = false
  private var redirects = 0

  init(_ transfer: UnsafeMutableRawPointer, offset: Int64, size: Int64) {
    self.transfer = transfer
    self.offset = offset
    self.size = size
  }

  func fetch(_ url: URL) -> Int32 {
    let config = HostProxy.configuration()
    config.timeoutIntervalForRequest = 45
    config.timeoutIntervalForResource = 3600
    config.httpShouldSetCookies = false
    config.urlCredentialStorage = nil
    config.urlCache = nil
    let session = URLSession(configuration: config, delegate: self, delegateQueue: nil)
    var request = URLRequest(url: url)
    request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
    if offset > 0 { request.setValue("bytes=\(offset)-", forHTTPHeaderField: "Range") }
    let task = session.dataTask(with: request)
    task.resume()
    while done.wait(timeout: .now() + 0.25) == .timedOut {
      if phub_voice_write(transfer, nil, 0) == 0 { task.cancel() }
    }
    session.finishTasksAndInvalidate()
    return success ? 1 : 0
  }

  func urlSession(_ session: URLSession, task: URLSessionTask,
                  willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                  completionHandler: @escaping (URLRequest?) -> Void) {
    redirects += 1
    guard redirects <= 6, let url = request.url, url.scheme == "https",
          url.user == nil, url.password == nil, let host = url.host?.lowercased(),
          ["github.com","githubusercontent.com","huggingface.co","hf.co","xethub.hf.co"].contains(where: {
            host == $0 || host.hasSuffix("." + $0)
          }) else { return completionHandler(nil) }
    completionHandler(request)
  }

  func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                  completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
    if let http = response as? HTTPURLResponse {
      accepted = offset == 0 ? http.statusCode == 200 :
        http.statusCode == 206 && http.value(forHTTPHeaderField: "Content-Range") == "bytes \(offset)-\(size - 1)/\(size)"
    }
    completionHandler(accepted ? .allow : .cancel)
  }

  func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
    let ok = data.withUnsafeBytes { raw in
      phub_voice_write(transfer, raw.bindMemory(to: UInt8.self).baseAddress, data.count)
    }
    if ok == 0 { dataTask.cancel() }
  }

  func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
    success = accepted && error == nil
    done.signal()
  }
}

// GGUF weights are shared by chat and games on this device. Dart supplies
// only an identifier. The native manifest owns URLs, names and digests.
enum ModelDownload {
  private static var refresh: CompanionIndex?
  private static var refreshFailed = false
  private static var last: HostWeight?
  static var busy: Bool {
    refresh != nil || HostWeight.all.contains { phub_weight_state($0.index).downloading != 0 }
  }

  static func settings(_ args: [String: Any], vision: Bool, canStart: Bool,
                       protected: String?) throws -> [String: Any] {
    let action = args["action"] as? String ?? "read"
    if action == "cancel" {
      phub_weight_cancel()
      refresh?.cancel()
      refresh = nil
      last = nil
    } else if ["refresh", "download", "delete"].contains(action) {
      guard canStart, !busy else { throw BusinessError("busy") }
      guard var directory = HostWeight.model.installed?.deletingLastPathComponent()
      else { throw BusinessError("invalid") }
      try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
      var flags = URLResourceValues()
      flags.isExcludedFromBackup = true
      try directory.setResourceValues(flags)
      let root = directory.path
      last = nil
      refreshFailed = false
      if action == "refresh" {
        let job = CompanionIndex()
        refresh = job
        DispatchQueue.global(qos: .utility).async {
          let ok = (try? job.refresh(root)) == true
          DispatchQueue.main.async {
            guard refresh === job else { return }
            refreshFailed = !ok
            refresh = nil
          }
        }
      } else {
        guard let item = HostWeight.find(args["id"] as? String) else { throw BusinessError("invalid") }
        if action == "delete" {
          guard item.id != protected else { throw BusinessError("busy") }
          try item.remove()
        } else {
          let projector = args["vision"] as? Bool == true
          guard let target = projector ? (vision && item.file != nil ? item.vision : nil) : item,
                target.file == nil else { throw BusinessError("invalid") }
          let bundle = vision && !projector && item.vision.map { $0.file == nil } == true
          let started = bundle ? phub_weight_start_bundle(target.index) : phub_weight_start(target.index)
          guard started == 1 else { throw BusinessError("busy") }
          last = target
          DispatchQueue.global(qos: .utility).async {
            phub_weight_install(root, target.index, { path, size, digest, context, active in
              guard let path, let digest, let active else { return 0 }
              return BundledRig.verifyModel(URL(fileURLWithPath:String(cString:path)), size:Int(size),
                  digest:String(cString:digest), cancelled:{ active(context) == 0 }) ? 1 : 0
            }) { url, offset, size, transfer in
              guard let url, let target = URL(string: String(cString: url)), target.scheme == "https",
                    let transfer else { return 0 }
              return VoiceTransfer(transfer,offset: offset,size: size).fetch(target)
            }
          }
        }
      }
    }
    var result: [String: Any] = ["modelCatalog": true, "supported": true, "working": refresh != nil,
                                "failed": refreshFailed, "progress": 0]
    if refresh != nil { result["operation"] = "refresh" }
    if let last, phub_weight_state(last.index).failed != 0,
       last.file == nil || (vision && last.vision.map { $0.file == nil } == true) {
      result["failed"] = true
    }
    var rows = [[String: Any]]()
    for item in HostWeight.models {
      let extra = vision ? item.vision : nil
      for part in [item, extra].compactMap({ $0 }) {
        let state = phub_weight_state(part.index)
        if state.downloading != 0 {
          result["working"] = true
          result["workingOn"] = item.id
          result["operation"] = "download"
          result["progress"] = Int(state.percent)
        }
      }
      var row: [String: Any] = ["name": item.id, "title": item.title, "description": item.label,
                                "bytes": item.size, "ready": item.file != nil, "removable": item.removable]
      if let extra {
        row["vision"] = extra.file != nil
        row["visionBytes"] = extra.size
      }
      rows.append(row)
    }
    result["models"] = rows
    return result
  }
}

enum VoiceModels {
  static let root = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
    .appendingPathComponent("PHub/Voices-v1")
  static let entries = [("TINY_FEMALE","Tiny Mix","中英双语女声"),("TINY_MALE","Tiny Mix","中英双语男声"),
                        ("NEUTTS","NeuTTS Mini 1","Lin 女声")]

  static func rows() -> [[String: Any]] {
    entries.compactMap { id, title, label in
      let state = phub_voice_state(root.path, id)
      guard state.enabled != 0 else { return nil }
      let status = state.downloading != 0 ? "下载与校验中 · \(state.percent)%" :
        state.failed != 0 ? "下载或验证失败，请重试" : "约 \(state.mib) MiB，建议使用无线网络"
      return ["id":id, "role":true, "title":title, "label":label, "status":status, "sample":id == "NEUTTS",
              "installed":state.installed != 0, "downloading":state.downloading != 0]
    }
  }

  static func download(_ id: String, cancel: Bool) throws {
    let state = phub_voice_state(root.path,id)
    guard state.enabled != 0 else { throw ChatVoiceError.invalid }
    if cancel { phub_voice_cancel(id); return }
    var directory = root
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    var flags = URLResourceValues()
    flags.isExcludedFromBackup = true
    try directory.setResourceValues(flags)
    guard state.installed == 0, phub_voice_start(id) == 1 else { throw ChatVoiceError.busy }
    DispatchQueue.global(qos: .utility).async {
      phub_voice_install(root.path,id) { url, offset, size, transfer in
        guard let url, let target = URL(string: String(cString: url)), target.scheme == "https",
              let transfer else { return 0 }
        return VoiceTransfer(transfer,offset: offset,size: size).fetch(target)
      }
    }
  }

  struct Sample: Codable {
    let transcript: String
    let pcm: Data

    static func decode(_ url: URL, transcript: String) throws -> Sample {
      let access = url.startAccessingSecurityScopedResource()
      defer { if access { url.stopAccessingSecurityScopedResource() } }
      let info = try url.resourceValues(forKeys: [.fileSizeKey,.isRegularFileKey,.isSymbolicLinkKey])
      guard info.isRegularFile == true, info.isSymbolicLink != true,
            (1...16777216).contains(info.fileSize ?? 0), ["wav","mp3"].contains(url.pathExtension.lowercased())
      else { throw ChatVoiceError.invalid }
      let file = try AVAudioFile(forReading: url)
      let codec = file.fileFormat.streamDescription.pointee.mFormatID
      guard codec == kAudioFormatLinearPCM || codec == kAudioFormatMPEGLayer3,
            file.length > 0, file.processingFormat.channelCount <= 2,
            (8000...192000).contains(file.processingFormat.sampleRate),
            let format = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 24000, channels: 1, interleaved: false),
            let converter = AVAudioConverter(from: file.processingFormat, to: format),
            let input = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: 8192),
            let out = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 360001)
      else { throw ChatVoiceError.invalid }
      var error: NSError?
      var failed = false
      let status = converter.convert(to: out, error: &error) { frames, state in
        do {
          try file.read(into: input, frameCount: min(frames,input.frameCapacity))
          if input.frameLength > 0 { state.pointee = .haveData; return input }
        } catch { failed = true }
        state.pointee = .endOfStream
        return nil
      }
      let count = Int(out.frameLength)
      guard status != .error, !failed, error == nil, (24000...360000).contains(count),
            let samples = out.int16ChannelData?[0] else { throw ChatVoiceError.invalid }
      var energy = 0.0
      for i in 0..<count {
        let v = Double(samples[i]) / 32768
        energy += v*v
      }
      guard energy > Double(count)*0.000001 else { throw ChatVoiceError.invalid }
      return Sample(transcript: transcript, pcm: Data(bytes: samples, count: count*2))
    }
  }
}

extension MacConversations {
  func voiceURL(_ id: String) throws -> URL {
    guard UUID(uuidString: id)?.uuidString == id else { throw ChatVoiceError.invalid }
    return voiceDirectory.appendingPathComponent(id + ".ref")
  }
  func saveVoice(_ sample: VoiceModels.Sample, name: String, mode: String) throws {
    guard preferences.voiceSamples?.values.contains(where: {
      $0.caseInsensitiveCompare(name) == .orderedSame
    }) != true else { throw ChatVoiceError.invalid }
    var directory = voiceDirectory
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true,
                                             attributes: [.posixPermissions: 0o700])
    var flags = URLResourceValues()
    flags.isExcludedFromBackup = true
    try directory.setResourceValues(flags)
    let id = UUID().uuidString
    let url = try voiceURL(id)
    try PropertyListEncoder().encode(sample).write(to: url, options: .atomic)
    do {
      try update {
        var names = $0.voiceSamples ?? [:]
        names[id] = name
        $0.voiceSamples = names
        $0.systemVoice = mode + ":" + id
      }
    } catch { try? FileManager.default.removeItem(at: url); throw error }
  }
}

extension ChatVoice {
  func importVoice(_ args: [String:Any], store: MacConversations, pick: MacAccount.PickPhoto,
                   current: @escaping () -> Bool, reply: @escaping (Result<[String:Any],ChatVoiceError>) -> Void) throws {
    guard let selected = store.preferences.systemVoice, let mode = selected.components(separatedBy:":").first,
          mode == "NEUTTS", phub_voice_state(VoiceModels.root.path,mode).installed != 0,
          let name = (args["name"] as? String)?.trimmingCharacters(in:.whitespacesAndNewlines),
          (1...24).contains(name.utf16.count),
          let text = (args["transcript"] as? String)?.trimmingCharacters(in:.whitespacesAndNewlines),
          (1...300).contains(text.utf16.count), text.rangeOfCharacter(from:.alphanumerics) != nil
    else { throw ChatVoiceError.invalid }
    stop()
    pick { [weak self] url in
      guard let url else { return reply(.failure(.cancelled)) }
      DispatchQueue.global(qos: .userInitiated).async {
        let sample = try? VoiceModels.Sample.decode(url,transcript: text)
        DispatchQueue.main.async {
          guard let self, current(), store.preferences.systemVoice == selected else { return reply(.failure(.cancelled)) }
          do {
            guard let sample else { throw ChatVoiceError.invalid }
            self.stop()
            try store.saveVoice(sample,name:name,mode:mode)
            reply(.success(try self.settings(["action":"read"],store:store,foreground:true,busy:false)))
          } catch { reply(.failure(.invalid)) }
        }
      }
    }
  }
}
#endif
