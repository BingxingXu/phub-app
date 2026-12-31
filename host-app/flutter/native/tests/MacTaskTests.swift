import Foundation

@main
private struct MacTaskTests {
  typealias Row = [String:Any]
  static func main() throws {
    let host = String(repeating:"a",count:32) + ".r2.cloudflarestorage.com"
    let suffix = "/abc?X-Amz-Signature=x"
    for address in ["https://" + host, "https://" + host.uppercased() + ":443"] {
      precondition(RigAgentJob.imageURL(address + suffix) != nil)
    }
    for address in ["http://" + host, "https://user@" + host, "https://" + host + ":999",
                    "https://" + host + ".example.org", "https://" + host + "#", "https://example.org"] {
      precondition(RigAgentJob.imageURL(address + suffix) == nil)
    }
    precondition(RigAgentJob.imageURL("https://" + host + "/asset") == nil)
    let root = FileManager.default.urls(for:.applicationSupportDirectory,in:.userDomainMask)[0]
    precondition(root.path.hasPrefix(ProcessInfo.processInfo.environment["CFFIXED_USER_HOME"]! + "/"))
    let instance = UUID().uuidString
    var owner = "A"
    let channel = RigAgentChannel(nil) { owner }
    func wait(_ predicate: () -> Bool) {
      let end = Date().addingTimeInterval(5)
      while !predicate() && Date() < end { RunLoop.main.run(until:Date().addingTimeInterval(0.01)) }
      precondition(predicate())
    }
    func request(_ value: Row, app: String = "demo") -> Row {
      var answer: String?
      let raw = String(decoding:try! JSONSerialization.data(withJSONObject:value),as:UTF8.self)
      channel.request(raw,app:app,instance:instance) { answer = $0 }
      wait { answer != nil }
      return try! JSONSerialization.jsonObject(with:Data(answer!.utf8)) as! Row
    }
    let list: Row = ["op":"list"]
    let install: Row = ["op":"install","id":"demo","files":["SKILL.md":"---\nname: demo\n---\nSay hi."],
                        "cmd":"close","owner":"B","instance":"spoof","root":"/","app":"foreign"]
    precondition(request(install)["ok"] as? Bool == true)
    precondition(request(list)["skills"] as? [String] == ["demo"])
    precondition(request(list,app:"foreign")["error"] as? String == "closed")
    precondition(request(["cmd":"pump","op":"pump"])["ok"] as? Bool == false)
    let run: Row = ["op":"run","skill":"demo","prompt":"Hi","tools":[]]
    let task = request(run)["task"] as! String
    var events = [Row]()
    let until = Date().addingTimeInterval(5)
    repeat {
      events += request(["op":"poll","task":task])["events"] as? [Row] ?? []
    } while !events.contains(where: { $0["type"] as? String == "error" }) && Date() < until
    precondition(events.contains(where: { $0["type"] as? String == "model" }))
    precondition(events.contains(where: { $0["code"] as? String == "unauthorized" }))
    let pending = request(run.merging(["mcp":true]) { _,v in v })["task"] as! String
    precondition(request(["op":"cancel","task":pending])["ok"] as? Bool == true)
    let canceled = request(["op":"poll","task":pending])["events"] as! [Row]
    precondition(canceled.last?["code"] as? String == "cancelled")
    var stale: String?
    channel.request(#"{"op":"list"}"#,app:"demo",instance:instance) { stale = $0 }
    channel.reset()
    owner = "B"
    wait { stale != nil }
    precondition(stale!.contains("closed") && request(list)["skills"] as? [String] == [])
    channel.reset()
    owner = "A"
    precondition(request(list)["skills"] as? [String] == ["demo"])
    channel.reset()
    print("PASS Apple task service, scope isolation, pump, cancellation, stale reply and download constraints")
  }
}
