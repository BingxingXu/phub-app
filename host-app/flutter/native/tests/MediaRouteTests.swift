import Foundation

@main enum MediaRouteTests {
  static func main() throws {
    let data = try Data(contentsOf: URL(fileURLWithPath: "native/tests/VideoMetadata.json"))
    let fixture = try JSONSerialization.jsonObject(with: data) as! [String:[String:Any]]
    let safe = MediaMetadata.sanitize(fixture["cached"]!)
    assert(NSDictionary(dictionary:safe).isEqual(to: fixture["expected"]!))
    assert(NSDictionary(dictionary:MediaMetadata.sanitize(safe)).isEqual(to:safe))
    assert(MediaMetadata.text("  //example.invalid/secret") == nil)
    assert(MediaMetadata.text("Access_TOKEN=secret") == nil)
    assert(MediaMetadata.text("Opening scene") == "Opening scene")
    print("PASS cached video metadata filtering")
    let raw = UUID().uuidString, candidate = UUID().uuidString
    let focus = MediaRoute.Focus()
    let pageWithPlayer = MediaRoute(current: { true }, video: { op, key, reply in
      if op == "inventory" { reply(["handles":[candidate]]) }
      else if op.hasPrefix("player:") { reply(["same":key == raw]) }
      else { reply(["candidate":candidate,"authorizedSourceId":raw]) }
    }, permissions: { _, reply in reply([]) })
    var alias = ""
    MediaRoute.video([pageWithPlayer], "read", "", focus:focus) {
      alias = $0?["authorizedSourceId"] as! String
      assert(alias != raw)
    }
    MediaRoute.video([pageWithPlayer], "download", candidate, focus:focus) {
      assert($0?["authorizedSourceId"] == nil)
    }
    MediaRoute.video([pageWithPlayer], "player:state", alias, focus:focus) {
      assert($0?["same"] as? Bool == true)
    }
    print("PASS downloading preserves the original control alias")
    let first = UUID().uuidString, second = UUID().uuidString
    var calls = [String]()
    var stale = false
    var pending: (([String:Any]?) -> Void)?
    func page(_ id: String, _ handle: String, delay: Bool = false) -> MediaRoute {
      MediaRoute(current: { !stale }, video: { op, key, reply in
        if op == "inventory" {
          assert(key.isEmpty)
          if delay { pending = reply } else { reply(["handles":[handle]]) }
        } else if op == "read" {
          reply(["jobs":[["id":handle]], "candidate":handle, "mediaTitle":id])
        } else {
          calls.append(id + op)
          reply(["answer":key])
        }
      }, permissions: { revoke, reply in
        if let revoke {
          calls.append(id + "revoke")
          reply(revoke == handle)
        } else { reply([["grantId":handle, "appId":id]]) }
      })
    }
    let pages = [page("A",first), page("B",second)]
    var replies = 0
    MediaRoute.video(pages, "read", "") { row in
      assert((row?["jobs"] as? [[String:Any]])?.count == 2)
      assert(row?["candidate"] as? String == first && row?["mediaTitle"] as? String == "A")
      replies += 1
    }
    MediaRoute.video(pages, "inspection", second) { row in
      assert(row?["answer"] as? String == second)
      replies += 1
    }
    MediaRoute.permissions(pages, nil) { rows in
      assert((rows as? [[String:Any]])?.count == 2)
      replies += 1
    }
    MediaRoute.permissions(pages, second) { value in
      assert(value as? Bool == true)
      replies += 1
    }
    // A closed page's last handle may still be on screen when only B remains.
    let remaining = [page("B", second)]
    let operations = ["download", "downloadUnmetered", "inspect", "inspection", "prepStart", "prepNext",
                      "pause", "resume", "discard"]
    var singleReplies = 0
    for operation in operations {
      MediaRoute.video(remaining, operation, first) { row in
        assert(row == nil, "cross-page handle sent to remaining page")
        singleReplies += 1
      }
    }
    assert(calls == ["Binspection","Brevoke"])
    MediaRoute.video(remaining, "prepNext", second) { row in
      assert(row?["answer"] as? String == second)
      singleReplies += 1
    }
    assert(calls.removeLast() == "BprepNext" && singleReplies == operations.count + 1)
    let duplicate = [page("A",first),page("B",first)]
    MediaRoute.video(duplicate, "download", first) { assert($0 == nil); replies += 1 }
    MediaRoute.permissions(duplicate, first) { assert($0 as? Bool == false); replies += 1 }
    MediaRoute.video(pages, "discard", UUID().uuidString) { assert($0 == nil); replies += 1 }
    MediaRoute.video([page("A",first),page("B",second,delay:true)], "pause", first) {
      assert($0 == nil)
      replies += 1
    }
    stale = true
    pending?(["handles":[second]])
    pending?(["handles":[second]])
    assert(replies == 8 && calls == ["Binspection","Brevoke"])
    print("PASS media handles, grant ownership, duplicate and stale session refusal")
  }
}
