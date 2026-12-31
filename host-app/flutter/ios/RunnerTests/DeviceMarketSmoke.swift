import Foundation

@main
struct DeviceMarketSmoke {
  typealias Reply = Result<Any, DeviceMarket.Failure>
  typealias Row = DeviceMarket.Row

  @MainActor static func main() async throws {
    let files = FileManager.default
    let root = files.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try files.createDirectory(at: root, withIntermediateDirectories: false)
    defer { try? files.removeItem(at: root) }
    let bundle = root.appendingPathComponent("Fixture.app")
    try files.copyItem(at: URL(fileURLWithPath: CommandLine.arguments[1]), to: bundle)
    let support = root.appendingPathComponent("Support")
    let service = DeviceMarket(bundle: bundle, support: support)
    let catalog = service.catalog(hasLynx: false)
    let stars = "phaser-stars", web = "meow-html"
    let orbit = "orbit-tap"
    let enabled = ProcessInfo.processInfo.environment["PHUB_IOS_GODOT_NATIVE"] == "1"
    precondition(catalog == (enabled ? [stars, web, orbit] : [stars, web]))

    // A known directory and manifest must not make substituted bytes launchable.
    let substituted = service.packages.appendingPathComponent("ice-x")
    try files.createDirectory(at: substituted, withIntermediateDirectories: true)
    try Data("{}".utf8).write(to: substituted.appendingPathComponent("app.json"))
    try Data("forged".utf8).write(to: substituted.appendingPathComponent("main.lynx.bundle"))
    precondition(!service.catalog(hasLynx: true).contains("ice-x"))

    @MainActor func call(_ method: String, _ args: Row = [:], current: @escaping @MainActor () -> Bool = { true },
                         active: @escaping @MainActor (String) -> Bool = { _ in false }) async -> Reply {
      await withCheckedContinuation { continuation in
        service.handle(method, args: args, catalog: catalog, current: current, active: active) {
          continuation.resume(returning: $0)
        }
      }
    }
    @MainActor func rows(_ method: String, query: String = "") async throws -> [Row] {
      guard let rows = try await call(method, ["query": query]).get() as? [Row] else { fatalError("no rows") }
      return rows
    }
    func check(_ reply: Reply, _ expected: DeviceMarket.Failure? = nil) {
      switch reply {
      case .success(let value): precondition(expected == nil && value as? Bool == true)
      case .failure(let error): precondition(error == expected, "unexpected error: \(error)")
      }
    }

    let list = try await rows("market")
    precondition(list.compactMap { $0["id"] as? String } == catalog)
    // Dart filters the combined catalog, including account-private and local rows.
    let snapshot = try await rows("market", query: "  MeoW ")
    precondition(snapshot.compactMap { $0["id"] as? String } == catalog)
    let empty = try await rows("downloads")
    precondition(empty.isEmpty)
    for id in catalog {
      let args: Row = ["id": id]
      check(await call("verifyLaunch", args))
      check(await call("download", args))
      check(await call("verifyLaunch", args))
      check(await call("remove", args, active: { $0 == id }), .busy)
    }
    let downloaded = try await rows("downloads")
    precondition(downloaded.count == catalog.count && downloaded.allSatisfy {
      ($0["bytes"] as? Int ?? 0) > 0 && $0["installed"] as? Bool == true
    })
    let reopened = DeviceMarket(bundle: bundle, support: support)
    _ = try reopened.verifyLaunch(stars, catalog: catalog)
    let cache = support.appendingPathComponent("PHub/Offline-v1/guest")
    let copy = cache.appendingPathComponent(web + ".phub")
    var damaged = try Data(contentsOf: copy)
    damaged[0] ^= 1
    try damaged.write(to: copy, options: .atomic)
    check(await call("verifyLaunch", ["id": web]), .invalid)
    // A damaged guest copy must not affect another owner's bundled launch.
    let other = DeviceMarket(owner: String(repeating: "a", count: 64), bundle: bundle, support: support)
    let isolated = try other.verifyLaunch(web, catalog: catalog)
    precondition(isolated)
    let broken = try await rows("market", query: web).filter { $0["id"] as? String == web }
    precondition(broken.first?["installed"] as? Bool == false && broken.first?["reason"] != nil)
    var prepareChecks = 0
    check(await call("download", ["id": web], current: {
      prepareChecks += 1
      if prepareChecks == 2 {
        let names = try! files.contentsOfDirectory(atPath: cache.path)
        let staged = cache.appendingPathComponent(names.first { $0.hasSuffix(".part") }!)
        try! damaged.write(to: staged)
      }
      return true
    }), .failed)
    let stillDamaged = try Data(contentsOf: copy)
    precondition(stillDamaged == damaged)
    check(await call("download", ["id": web]))
    check(await call("verifyLaunch", ["id": web]))
    let script = service.packages.appendingPathComponent(web + "/minigame.js")
    let original = try Data(contentsOf: script)
    try Data("upgrade".utf8).write(to: script, options: .atomic)
    check(await call("verifyLaunch", ["id": web]), .invalid)
    try original.write(to: script, options: .atomic)
    check(await call("remove", ["id": web]))
    check(await call("verifyLaunch", ["id": web]))

    for method in ["remove", "download", "verifyLaunch"] {
      for invalid in ["../meow-html", "phaser-stars/../a", "/tmp/injected", "https://example.invalid", "../orbit-tap"] {
        check(await call(method, ["id": invalid]), .invalid)
      }
      check(await call(method, ["id": stars, "path": "foo"]), .invalid)
    }
    check(await call("download", ["id": "ice-x"]), .unavailable)
    check(await call("download", ["id": "libretv"]), .unavailable)
    let packDir = service.packages.appendingPathComponent(orbit)
    try files.createDirectory(at: packDir, withIntermediateDirectories: true)
    let pack = packDir.appendingPathComponent("orbit-tap.pck")
    if enabled {
      _ = try service.verifyLaunch(orbit, catalog: catalog)
      check(await call("remove", ["id":orbit]))
    } else {
      check(await call("download", ["id": orbit]), .unavailable)
      check(await call("verifyLaunch", ["id": orbit]), .invalid)
    }
    try Data(repeating: 0,count:9616).write(to:pack,options:.atomic)
    precondition(!service.catalog(hasLynx:false).contains(orbit))
    check(await call("verifyLaunch", ["id": orbit]), .invalid)
    // A bundle copied under the privileged name must never enable networking.
    let fake = service.packages.appendingPathComponent("bililite")
    try files.createDirectory(at: fake, withIntermediateDirectories: true)
    try Data("{}".utf8).write(to: fake.appendingPathComponent("app.json"), options: .atomic)
    try Data("unverified".utf8).write(to: fake.appendingPathComponent("main.lynx.bundle"), options: .atomic)
    precondition(!service.catalog(hasLynx: true).contains("bililite"))
    check(await call("download", ["id": "bililite"]), .unavailable)
    let games = ["ice-x", "libretv", "silent-seven"]
    for id in games {
      let package = service.packages.appendingPathComponent(id)
      try files.createDirectory(at: package, withIntermediateDirectories: true)
      try Data("{}".utf8).write(to: package.appendingPathComponent("app.json"), options: .atomic)
      try Data(id.utf8).write(to: package.appendingPathComponent("main.lynx.bundle"), options: .atomic)
    }
    precondition(service.catalog(hasLynx: false) == [stars,web])
    let lynxCatalog = service.catalog(hasLynx: true)
    precondition(lynxCatalog == [stars,web] + games)
    for id in games {
      let profile = ReviewedApp.lookup(id)!
      let project = profile.marketId.isEmpty ? UUID().uuidString : profile.marketId
      let selected: String? = await withCheckedContinuation { continuation in
        service.scannedTarget(project: project, digest: profile.bundle, matches: { $0 == Data(id.utf8) }, catalog: lynxCatalog) { continuation.resume(returning: $0) }
      }
      precondition(selected == id)
      if !profile.marketId.isEmpty {
        let foreign: String? = await withCheckedContinuation { continuation in
          service.scannedTarget(project: UUID().uuidString, digest: profile.bundle, matches: { _ in true },
                                catalog: lynxCatalog) { continuation.resume(returning: $0) }
        }
        precondition(foreign == nil)
      }
      let absent: String? = await withCheckedContinuation { continuation in
        service.scannedTarget(project: project, digest: profile.bundle, matches: { $0 == Data(id.utf8) }, catalog: catalog) { continuation.resume(returning: $0) }
      }
      precondition(absent == nil)
    }
    var currentChecks = 0
    check(await call("download", ["id": web], current: { currentChecks += 1; return currentChecks == 1 }), .account_changed)
    var activeChecks = 0
    check(await call("download", ["id": web], active: { _ in activeChecks += 1; return activeChecks > 1 }), .busy)
    precondition(!files.fileExists(atPath: copy.path))
    let superseded = await withCheckedContinuation { (continuation: CheckedContinuation<[Reply], Never>) in
      var replies = [Reply]()
      for op in ["download", "remove"] {
        service.handle(op, args: ["id": web], catalog: catalog, current: { true }, active: { _ in false }) {
          replies.append($0)
          if replies.count == 2 { continuation.resume(returning: replies) }
        }
      }
    }
    check(superseded[0], .cancelled)
    check(superseded[1])
    precondition(!files.fileExists(atPath: copy.path))

    let external = root.appendingPathComponent("do-not-touch")
    try original.write(to: external)
    try files.createSymbolicLink(at: copy, withDestinationURL: external)
    for method in ["download", "remove", "verifyLaunch"] {
      check(await call(method, ["id": web]), .invalid)
    }
    try files.removeItem(at: copy)
    let untouched = try Data(contentsOf: external)
    precondition(untouched == original)
    try files.removeItem(at: script)
    try files.createSymbolicLink(at: script, withDestinationURL: external)
    precondition(service.catalog(hasLynx: false) == [stars])
    check(await call("download", ["id": web]), .invalid)
    check(await call("verifyLaunch", ["id": web]), .invalid)
    let remains = try files.contentsOfDirectory(atPath: cache.path)
    precondition(remains == [stars + ".phub"])
    let moved = root.appendingPathComponent("outside")
    try files.moveItem(at: cache, to: moved)
    try files.createSymbolicLink(at: cache, withDestinationURL: moved)
    check(await call("remove", ["id": stars]), .invalid)
    check(await call("download", ["id": stars]), .invalid)
    precondition(files.fileExists(atPath: moved.appendingPathComponent(stars + ".phub").path))
    print("iOS guest market: signed resource fixtures, refresh, repair, cross-scope, concurrent mutations, active cards and unsafe paths passed")
  }
}
