import Foundation

/// Exercise the production market gate using the real reviewed bundle.
@main
struct CompatibilityTests {
  static func main() throws {
    let folder = URL(fileURLWithPath: CommandLine.arguments[1])
    let service = DeviceMarket(bundle: folder)
    let game = try required(ReviewedApp.all.first { $0.engine == .Godot && service.catalog(hasLynx: false).contains($0.rawValue) })
    func check(_ enabled: Bool) {
      precondition(service.catalog(hasLynx: false).contains(game.rawValue) == enabled)
    }
    let pack = service.packages.appendingPathComponent(game.rawValue + "/" + game.files[0])
    let script = service.orbitEngine.appendingPathComponent("Orbit.gd")
    let marker = service.orbitEngine.appendingPathComponent("version")
    let binary = folder.appendingPathComponent("Frameworks/PHubGodot.framework/PHubGodot")
    for file in [pack, script, marker] {
      var original = try Data(contentsOf: file)
      for index in [0, original.count - 1] {
        original[index] ^= 1
        try original.write(to: file)
        check(false)
        original[index] ^= 1
        try original.write(to: file)
        check(true)
      }
    }
    for file in [pack, script, marker, binary] {
      let backup = file.appendingPathExtension("original")
      try FileManager.default.moveItem(at: file, to: backup)
      check(false)
      try FileManager.default.createSymbolicLink(at: file, withDestinationURL: backup)
      check(false)
      try FileManager.default.removeItem(at: file)
      try FileManager.default.moveItem(at: backup, to: file)
      check(true)
    }
    print("iOS native resource gate passed with real framework, bootstrap and text pack")
  }

  static func required(_ game: ReviewedApp?) throws -> ReviewedApp {
    guard let game else { throw DeviceMarket.Failure.invalid }
    return game
  }
}
