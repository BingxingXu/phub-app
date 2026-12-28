import CryptoKit
// swiftc native/distribution/{ReviewedApp,generated/Catalog}.swift macos/Runner/{MacAccount,PublicMarket,MacMarket}.swift native/tests/MacMarketTests.swift -o build/market-tests
// build/market-tests "build/PHub Desktop.app/Contents/Helpers"
import Foundation

@main
struct MacMarketTests {
  @MainActor
  static func main() async throws {
    let files = FileManager.default
    let root = files.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? files.removeItem(at: root) }
    let helpers = URL(fileURLWithPath: CommandLine.arguments[1])
    let origin = URL(string: "https://fixture.invalid")!
    let binding = ReviewedApp.lookup("ice-x")!.marketId
    let app = binding.isEmpty ? UUID().uuidString : binding
    let release = UUID().uuidString
    let build = UUID().uuidString
    let manifestURL = origin.appendingPathComponent("distribution/v1/apps/" + app + "/manifest")
    let assetURL = origin.appendingPathComponent(
      "distribution/v1/apps/" + app + "/assets/" + release + "/main.lynx.bundle")
    let trusted = try Data(
      contentsOf: helpers.appendingPathComponent(
        "PHub Lynx.app/Contents/Resources/ice-x/main.lynx.bundle"))
    let digest = SHA256.hash(data: trusted).map { String(format: "%02x", $0) }.joined()
    let icon = origin.absoluteString + "/market-icons/" + app + "/123.jpg"
    var listing: MacMarket.Row = [
      "iconUrl": icon,
      "id": app, "name": "ICE-X", "releaseId": release, "buildId": build,
      "manifestUrl": manifestURL.absoluteString,
    ]
    var asset: MacMarket.Row = [
      "path": "main.lynx.bundle", "sha256": digest, "bytes": trusted.count,
      "url": assetURL.absoluteString,
    ]
    var reply = trusted
    var assetRequests = 0
    var cursorLoop = false
    var requestedPages = 0
    let market = MacMarket(helpers: helpers, base: root) { url, _, finish in
      if url == assetURL {
        assetRequests += 1
        finish(reply)
      } else if url == manifestURL {
        let manifest: MacMarket.Row = [
          "appId": app, "releaseId": release, "buildId": build, "public": true,
          "schemaVersion": 1, "entrypoint": "main.lynx.bundle", "files": [asset],
        ]
        finish(try! JSONSerialization.data(withJSONObject: manifest))
      } else {
        requestedPages += 1
        let first = url.absoluteString == "https://fixture.invalid/api/host/market?limit=50"
        if !first {
          precondition(url.absoluteString.hasSuffix("limit=50&cursor=next%2Bpage%26x%3D1"))
        }
        var extra = listing
        extra["name"] = "Other"
        extra["id"] = "139d2af0-4a78-44c4-b4c4-99d70225cd93"
        extra["description"] = "Sample keyword"
        var page: MacMarket.Row = ["apps": first ? [extra] : [extra,listing]]
        if first || cursorLoop { page["nextCursor"] = "next+page&x=1" }
        finish(try! JSONSerialization.data(withJSONObject: page))
      }
    }
    func run(
      _ method: String, _ id: String = "", owner: String = "guest",
      query: String = "", online: Bool = false, busy: Bool = false, valid: @escaping () -> Bool = { true }
    ) async throws -> Any {
      try await withCheckedThrowingContinuation { continuation in
        market.handle(
          method, args: ["scope": owner, "query": query, "id": id, "refresh": online], account: owner,
          origin: online ? origin : nil, token: nil, active: { _ in busy }, isCurrent: valid
        ) {
          continuation.resume(with: $0.mapError { $0 as Error })
        }
      }
    }
    func expectError(_ code: String, _ work: () async throws -> Any) async throws {
      do {
        _ = try await work()
        fatalError("Expected \(code)")
      } catch let error as BusinessError { precondition(error.code == code) }
    }
    let listings = try await run("market", query: "IcE-x") as! [MacMarket.Row]
    precondition(listings.count == 1 && listings[0]["id"] as? String == "ice-x")
    precondition(listings[0]["installed"] as? Bool == false)
    try await expectError("invalid") { try await run("download", "../../unknown") }
    try await expectError("invalid") { try await run("remove", "libretv/../ice-x") }
    try await expectError("invalid") { try await run("verifyLaunch", "market-invalid") }
    var generation = 0
    try await expectError("account_changed") {
      try await run(
        "download", "ice-x",
        valid: {
          generation += 1
          return generation == 1
        })
    }
    let afterSwitch = try await run("downloads") as! [MacMarket.Row]
    precondition(afterSwitch.isEmpty)
    let inventory = ReviewedApp.all.filter { $0.engine == .Phaser || $0.marketTemplate }.map(\.rawValue)
    precondition(inventory.count >= 3)
    for id in inventory {
      let first = try await run("verifyLaunch", id)
      precondition(first as? Bool == true)
      _ = try await run("download", id)
      let verified = try await run("verifyLaunch", id)
      precondition(verified as? Bool == true)
    }
    let installed = try await run("downloads") as! [MacMarket.Row]
    precondition(installed.count == inventory.count)
    precondition(
      installed.allSatisfy { $0["available"] as? Bool == true && ($0["bytes"] as? Int ?? 0) > 0 })
    let other = try await run("downloads", owner: "second") as! [MacMarket.Row]
    precondition(other.isEmpty)
    let entries = files.enumerator(at: root, includingPropertiesForKeys: nil)!.allObjects as! [URL]
    let ice = entries.first { $0.lastPathComponent == "ice-x.package" }!
    var data = try Data(contentsOf: ice)
    data[data.startIndex] ^= 1
    try data.write(to: ice)
    try await expectError("invalid") { try await run("verifyLaunch", "ice-x") }
    let afterTamper = try await run("downloads") as! [MacMarket.Row]
    precondition(
      afterTamper.first { $0["id"] as? String == "ice-x" }?["available"] as? Bool == false)
    _ = try await run("download", "ice-x")
    for id in inventory {
      _ = try await run("remove", id)
      _ = try await run("verifyLaunch", id)
    }
    let empty = try await run("downloads") as! [MacMarket.Row]
    precondition(empty.isEmpty)
    cursorLoop = true
    try await expectError("invalid") { try await run("market", online: true) }
    precondition(requestedPages == 2)
    cursorLoop = false
    let search = try await run("market", query: "keyword", online: true) as! [MacMarket.Row]
    precondition(search.count == 1 && search[0]["title"] as? String == "Other")
    let online = try await run("market", query: "ICE-X", online: true) as! [MacMarket.Row]
    precondition(requestedPages == 6)
    let remote = online.first { ($0["id"] as? String)?.hasPrefix("market-") == true }!["id"] as! String
    precondition(
      online.contains { $0["id"] as? String == remote && $0["available"] as? Bool == true && $0["iconUrl"] as? String == icon })
    try await expectError("busy") { try await run("download", remote, online: true, busy: true) }
    try await expectError("invalid") { try await run("download", remote, owner: "other", online: true) }
    try await expectError("busy") { try await run("remove", "ice-x", busy: true) }
    precondition(assetRequests == 0)
    asset["url"] = "https://other.invalid/payload"
    try await expectError("unavailable") { try await run("download", remote, online: true) }
    asset["url"] = assetURL.absoluteString
    asset["sha256"] = String(repeating: "0", count: 64)
    try await expectError("unavailable") { try await run("download", remote, online: true) }
    let mismatch = try await run("market", online: true) as! [MacMarket.Row]
    let blocked = mismatch.first { $0["id"] as? String == remote }!
    precondition(blocked["iconUrl"] == nil && blocked["available"] as? Bool == false && blocked["installed"] as? Bool == false)
    precondition((blocked["reason"] as? String)?.contains("校验") == true)
    try await expectError("invalid") { try await run("download", remote, online: true) }
    precondition(assetRequests == 0)
    asset["sha256"] = digest
    _ = try await run("market", online: true)
    print("PASS MacMarket mismatched release disabled before download, refreshed after repair")
    reply[reply.startIndex] ^= 1
    try await expectError("invalid") { try await run("download", remote, online: true) }
    reply = trusted
    _ = try await run("download", remote, online: true)
    _ = try await run("verifyLaunch", "ice-x")
    let downloaded = try await run("downloads") as! [MacMarket.Row]
    precondition(downloaded.count == 1 && downloaded[0]["id"] as? String == "ice-x")
    func icons(_ owner: String = "guest", refresh: Bool = true) async throws -> [String:String] {
      try await run("installedIcons", owner: owner, online: refresh) as! [String:String]
    }
    let visible = try await icons()
    precondition(visible == ["ice-x":icon])
    let cached = try await icons(refresh: false)
    precondition(cached == visible)
    let otherIcons = try await icons("second")
    precondition(otherIcons.isEmpty)
    for invalid in ["https://other.invalid/market-icons/" + app + "/123.jpg",
                    icon + "?token=secret", icon.replacingOccurrences(of: app, with: build)] {
      listing["iconUrl"] = invalid
      let filtered = try await icons()
      precondition(filtered.isEmpty)
    }
    listing["iconUrl"] = icon
    asset["sha256"] = String(repeating: "0", count: 64)
    let mismatched = try await icons()
    precondition(mismatched.isEmpty)
    asset["sha256"] = digest
    _ = try await run("download", remote, online: true)
    if !binding.isEmpty {
      listing["name"] = "Renamed by publisher"
      let renamed = try await run("market", online: true) as! [MacMarket.Row]
      precondition(renamed.contains { $0["id"] as? String == remote && $0["target"] as? String == "ice-x"
        && $0["available"] as? Bool == true })
      print("PASS renamed market project resolved by reviewed ID")
    }
    for profile in ReviewedApp.templates where !profile.marketId.isEmpty {
      let file = helpers.appendingPathComponent("PHub Lynx.app/Contents/Resources/" + profile.rawValue + "/main.lynx.bundle")
      let expected = try Data(contentsOf: file)
      func scan(_ project: String, _ bytes: Data) async -> String? {
        await withCheckedContinuation { continuation in
          market.scannedTarget(project: project, digest: profile.bundle, account: "guest", matches: { $0 == bytes }) {
            continuation.resume(returning: $0)
          }
        }
      }
      let matched = await scan(profile.marketId, expected)
      let foreign = await scan(UUID().uuidString, expected)
      let changed = await scan(profile.marketId, expected + Data([0]))
      precondition(matched == profile.rawValue && foreign == nil && changed == nil)
      print("PASS signed scan target", profile.rawValue)
    }
    print("PASS installed icons verified scope, URL, manifest and independent refresh")
    _ = try await run("market")
    try await expectError("invalid") { try await run("download", remote, online: true) }
    print("PASS MacMarket pagination, duplicate rows, cursor loop, query escaping, expired handles")
    print("PASS MacMarket bounded fixture transport, cross-origin + SHA rejects, canonical ID")
    print(
      "PASS MacMarket signed inventory, search, scope, stale request, install, tamper, repair, removal and launch"
    )
  }
}
