import Foundation
import CryptoKit

// Run in a sandboxed test parent with signed helpers. The catalog, release
// receipt and replacement are supplied independently of the test program.
@main
private struct MacUpdateTests {
  typealias Row = [String:Any]
  static func wait(_ runtime: RuntimeManager, _ ready: () -> Bool) {
    let deadline = Date().addingTimeInterval(30)
    while !ready() {
      if Date() > deadline { fatalError("runtime timeout: \(runtime.snapshot())") }
      RunLoop.main.run(until: Date().addingTimeInterval(0.03))
    }
  }
  static func main() throws {
    let root = Bundle.main.resourceURL!
    let proof = try String(contentsOf: root.appendingPathComponent("receipt"), encoding:.utf8)
    let script = try Data(contentsOf:root.appendingPathComponent("replacement"))
    let fields = proof.components(separatedBy:"|")
    let project = fields[1], release = fields[2], build = fields[3]
    let app = ReviewedApp.templates.first { $0.marketId == project }!
    let grant = LynxApproval(proof, profile:app, release:release, build:build)!
    precondition(grant.matches(script) && grant.digest != app.bundle)
    let origin = URL(string:"https://fixture.invalid")!
    let base = origin.absoluteString + "/distribution/v1/apps/" + project
    let asset = base + "/assets/" + release + "/" + app.entrypoint
    let remote: Row = ["id":project,"name":"New release","releaseId":release,"buildId":build,"manifestUrl":base+"/manifest"]
    let file: Row = ["path":app.entrypoint,"sha256":grant.digest,"bytes":script.count,"url":asset]
    var manifest: Row = ["schemaVersion":1,"public":true,"appId":project,"releaseId":release,"buildId":build,
                         "entrypoint":app.entrypoint,"files":[file]]
    if app.engine == .Web {
      manifest["webApproval"] = proof
      manifest["artifactType"] = "minigame"
      manifest["miniGame"] = ["protocol":1,"mode":"html","renderer":"web","engine":"none","deviceOrientation":"portrait","webOnly":true] as Row
    } else { manifest["lynxApproval"] = proof }
    let market = MacMarket { url, _, finish in
      if url.absoluteString == asset { return finish(script) }
      let row: Row = url.absoluteString == base+"/manifest" ? manifest : ["apps":[remote]]
      finish(try! JSONSerialization.data(withJSONObject:row))
    }
    let runtime = RuntimeManager(contents:Bundle.main.bundleURL.appendingPathComponent("Contents"))
    defer { runtime.shutdown() }
    let account = UUID().uuidString
    let owner = SHA256.hash(data:Data(account.utf8)).map { String(format:"%02x",$0) }.joined()
    let save = FileManager.default.urls(for:.applicationSupportDirectory,in:.userDomainMask)[0]
      .appendingPathComponent("PHub/web-v1/" + owner + "/" + app.rawValue + ".json")
    func checkDocument(_ expected:String) throws {
      let state = try JSONSerialization.jsonObject(with:Data(contentsOf:save)) as? Row
      precondition(state?["release"] as? String == expected)
    }
    func run(_ method:String, _ id:String, _ other:Bool = false) throws -> Any {
      let user = other ? account + "-other" : account
      var result: Result<Any,BusinessError>?
      market.handle(method,args:["id":id,"scope":user],account:user,origin:origin,token:nil,
                    active:runtime.running,isCurrent:{true}) { result = $0 }
      wait(runtime) { result != nil }
      return try result!.get()
    }
    let listings = try run("market","") as! [Row]
    let row = listings.first { $0["remote"] as? Bool == true && $0["target"] as? String == app.rawValue }!
    precondition(row["available"] as? Bool == true)
    _ = try run("download",row["id"] as! String)
    defer { _ = try? run("remove",app.rawValue) }
    let updated = try run("resolveLaunch",app.rawValue) as! MacMarket.Replacement
    let untouched = try run("resolveLaunch",app.rawValue,true)
    precondition(updated.scriptHash == grant.digest && untouched as? Bool == true)
    func scan(_ digest:String, _ owner:String) -> String? {
      var result:String?
      var finished = false
      market.scannedTarget(project:project,digest:digest,account:owner,matches:{ data in
        SHA256.hash(data:data).map { String(format:"%02x",$0) }.joined() == digest
      }) { result = $0; finished = true }
      wait(runtime) { finished }
      return result
    }
    precondition(scan(grant.digest,account) == app.rawValue)
    precondition(scan(app.bundle,account) == nil)
    precondition(scan(grant.digest,account + "-other") == nil)
    precondition(scan(app.bundle,account + "-other") == app.rawValue)
    print("PASS scan matches account-local executable bytes")
    let refreshed = try run("market","") as! [Row]
    precondition(refreshed.contains { $0["remote"] as? Bool == true && $0["installed"] as? Bool == true })
    var progress: [String:String] = [:]
    runtime.onVisit = { scope, id, instance, frame in
      if scope == owner && id == app.rawValue { progress[instance] = frame }
    }
    runtime.onProgress = { scope, id, instance, frame in
      if scope == owner && id == app.rawValue { progress[instance] = frame }
    }
    func launch(_ hash:String?, expect:String) throws {
      _ = try runtime.open(id:app.rawValue,requestId:UUID().uuidString,storageKey:owner,approvedFile:hash == nil ? nil : updated.file,approvedHash:hash)
      wait(runtime) {
        let state = runtime.snapshot().first?["state"] as? String
        precondition(expect == "failed" || state != "failed", "unexpected launch failure")
        return state == expect
      }
      if expect == "ready" {
        let state = runtime.snapshot().first!
        precondition(state["firstScreen"] as? Bool == true && state["bridged"] as? Bool == true)
        if app.engine == .Web, hash != nil, let expected = ProcessInfo.processInfo.environment["PHUB_TEST_PROGRESS"] {
          let instance = state["sessionId"] as! String
          wait(runtime) { progress[instance] == expected }
          print("PASS Web SDK progress delivered to current session")
        }
        if app.role == .media {
          var permissions: Any?
          var completed = false
          runtime.permissions(revoke:nil) { permissions = $0; completed = true }
          wait(runtime) { completed }
          precondition((permissions as? [Row])?.isEmpty == true, "unexpected inherited media grant")
          var revoked: Bool?
          runtime.permissions(revoke:UUID().uuidString) { revoked = $0 as? Bool }
          wait(runtime) { revoked != nil }
          precondition(revoked == false)
          print("PASS fresh media session has no grants and refuses stale revocation")
        }
        try runtime.close(id:app.rawValue,sessionId:state["sessionId"] as! String,generation:state["generation"] as! Int)
      }
      wait(runtime) { !runtime.hasActive }
    }
    try launch(updated.fileHash,expect:"ready")
    if app.engine == .Web { try checkDocument("updated") }
    print("PASS signed replacement first screen and bridge, independent owner")
    try launch(String(repeating:"0",count:64),expect:"failed")
    print("PASS mismatched parent file hash refused")
    _ = try run("download",app.rawValue)
    let baseline = try run("resolveLaunch",app.rawValue)
    precondition(baseline as? Bool == true)
    try launch(nil,expect:"ready")
    if app.engine == .Web {
      try checkDocument("restored")
      try FileManager.default.removeItem(at:save)
      print("PASS updated HTML wrote account-local data and embedded HTML read it")
    }
    print("PASS embedded rollback first screen and bridge")
  }
}
