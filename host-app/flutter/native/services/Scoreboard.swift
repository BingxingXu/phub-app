// Only reviewed, hash-pinned counters run here. JavaScript receives no paths,
// URLs, host objects or credentials.
import Foundation
import CryptoKit
import JavaScriptCore

private func integer(_ value: Any?) -> Int? {
  guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID(),
        number.doubleValue == Double(number.intValue) else { return nil }
  return number.intValue
}

final class Scoreboard {
  private let context = JSContext()
  private var profile: ReviewedCounter?
  private var methods: JSValue?
  private var current: (value: Int, revision: Int)?

  func perform(_ request: [String: Any]) -> [String: Any]? {
    guard let context, let action = request["op"] as? String else { return nil }
    switch action {
    case "start":
      guard methods == nil, request.count == 3,
            let serviceId = request["serviceId"] as? String, let counter = ReviewedCounter.select(serviceId), let payload = request["package"] as? String,
            let bytes = Data(base64Encoded: payload), bytes.count == counter.size,
            SHA256.hash(data: bytes).map({ String(format: "%02x", $0) }).joined() == counter.bundle,
            let source = String(data: bytes, encoding: .utf8) else { return nil }
      profile = counter
      let definition = source.replacingOccurrences(of: "export { createService };", with: "")
      methods = context.evaluateScript(definition + "\ncreateService({emit(){}}).methods")
    case "set":
      guard let counter = profile, request.count == 3, let score = integer(request["score"]), (counter.minimum...counter.maximum).contains(score),
            let revision = integer(request["revision"]), revision == current?.revision, revision < Int32.max else { return nil }
      _ = methods?.invokeMethod(counter.writeMethod, withArguments: [[counter.valueKey: score, "expectedRevision": revision]])
    case "get":
      guard request.count == 1 else { return nil }
    case "stop":
      guard request.count == 1 else { return nil }
      _ = methods?.invokeMethod("stop", withArguments: [])
    default: return nil
    }
    guard let counter = profile, context.exception == nil,
          let state = methods?.invokeMethod(counter.readMethod, withArguments: [])?.toDictionary(),
          let score = integer(state[counter.valueKey]), (counter.minimum...counter.maximum).contains(score), let revision = integer(state["revision"]),
          (0...Int(Int32.max)).contains(revision),
          let flag = state["ready"] as? NSNumber, CFGetTypeID(flag) == CFBooleanGetTypeID(),
          flag.boolValue == (action != "stop") else { return nil }
    // A script cannot advance the revision on a read or acknowledge a different write.
    switch action {
    case "start":
      guard score == counter.minimum, revision == 0 else { return nil }
    case "set":
      guard let current, revision == current.revision + 1, score == integer(request["score"]) else { return nil }
    case "get":
      guard let current, revision == current.revision, score == current.value else { return nil }
    default: break
    }
    current = flag.boolValue ? (score, revision) : nil
    return ["score": score, "revision": revision, "ready": flag.boolValue]
  }
}
