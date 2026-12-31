import Foundation
@main
struct OwnerMarketTests {
  static func main() throws {
    let ownerID = UUID().uuidString
    var login: [String:Any] = ["access_token":"first", "refresh_token":"rotate", "expires_in":3600,
        "user":["id":ownerID, "email":"test@example.invalid", "user_metadata":["name":" Name "]]]
    let credentials = try JSONSerialization.data(withJSONObject: login)
    guard let session = MacAccount.parse(credentials, previous:nil) else { fatalError("login") }
    precondition(session.name == "Name" && session.id == ownerID)
    login.removeValue(forKey:"user")
    login["refresh_token"] = "rotated"
    let rotation = try JSONSerialization.data(withJSONObject: login)
    let next = MacAccount.parse(rotation, previous:session)
    precondition(next?.refresh == "rotated" && next?.id == ownerID && next?.email == session.email)
    login["user"] = ["id":UUID().uuidString]
    let changed = try JSONSerialization.data(withJSONObject: login)
    precondition(MacAccount.parse(changed, previous:session) == nil)
    let app = ReviewedApp.templates[0]
    let root = URL(string:"https://example.invalid")!
    let release = UUID().uuidString, build = UUID().uuidString
    let path = root.absoluteString + "/distribution/v1/apps/" + app.marketId
    var row = ["id":app.marketId,"name":"Renamed","releaseId":release,"buildId":build,"manifestUrl":path+"/manifest"]
    var file: [String:Any] = ["path":"main.lynx.bundle","bytes":4,"sha256":app.bundle,
                              "url":path+"/assets/"+release+"/main.lynx.bundle"]
    var manifest: [String:Any] = ["appId":app.marketId,"releaseId":release,"buildId":build,
                                  "schemaVersion":1,"entrypoint":"main.lynx.bundle"]
    let market = OwnerMarket()
    var revoked = false, current = true, loop = false, reads = 0
    func call(_ method: String, _ id: String = "", scope: String = "first") throws -> Any {
      var response: Result<Any,BusinessError>?
      let args = method == "openPrivate" ? ["scope":scope,"id":id] : ["scope":scope,"query":""]
      market.request(method, args:args, origin:root, available:["approved"], current:{ current }, fetch:{ url, done in
        var body: [String:Any]
        if url.path == "/api/host/market/private" {
          body = ["apps":[],"nextCursor":release]
          if url.query?.contains("after=") == true && !loop { body = ["apps":revoked ? [] : [row]] }
        } else {
          precondition(url.absoluteString == path + "/manifest")
          reads += 1
          body = manifest
          body["files"] = [file]
        }
        done(.success(try! JSONSerialization.data(withJSONObject:body)))
      }, match:{ project,entry,done in
        done(project == app.marketId && entry.matches(Data("demo".utf8)) ? app.rawValue : nil)
      }, reply: { response = $0 })
      return try response!.get()
    }
    func listed() throws -> String {
      let rows = try call("privateMarket") as! [[String:Any]]
      precondition(rows.count == 1 && rows[0]["private"] as? Bool == true && rows[0]["manifestUrl"] == nil)
      return rows[0]["id"] as! String
    }
    func denied(_ action: () throws -> Any) {
      do { _ = try action(); fatalError("unauthorized launch") } catch {}
    }
    let id = try listed()
    denied { try call("openPrivate",id,scope:"other") }
    denied { try call("openPrivate",app.rawValue) }
    let opened = try call("openPrivate",id)
    precondition(opened as? String == "approved" && reads == 1)
    revoked = true
    denied { try call("openPrivate",id) }
    precondition(reads == 1)
    revoked = false
    row["buildId"] = UUID().uuidString
    denied { try call("openPrivate",id) }
    row["buildId"] = build
    let fresh = try listed()
    denied { try call("openPrivate",id) }
    manifest["public"] = true
    denied { try call("openPrivate",fresh) }
    manifest["public"] = nil
    manifest["releaseId"] = UUID().uuidString
    denied { try call("openPrivate",fresh) }
    manifest["releaseId"] = release
    file["sha256"] = String(repeating:"0",count:64)
    denied { try call("openPrivate",fresh) }
    loop = true
    denied { try call("privateMarket") }
    loop = false
    current = false
    denied { try call("privateMarket") }
    print("PASS owner pagination, private manifest, identity, stale selection, revocation and pinned source")
  }
}
