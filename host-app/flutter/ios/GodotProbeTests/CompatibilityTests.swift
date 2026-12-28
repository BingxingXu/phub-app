import CryptoKit
import Foundation

@main
struct CompatibilityTests {
  static func main() throws {
    let package = try Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[1]))
    let digest = SHA256.hash(data: package).map { String(format: "%02x", $0) }.joined()
    precondition(digest == "2e95411e798deb84658dbb18d75032a5714577df14ba433db3120fe8e7b81942")
    let candidate = GodotProbe.candidateEngine
    let pinned = GodotProbe.expectedEngine
    precondition(GodotProbe.inspect(package, engine: candidate) == .incompatibleEngine)
    precondition(GodotProbe.inspect(package, engine: pinned) == .requiresDeviceTests)
    precondition(GodotProbe.inspect(package.prefix(19), engine: pinned) == .invalidHeader)
    for field in [0, 4, 8, 12, 16] {
      var badHeader = Data(package.prefix(20))
      badHeader[field] ^= 1
      let decision = GodotProbe.inspect(badHeader, engine: pinned)
      precondition(decision == (field == 0 ? .invalidHeader : .unsupportedPackage))
    }
    print("orbit-tap.pck \(pinned) / SwiftGodotKit \(candidate): incompatibleEngine, disabled")
  }
}
