import Foundation

@main
private struct MacDeviceTests {
  static func main() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let first = SavedDevices(owner:"A", base:root)
    let second = SavedDevices(owner:"B", base:root)
    let id = UUID()
    let key = first.key(id)
    let binding = String(repeating:"a", count:64)
    try first.update(key, name:"Test", binding:binding)
    let row = try first.radioRecords().first!
    let other = try second.radioRecords()
    precondition(key != id.uuidString && key != second.key(id) && other.isEmpty)
    precondition(row["id"] as? String == key && row["installation"] as? String == binding)
    try first.update(key, name:nil)
    let records = try first.radioRecords()
    let links = try first.bindings()
    precondition(records.isEmpty && links.isEmpty)
    let inactive = MacDevices(owner:"A") { false }
    let denied = try inactive.handle(["page":"devices","action":"radioSave","key":key,"name":"no"])
    precondition(denied == nil)
    print("Apple bookmark isolation, deletion and inactive owner checks passed")
  }
}
