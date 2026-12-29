import Foundation
import CryptoKit

/// Compact columns stay in native memory. Only requested rows are materialized as channel objects.
struct MediaTimeline {
  typealias Row = [String: Any]
  static let preparation = "builtin.preparation"
  static let audio = "builtin.audio"
  static let brightness = "builtin.brightness"
  static let audioIDs = ["activity", "voice", "whisper"]
  static let noteIDs = ["dialogue", "scene.description", "scene.summary"]
  static let names = [
    preparation: "AI 备课", audio: "声音分析", brightness: "画面亮度", "brightness": "画面亮度",
    "dialogue": "对白", "scene.description": "画面描述", "scene.summary": "片段摘要",
    "activity": "声音强度", "voice": "人声", "whisper": "耳语"
  ]
  static func spec(_ id: String) -> [String: String] {
    ["id": id, "name": names[id] ?? id,
     "kind": id == "scene.summary" ? "summary" : noteIDs.contains(id) ? "segment" : "curve"]
  }

  struct Track {
    let producer: String
    let id: String
    let name: String
    let kind: String
    let source: [String: String]
    let duration: Int
    var values = [Double]()
    var labels = [String: String]()
    var cues = [VideoNotes.Cue]()
    var count: Int { kind == "curve" ? values.count : cues.count }

    var descriptor: Row {
      ["id": id, "name": name, "kind": kind, "source": source, "count": count]
    }
    private func available(_ i: Int) -> Int {
      if kind == "curve" {
        let end = (i + 1) * duration / values.count
        // A Zipformer bin can contain a two-second, overlapping classification window.
        // Delay it conservatively so an early bin cannot reveal speech from the next scene.
        return producer == audio ? min(duration, end + 2000) : end
      }
      if producer == preparation && id == "scene.description" { return cues[i].start }
      return cues[i].end
    }
    private func index(_ ms: Int) -> Int {
      var lo = 0
      var hi = count
      while lo < hi {
        let i = (lo + hi) / 2
        if available(i) < ms { lo = i + 1 } else { hi = i }
      }
      return lo
    }
    private func indices(_ range: Range<Int>) -> Range<Int> {
      index(range.lowerBound)..<index(range.upperBound)
    }
    func query(_ range: Range<Int>, limit: Int, latest: Bool = false) -> [Row] {
      let window = indices(range)
      return rows(latest ? window.suffix(limit) : window.prefix(limit))
    }
    func page(_ range: Range<Int>, offset: Int, limit: Int) -> Row {
      // Slice indices, not timestamps. Several samples can become visible
      // together, and skipping past the end must yield an empty page.
      let window = indices(range)
      let page = window.dropFirst(offset).prefix(limit)
      var result: Row = ["entries": rows(page)]
      if page.upperBound < window.upperBound { result["nextOffset"] = offset + page.count }
      return result
    }
    private func rows(_ indices: Range<Int>) -> [Row] {
      indices.map { i in
        let at = available(i)
        var row: Row = ["track": id, "kind": kind, "source": source, "availableAtMs": at]
        if kind == "curve" {
          row["startMs"] = i * duration / count
          row["endMs"] = (i + 1) * duration / count
          row["value"] = values[i]
          row["label"] = labels[String(i)].map { String($0.unicodeScalars.prefix(80)) }
        } else {
          row["startMs"] = cues[i].start
          row["endMs"] = cues[i].end
          row["text"] = String(cues[i].text.unicodeScalars.prefix(320))
        }
        return row
      }
    }
  }

  let duration: Int
  var tracks = [Track]()
  var canWatch: Bool { tracks.contains { $0.count > 0 } }
  init(duration: Int, notes: VideoNotes?, trace: Row?) {
    self.duration = duration
    func builtin(_ producer: String, _ id: String) -> Track {
      let spec = Self.spec(id)
      return Track(producer: producer, id: id, name: spec["name"]!, kind: spec["kind"]!,
                   source: ["extension": producer, "digest": producer, "version": "1"], duration: duration)
    }
    if let notes {
      for (id, list) in zip(Self.noteIDs, [notes.dialogue, notes.narration, notes.summaries ?? []]) {
        var track = builtin(Self.preparation, id)
        track.cues = list
        tracks.append(track)
      }
    }
    guard let trace, trace["duration"] as? Int == duration else { return }
    if let values = trace["values"] as? [Double], !values.isEmpty {
      var track = builtin(Self.brightness, "brightness")
      track.values = values
      track.labels = trace["labels"] as? [String: String] ?? [:]
      tracks.append(track)
    }
    if let curves = trace["audioCurves"] as? [[Double]] {
      for (id, values) in zip(Self.audioIDs, curves) {
        var track = builtin(Self.audio, id)
        track.values = values
        tracks.append(track)
      }
    }
    for ext in trace["extensions"] as? [Row] ?? [] {
      guard let digest = ext["id"] as? String, let name = ext["name"] as? String else { continue }
      let producer = ext["producer"] as? String ?? digest
      let output = ext["output"] as? [String: String] ?? [:]
      let source = ["extension": producer, "version": ext["version"] as? String ?? "1", "digest": digest]
      var track = Track(producer: producer, id: output["id"] ?? digest, name: output["name"] ?? name,
                        kind: output["kind"] ?? "curve", source: source, duration: duration)
      track.values = ext["values"] as? [Double] ?? []
      track.labels = ext["labels"] as? [String: String] ?? [:]
      for row in ext["annotations"] as? [Row] ?? [] {
        guard let start = row["startMs"] as? Int, let end = row["endMs"] as? Int,
              start >= (track.cues.last?.end ?? 0), end > start, end <= duration,
              let text = row["text"] as? String, !text.isEmpty, text.utf8.count <= 1280 else { continue }
        track.cues.append(.init(start: start, end: end, text: text))
      }
      tracks.append(track)
    }
  }
  func preview(_ args: Row) throws -> Row {
    func integer(_ key: String) -> Int? {
      guard let value = args[key] as? NSNumber, CFGetTypeID(value) != CFBooleanGetTypeID(),
            !CFNumberIsFloatType(value) else { return nil }
      return value as? Int
    }
    guard let producer = args["producer"] as? String, let id = args["trackId"] as? String,
          let start = integer("startMs"), let end = integer("endMs"),
          let limit = integer("limit"), (1...64).contains(limit),
          let offset = args["offset"] == nil ? 0 : integer("offset"), (0...Int(Int32.max)).contains(offset),
          start >= 0, end > start, end <= duration + 1,
          let track = tracks.first(where: {
            $0.id == id && ($0.producer == producer || $0.source["digest"] == producer)
          }) else { throw BusinessError("invalid") }
    if args["digest"] != nil {
      guard let digest = args["digest"] as? String, !digest.isEmpty, digest == track.source["digest"]
      else { throw BusinessError("invalid") }
    }
    return track.page(start..<end, offset: offset, limit: limit)
  }

  // Each completed cue belongs to exactly one input window, including the last sample.
  func inputs(_ allowed: [String], start: Int, end: Int) -> [Row] {
    let range = (start == 0 ? 0 : start + 1)..<(end + 1)
    let visible = tracks.filter { $0.producer == Self.preparation && allowed.contains($0.id) }
      .flatMap { $0.query(range, limit: 16) }
      .sorted { ($0["availableAtMs"] as? Int ?? 0) < ($1["availableAtMs"] as? Int ?? 0) }
    return visible.prefix(16).map { entry in
      // Descriptions become visible at the first frame. A plugin may
      // observe that frame without learning when the scene will finish.
      guard let finish = entry["endMs"] as? Int, finish > end else { return entry }
      var clipped = entry
      clipped["endMs"] = end
      return clipped
    }
  }
  func recent(_ ms: Int) -> [Row] {
    guard (0...duration).contains(ms) else { return [] }
    let window = max(0, ms - 7999)..<(ms + 1)
    var rows = [Row]()
    for track in tracks where track.producer != Self.preparation || track.id == "scene.summary" {
      rows += track.query(window, limit: 1, latest: true)
      if rows.count == 16 { break }
    }
    return rows
  }
}

/// Finalized media live in immutable, per-account UUID directories. Detect replacements even when
/// the video duration and file names match. The journal independently checks the same file identity.
enum MediaRevision {
  static func file(_ url: URL) -> String? {
    guard let info = try? FileManager.default.attributesOfItem(atPath: url.path),
          info[.type] as? FileAttributeType == .typeRegular,
          let size = info[.size] as? NSNumber, let node = info[.systemFileNumber] as? NSNumber,
          let modified = info[.modificationDate] as? Date else { return nil }
    return "\(node)-\(size)-\(modified.timeIntervalSince1970.bitPattern)"
  }
  static func key(_ video: URL, _ audio: URL?) throws -> String {
    guard let picture = file(video), let sound = file(audio ?? video) else { throw BusinessError("invalid") }
    let identity = video.deletingLastPathComponent().lastPathComponent + "/" + picture + "/" + sound
    return SHA256.hash(data: Data(identity.utf8)).map { String(format: "%02x", $0) }.joined()
  }
}

struct VideoNotes: Codable {
  struct Cue: Codable {
    let start, end: Int
    let text: String
  }
  var title: String?
  var mediaRevision: String?
  var durationMs: Int?
  var summaries: [Cue]?
  var narration = [Cue]()
  var dialogue = [Cue]()
  var seconds = 0
  var tokens: Int? = 0

  static func read(_ path: URL, revision: String? = nil) throws -> VideoNotes {
    let attrs = try FileManager.default.attributesOfItem(atPath: path.path)
    guard attrs[.type] as? FileAttributeType == .typeRegular, let n = attrs[.size] as? Int,
      n < 16 * 1024 * 1024
    else { throw BusinessError("invalid") }
    let notes = try JSONDecoder().decode(Self.self, from: Data(contentsOf: path))
    if let revision, let saved = notes.mediaRevision, revision != saved { throw BusinessError("invalid") }
    try notes.validate()
    return notes
  }

  func validate() throws {
    let notes = self
    if let durationMs, !(1...86_400_000).contains(durationMs) { throw BusinessError("invalid") }
    guard !notes.narration.isEmpty else { throw BusinessError("invalid") }
    for list in [notes.narration, notes.dialogue, notes.summaries ?? []] {
      var previous = 0
      for cue in list {
        guard previous <= cue.start, cue.start < cue.end, cue.end <= min(86_400_000, notes.durationMs ?? 86_400_000),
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
    ]
    value["tokens"] = tokens
    return value
  }

  func evidence(_ ms: Int) -> [String: [[Any]]] {
    func recent(_ list: [Cue], completedOnly: Bool) -> [[Any]] {
      var lo = 0
      var hi = list.count
      while lo < hi {
        let i = (lo + hi) / 2
        if list[i].start <= ms { lo = i + 1 } else { hi = i }
      }
      // Test the original end before clipping. An unfinished line of
      // dialogue must not appear complete just because the scene is visible.
      return list[..<lo].suffix(8).filter { $0.end > ms - 8000 && (!completedOnly || $0.end <= ms) }
        .map { [$0.start, min(ms, $0.end), String($0.text.prefix(160))] }
    }
    return ["dialogue": recent(dialogue, completedOnly: true),
            "narration": recent(narration, completedOnly: false)]
  }
}
