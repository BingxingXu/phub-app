import Foundation

@main
struct GameMigrations {
  static func main() throws {
    let root = URL(fileURLWithPath:CommandLine.arguments[1])
    let stage = CommandLine.arguments[2]
    let directory = root.appendingPathComponent("PHub/Chat-v1/" + MacConversations.hash("guest"))
    let file = directory.appendingPathComponent("preferences.json")
    if stage == "empty" {
      try FileManager.default.createDirectory(at:directory,withIntermediateDirectories:true)
      let legacy: [String:Any] = ["voice":false,"iceRole":"local:1","roles":[
        ["id":"local:1","name":"Player","description":"P","persona":"P","sevenSeat":"blue","seatVersion":UUID().uuidString]]]
      try JSONSerialization.data(withJSONObject:legacy).write(to:file)
    }
    let store = MacConversations(account:"guest",base:root)
    if stage == "empty" {
      let version = store.preferences.roles[0].seatVersion!
      _ = try store.saveGuestRole("local:1",name:"Changed",persona:"P")
      precondition(store.preferences.roles[0].seatVersion != version)
      let removed = MacConversations(account:"removed",base:root)
      try removed.update { $0 = store.preferences }
      try removed.update { $0.roles.removeAll() }
      precondition(MacConversations(account:"removed",base:root).preferences.iceRole == nil)
    }
    if stage == "other" {
      _ = try store.selectCompanion(["entryId":"other","id":"local:1"],apps:ReviewedApp.companions)
    }
    try store.update { $0.voice = true }
    let saved = MacConversations(account:"guest",base:root).preferences
    let role = saved.roles[0]
    let migrated = ["both","removed","restored"].contains(stage)
    let bound = stage=="partial" || migrated
    let installed = stage=="both" || stage=="restored"
    precondition(ReviewedApp.legacyTableID == (installed ? "puzzle" : nil))
    precondition(ReviewedApp.legacyCompanionID == (installed || stage=="partial" ? "runner" : nil))
    precondition((saved.iceRole == nil) == bound)
    precondition(saved.companionRoles?["runner"] == (bound ? "local:1" : nil))
    precondition(saved.companionRoles?["other"] == (stage=="empty" ? nil : "local:1"))
    precondition(role.seatBindings?["twin"] == nil)
    precondition(role.sevenSeat == (migrated ? nil : "blue"))
    precondition(role.seatBindings?["puzzle"]?.seat == (migrated ? "blue" : nil))
    precondition(MacConversations(account:"other",base:root).preferences.roles.isEmpty)
    if stage == "removed" || stage == "restored" {
      precondition(role.persona == "New")
      let expected = try String(contentsOf: root.appendingPathComponent("binding.txt"), encoding:.utf8)
      precondition(role.seatBindings?["puzzle"]?.version == expected)
    }
    if stage == "both" {
      var conflicting = saved
      conflicting.iceRole = MacRole.xiaopi.id
      conflicting.roles[0].sevenSeat = "red"
      conflicting.roles[0].seatVersion = UUID().uuidString
      precondition(conflicting.importLegacy())
      precondition(conflicting.companionRoles?["runner"] == "local:1")
      precondition(conflicting.roles[0].seatBindings?["puzzle"]?.seat == "blue")
      precondition(!conflicting.importLegacy())
      _ = try store.saveGuestRole("local:1",name:"Changed",persona:"New")
      let edited = store.preferences.roles[0].seatBindings?["puzzle"]
      precondition(edited?.seat == "blue" && edited?.version != role.seatBindings?["puzzle"]?.version)
      try edited!.version.write(to:root.appendingPathComponent("binding.txt"),atomically:true,encoding:.utf8)
    }
  }
}
