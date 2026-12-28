import Foundation

// This experiment reads a header only. It must never authorize package execution.
enum GodotProbe {
  static let expectedEngine = "4.4.1"
  // SwiftGodotKit v4.7.3.1/Package.swift, iosLibgodotTarget.
  static let candidateEngine = "4.7.3-rc-swiftgodotkit.1"
  static let candidateSHA256 = "20610e7d5c52302481a51e9fc020fd68a6b113e9ad19e2c5e602ab5d1c330f37"

  enum Decision: String {
    case invalidHeader, unsupportedPackage, incompatibleEngine, requiresDeviceTests
  }

  static func inspect(_ data: Data, engine: String) -> Decision {
    let bytes = Array(data.prefix(20))
    guard bytes.count == 20, bytes.prefix(4).elementsEqual("GDPC".utf8) else { return .invalidHeader }
    func field(_ offset: Int) -> UInt32 {
      var result: UInt32 = 0
      for i in 0..<4 { result |= UInt32(bytes[offset + i]) << (8 * i) }
      return result
    }
    let version = "\(field(8)).\(field(12)).\(field(16))"
    guard field(4) == 2, version == expectedEngine else { return .unsupportedPackage }
    guard engine == expectedEngine else { return .incompatibleEngine }
    return .requiresDeviceTests
  }
}
