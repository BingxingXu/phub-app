import Foundation

// Read exact same sealed legacy fixtures as the C++ replay reader.
@main
struct ReplayFormatCheck {
  static func main() throws {
    let root = URL(fileURLWithPath:CommandLine.arguments[1])
    let data = try Data(contentsOf:root.appendingPathComponent("cases.json"))
    let cases = try JSONSerialization.jsonObject(with:data) as! [[String:Any]]
    for test in cases {
      let store = MacReplays(owner:test["owner"] as! String,root:root)
      let rows = try store.handle(["action":"list"])["items"] as! [[String:Any]]
      precondition(rows.count == 1)
      let id = rows[0]["id"] as! String
      for (i, expected) in (test["expected"] as! [String]).enumerated() {
        let step = try store.handle(["action":"read","step":i,"id":id])
        precondition(step["text"] as? String == expected,"different text at \(i)")
        precondition(step["evidence"] as? [Int] == test["marks"] as? [Int])
      }
    }
    print("PASS Mac legacy replay from game events")
  }
}
