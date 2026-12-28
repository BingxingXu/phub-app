import Foundation

@main
struct DeviceUpdateSmoke {
  @MainActor static func main() async throws {
    let root = URL(fileURLWithPath:CommandLine.arguments[1])
    let receipt = try Data(contentsOf:root.appendingPathComponent("receipt"))
    let project = String(decoding:receipt,as:UTF8.self).components(separatedBy:"|")[1]
    let profile = ReviewedApp.templates.first { $0.marketId == project }!
    let id = profile.rawValue
    let folder = root.appendingPathComponent("PHubApps/" + id)
    try FileManager.default.createDirectory(at:folder,withIntermediateDirectories:true)
    let old = try Data(contentsOf:root.appendingPathComponent("baseline"))
    let original = try profile.engine == .Web ? old : Data(contentsOf:root.appendingPathComponent("app.json"))
    try old.write(to:folder.appendingPathComponent(profile.entrypoint))
    let manifest = folder.appendingPathComponent(profile.engine == .Web ? "index.html" : "app.json")
    if profile.engine == .Web {
      try Data(repeating:65,count:1024).write(to:folder.appendingPathComponent("minigame.js"))
    }
    try original.write(to:manifest)
    var update = receipt
    update.append(10)
    update.append(try Data(contentsOf:root.appendingPathComponent(profile.entrypoint)))
    let grant = LynxApproval.unpack(update,profile:profile)!.grant
    let support = root.appendingPathComponent("support")
    let store = DeviceMarket(bundle:root,support:support)
    let other = DeviceMarket(owner:String(repeating:"a",count:64),bundle:root,support:support)
    let catalog = store.catalog(hasLynx:true)
    precondition(catalog.contains(id))
    @MainActor func call(_ method:String, _ package:Data? = nil, busy:Bool = false,
                         current:@escaping @MainActor () -> Bool = {true}) async -> Result<Any,DeviceMarket.Failure> {
      await withCheckedContinuation { continuation in
        store.handle(method, args:method == "downloads" ? [:] : ["id":id], catalog:catalog,
                     replacement:package, current:current, active:{ _ in busy }) { continuation.resume(returning:$0) }
      }
    }
    @MainActor func scan(_ digest:String) async -> String? {
      await withCheckedContinuation { continuation in
        store.scannedTarget(project:profile.marketId,digest:digest,matches:{ grant.matches($0) },catalog:catalog) {
          continuation.resume(returning:$0)
        }
      }
    }
    guard case .failure(.busy) = await call("download",update,busy:true) else { fatalError() }
    var checks = 0
    guard case .failure(.account_changed) = await call("download",update,current:{ checks += 1; return checks == 1 })
    else { fatalError() }
    let unchanged = try store.launchTemplate(id,catalog:catalog)
    precondition(unchanged == old)
    _ = try await call("download",update).get()
    let restarted = DeviceMarket(bundle:root,support:support)
    let launched = try restarted.launchTemplate(id,catalog:catalog)
    if profile.engine == .Web {
      let document = try restarted.webUpdate(id,catalog:catalog)
      precondition(document == update)
    }
    let isolated = try other.launchTemplate(id,catalog:catalog)
    let embedded = try store.lynxEntry(id)
    precondition(launched == update && isolated == old && embedded == old)
    let rows = try await call("downloads").get() as! [DeviceMarket.Row]
    precondition(rows.first?["installed"] as? Bool == true)
    let directory: Result<Any,DeviceMarket.Failure> = await withCheckedContinuation { continuation in
      store.handle("market", args:[:], catalog:catalog, forDirectory:true, current:{true},active:{_ in false}) {
        continuation.resume(returning:$0)
      }
    }
    let offers = try directory.get() as! [DeviceMarket.Row]
    precondition(offers.contains { $0["id"] as? String == id && $0["_installedDigest"] as? String == grant.digest
      && $0["installed"] as? Bool == false })
    let matched = await scan(grant.digest)
    let stale = await scan(profile.bundle)
    precondition(matched == id && stale == nil)
    guard case .failure(.invalid) = await call("download",Data(update.dropLast())) else { fatalError() }
    precondition((try? store.launchTemplate(id,catalog:catalog)) == update)
    try Data("changed".utf8).write(to:manifest)
    precondition((try? store.launchTemplate(id,catalog:catalog)) == nil)
    try original.write(to:manifest)
    let installed = support.appendingPathComponent("PHub/Offline-v1/guest/" + id + ".phub")
    try Data(update.dropLast()).write(to:installed)
    precondition((try? store.verifyLaunch(id,catalog:catalog)) == nil)
    _ = try await call("download").get()
    precondition((try? store.launchTemplate(id,catalog:catalog)) == old)
    _ = try await call("download",update).get()
    _ = try await call("remove").get()
    precondition((try? store.launchTemplate(id,catalog:catalog)) == old)
    print("PASS iOS signed installation, owner switch, restart, scan, tamper refusal, repair and removal")
  }
}
