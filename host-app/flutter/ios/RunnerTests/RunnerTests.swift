import Flutter
import UIKit
import XCTest
@testable import Runner

final class RunnerTests: XCTestCase {
  func testVideoEvidenceAfterSeekAndAtBoundaries() throws {
    var notes = VideoNotes()
    notes.narration = [.init(start: 40, end: 300, text: "画面"), .init(start: 300, end: 400, text: "转场")]
    notes.dialogue = [.init(start: 100, end: 200, text: "对白")]
    try notes.validate()
    XCTAssertEqual(notes.evidence(300)["narration"]?.last?.last as? String, "转场")
    XCTAssertEqual(notes.evidence(8400)["narration"]?.count, 0)
    XCTAssertEqual(notes.evidence(100)["dialogue"]?.first?.last as? String, "对白")
    XCTAssertEqual(notes.evidence(200)["narration"]?.count, 1)
    XCTAssertEqual(notes.evidence(39)["narration"]?.count, 0)
    notes.narration.append(.init(start: 399, end: 500, text: "重叠"))
    XCTAssertThrowsError(try notes.validate())
  }

  func testVideoBrightnessUsesAndroidRGBWeights() throws {
    for (pixel,expected) in [([UInt8(255),0,0,255],0.2126),([0,255,0,255],0.7152),([0,0,255,255],0.0722)] as [([UInt8],Double)] {
      let space = try XCTUnwrap(CGColorSpace(name: CGColorSpace.sRGB))
      let provider = try XCTUnwrap(CGDataProvider(data: Data(pixel) as CFData))
      let image = try XCTUnwrap(CGImage(width:1,height:1,bitsPerComponent:8,bitsPerPixel:32,bytesPerRow:4,
        space:space,bitmapInfo:CGBitmapInfo(rawValue:CGImageAlphaInfo.premultipliedLast.rawValue),
        provider:provider,decode:nil,shouldInterpolate:false,intent:.defaultIntent))
      XCTAssertEqual(try AppleVideos.brightness(image),expected,accuracy:0.001)
    }
  }

  @MainActor
  func testScoreboardIsScopedAndRevokesPendingRead() throws {
    let base = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: base) }
    guard let counter = ReviewedCounter.all.first else { throw XCTSkip("No bundled service") }
    let install = MacServiceInstallation(owner: "first", counter: counter, base: base)
    let session = MacServiceSession(install: install, current: { true }, role: "local", localReady: { true })
    session.open {}
    defer { session.close() }
    func perform(_ action: String) throws {
      try session.perform(action, sequence: XCTUnwrap(session.snapshot["sequence"] as? Int))
    }
    try perform("install")
    XCTAssertNil(MacServiceInstallation(owner: "second", counter: counter, base: base).installed)
    XCTAssertThrowsError(try perform("start"))
    try perform("authorize")
    try perform("start")
    try perform("increment")
    XCTAssertThrowsError(try session.perform("increment", sequence: 0))
    try perform("grantRead")
    XCTAssertNil(session.claim(role: "other", local: true) {})
    XCTAssertNil(session.claim(role: "local", local: false) {})
    var cancelled = false
    let grant = try XCTUnwrap(session.claim(role: "local", local: true) { cancelled = true })
    grant.read { XCTAssertEqual($0, ["score": 1, "revision": 1]) }
    grant.read { XCTAssertNil($0) }
    NotificationCenter.default.post(name: UIApplication.willResignActiveNotification, object: nil)
    XCTAssertTrue(cancelled)
    XCTAssertFalse(session.running)
    XCTAssertFalse(grant.valid)
    XCTAssertNil(grant.value)
    XCTAssertThrowsError(try perform("start"))
    XCTAssertNil(Scoreboard().perform(["op": "start", "serviceId": counter.id, "package": Data("invalid".utf8).base64EncodedString()]))
  }

  @MainActor
  func testLiveCoachRequiresConsentAndCurrentPageBeforeAudio() {
    let coach = MacLiveCoach()
    for (consent, current) in [(false, true), (true, false)] {
      XCTAssertThrowsError(try coach.start(origin: URL(string:"https://example.invalid"), token:"placeholder",
        expiresAt: Date().timeIntervalSince1970 + 60, initial: [:], consent: consent,
        current: { current }, status: { _ in XCTFail() }, ended: { _ in XCTFail() })) {
        XCTAssertEqual(($0 as? BusinessError)?.code, "unauthorized")
      }
    }
  }

  func testApplicationProxyValidation() throws {
    XCTAssertEqual(try HostProxy.normalize(""), "system")
    XCTAssertEqual(try HostProxy.normalize("LOCALHOST:7890"), "http://localhost:7890")
    XCTAssertEqual(try HostProxy.normalize("socks5://[::1]:1080"), "socks5://[::1]:1080")
    for address in ["user@localhost:8080", "https://localhost:90", "localhost:0", "proxy:99/p", "proxy:65536", "[:::]:80"] {
      XCTAssertThrowsError(try HostProxy.normalize(address))
    }
  }

  func testDeviceBookmarksArePrivateAndScoped() throws {
    let base = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: base) }
    let first = SavedDevices(owner: "one", base: base)
    let second = SavedDevices(owner: "two", base: base)
    let id = UUID()
    XCTAssertNotEqual(first.key(id), second.key(id))
    try first.update(first.key(id), name: "设备")
    XCTAssertTrue(try second.radioRecords().isEmpty)
    let row = try XCTUnwrap(first.radioRecords().first)
    XCTAssertEqual(row["title"] as? String, "设备")
    XCTAssertEqual(row["id"] as? String, first.key(id))
    XCTAssertNotEqual(row["id"] as? String, id.uuidString)
    let token = String(repeating: "a", count: 64)
    try first.update(first.key(id), name: "设备", binding: token)
    XCTAssertEqual(try first.read().count, 1)
    XCTAssertEqual(try first.bindings()[first.key(id)], token)
    XCTAssertEqual(try first.radioRecords().first?["installation"] as? String, token)
    XCTAssertTrue(try second.bindings().isEmpty)
    XCTAssertThrowsError(try first.update(first.key(id), name: "设备", binding: "bad"))
    try first.update(first.key(id), name: nil)
    XCTAssertTrue(try first.radioRecords().isEmpty)
    XCTAssertTrue(try first.bindings().isEmpty)
  }

  func testCompanionReplyRequiresCompleteTransportAndStream() throws {
    let delta = #"data: {"choices":[{"delta":{"content":"第一步"}}]}"# + "\n\n"
    func parse(_ data: String, status: Int = 200) throws -> String {
      try BundledRig.gameReply(status: status, data: Data(data.utf8))
    }
    XCTAssertEqual(try parse(delta + "data: [DONE]\n\n"), "第一步")
    XCTAssertThrowsError(try parse(delta))
    let json = #"{"choices":[{"message":{"content":"最终结果"}}]}"#
    XCTAssertEqual(try parse(json), "最终结果")
    XCTAssertThrowsError(try parse(json, status: 401))
    XCTAssertThrowsError(try parse(json, status: 429))
    XCTAssertThrowsError(try BundledRig.gameReply(status: 200, data: Data([0xFF])))
  }

  func testCustomCompanionIsolatesEndpointAndSecret() throws {
    let endpoint = try HostCustomModel(address: "https://example.org/v1/", model: "example", secret: "private-key")
    XCTAssertEqual(endpoint.address, "https://example.org/v1/chat/completions")
    let request = try endpoint.request(persona: "角色", prompt: "开始")
    XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer private-key")
    let body = try XCTUnwrap(request.httpBody)
    XCTAssertFalse(String(decoding: body, as: UTF8.self).contains("private-key"))
    let data = try XCTUnwrap(JSONSerialization.jsonObject(with: body) as? [String: Any])
    XCTAssertNil(data["characterId"])
    XCTAssertEqual((data["messages"] as? [[String: String]])?.compactMap { $0["role"] }, ["system","user"])
    XCTAssertThrowsError(try endpoint.request(persona: "", prompt: "/score"))
    for bad in ["http://example.org", "https://usr@example.org", "https://example.org?key", "https://example.org/#a"] {
      XCTAssertThrowsError(try HostCustomModel(address: bad, model: "model", secret: "key"))
    }
    XCTAssertThrowsError(try HostCustomModel(address: endpoint.address, model: "model", secret: "a\r\nb"))
  }

  func testCloudChatModelFilteringAndSelection() throws {
    let models = MacAccount.parseChatModels([
      ["type":"chat", "model_id":"one", "enabled":false],
      ["type":"voice", "model_id":"two"],
      ["type":"chat", "model_id":"three", "display_name":" "],
      ["type":"chat", "model_id":"three"]
    ])
    XCTAssertEqual(models, [["id":"three", "label":"three"]])
    let request = try RigCloud.request(origin: URL(string:"https://example.org"), token:"token",
      model:"three", role:"role", persona:"", prompt:"hello")
    let data = try XCTUnwrap(request.httpBody)
    let body = try XCTUnwrap(JSONSerialization.jsonObject(with:data) as? [String:Any])
    XCTAssertEqual(body["model"] as? String, "three")
  }

  func testCloudCompanionOnlySendsCurrentPromptAndRejectsLocalInputs() throws {
    let origin = URL(string: "https://workbench.example")!
    func request(_ role: String, _ prompt: String, _ endpoint: URL?) throws -> URLRequest {
      try RigCloud.request(origin: endpoint, token: "test-token", model: "chat", role: role, persona: "测试",
        prompt: prompt)
    }
    XCTAssertThrowsError(try request("local:123", "hello", origin))
    XCTAssertThrowsError(try request("role", "/score", origin))
    XCTAssertThrowsError(try request("role", "hello", URL(string: "http://workbench.example")))
    let api = try request("role", "next", origin)
    XCTAssertEqual(api.url?.path, "/v1/chat/completions")
    XCTAssertEqual(api.value(forHTTPHeaderField: "Accept"), "text/event-stream")
    let body = try XCTUnwrap(api.httpBody)
    let row = try XCTUnwrap(JSONSerialization.jsonObject(with: body) as? [String: Any])
    let messages = try XCTUnwrap(row["messages"] as? [[String: String]])
    XCTAssertEqual(messages.compactMap { $0["content"] }, ["测试", "next"])
    XCTAssertTrue(messages.allSatisfy { $0["image"] == nil })
  }

  func testScanBindsOriginBuildAndLocalBytes() throws {
    let origin = URL(string: "https://workbench.example:8443")!
    let id = UUID().uuidString
    let proof = "\(id).123.\(String(repeating: "A", count: 43)).4"
    let base = "\(origin)/development/v2/apps/\(id)/\(id)/\(proof)"
    let raw = base + "/manifest"
    let locator = try ScanLocator(raw, origin: origin)
    XCTAssertThrowsError(try ScanLocator(raw + "?token=value", origin: origin))
    XCTAssertThrowsError(try ScanLocator(raw.replacingOccurrences(of: ":8443", with: ""), origin: origin))
    XCTAssertThrowsError(try ScanLocator(raw.replacingOccurrences(of: ".4/", with: ".16/"), origin: origin))
    let asset = base.replacingOccurrences(of: "/v2/", with: "/v1/") + "/assets/main.lynx.bundle"
    let file: [String: Any] = ["url": asset, "path": "main.lynx.bundle", "bytes": 3,
      "sha256": "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"]
    var manifest: [String: Any] = ["schemaVersion": 2, "appId": id, "releaseId": id, "buildId": id,
                                   "entrypoint": "main.lynx.bundle", "files": [file]]
    let data = try JSONSerialization.data(withJSONObject: manifest)
    XCTAssertThrowsError(try locator.entry(data, authenticated: false))
    let entry = try locator.entry(data, authenticated: true)
    XCTAssertTrue(entry.matches(Data("abc".utf8)))
    XCTAssertFalse(entry.matches(Data("abd".utf8)))
    manifest["buildId"] = UUID().uuidString
    XCTAssertThrowsError(try locator.entry(JSONSerialization.data(withJSONObject: manifest), authenticated: true))
  }


  @MainActor
  private func invoke(_ root: RuntimeHost, _ method: String, _ args: [String: Any]? = nil) -> Any? {
    let call = FlutterMethodCall(methodName: method, arguments: args)
    var replies = [Any?]()
    AppDelegate.handleRuntime(call, root: root) { replies.append($0) }
    XCTAssertEqual(replies.count, 1)
    return replies.first ?? nil
  }

  @MainActor
  func testRuntimeRejectsMissingIDAndExternalCode() {
    let root = RuntimeHost()
    XCTAssertEqual((invoke(root, "grants") as? [[String: Any]])?.count, 0)
    XCTAssertEqual(invoke(root, "revoke", ["grantId": UUID().uuidString]) as? Bool, false)
    XCTAssertEqual((invoke(root, "revoke", ["id": "bililite"]) as? FlutterError)?.code, "invalid")
    let rejected: [[String: Any]?] = [
      nil, ["path": "untrusted.js"],
      ["id": "phaser-stars", "path": "untrusted.js"],
      ["id": "meow-html", "url": "file:///tmp/other.html"],
    ]
    for arguments in rejected {
      XCTAssertEqual((invoke(root, "open", arguments) as? FlutterError)?.code, "invalid")
    }
    if !root.catalog.contains("orbit-tap") {
      XCTAssertEqual((invoke(root, "open", ["id":"orbit-tap"]) as? FlutterError)?.code, "unavailable")
    }
    for id in ["../orbit-tap", "../phaser-stars", "https://example.invalid/"] {
      XCTAssertEqual((invoke(root, "open", ["id": id]) as? FlutterError)?.code, "unavailable")
    }
    XCTAssertTrue(root.snapshot.isEmpty)
  }

  @MainActor
  func testOrbitRequiresSignedResourcesAndRejectsStaleHandles() throws {
    let root = RuntimeHost()
    guard root.catalog.contains("orbit-tap") else {
      XCTAssertNil(root.open("orbit-tap"))
      return
    }
    let state = try XCTUnwrap(root.open("orbit-tap"))
    let sequence = try XCTUnwrap(state["seq"] as? Int64)
    XCTAssertFalse(state["firstScreen"] as? Bool ?? true)
    XCTAssertFalse(root.close("orbit-tap", sequence: sequence + 1))
    XCTAssertTrue(root.close("orbit-tap", sequence: sequence))
    XCTAssertNil(root.focus("orbit-tap", sequence: sequence))
    XCTAssertNil(root.cards["orbit-tap"])
  }

  @MainActor
  func testRuntimeOpensAndClosesGameWithoutFlutterHome() {
    let root = RuntimeHost()
    root.attachHome(nil)
    let id = "phaser-stars"
    XCTAssertTrue((invoke(root, "catalog") as? [String])?.contains(id) == true)
    guard let initial = invoke(root, "open", ["id": id]) as? [String: Any],
          let seq = initial["seq"] as? Int64 else {
      return XCTFail("missing built-in game")
    }
    XCTAssertEqual(initial["running"] as? Bool, true)
    XCTAssertEqual(initial["id"] as? String, id)
    let active = root.topViewController
    let home = UIViewController()
    root.attachHome(home)
    XCTAssertTrue(root.topViewController === active)
    var requests = 0
    root.tasksRequested = { requests += 1 }
    root.showTasks()
    XCTAssertEqual(requests, 1)
    XCTAssertTrue(root.topViewController === home)
    let staleFocus = invoke(root, "focus", ["id": id, "seq": seq + 1])
    XCTAssertEqual((staleFocus as? FlutterError)?.code, "stale_session")
    XCTAssertTrue(root.topViewController === home)
    XCTAssertNotNil(invoke(root, "focus", ["id": id, "seq": seq]) as? [String: Any])
    XCTAssertTrue(root.topViewController === active)
    let reopened = invoke(root, "open", ["id": id]) as? [String: Any]
    XCTAssertEqual(reopened?["seq"] as? Int64, seq)
    let snapshot = invoke(root, "snapshot") as? [[String: Any]]
    XCTAssertEqual(snapshot?.count, 1)
    XCTAssertEqual(snapshot?.first?["seq"] as? Int64, seq)
    let stale = invoke(root, "close", ["id": id, "seq": seq + 1])
    XCTAssertEqual((stale as? FlutterError)?.code, "stale_session")
    XCTAssertNil(invoke(root, "close", ["id": id, "seq": seq]))
    let duplicate = invoke(root, "close", ["id": id, "seq": seq])
    XCTAssertEqual((duplicate as? FlutterError)?.code, "stale_session")
  }

  @MainActor
  func testGuestBusinessScopesRolesAndSettings() throws {
    let base = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: base) }
    let store = MacConversations(account: "guest", base: base)
    let local = try store.saveGuestRole(nil, name: "本地", persona: "简洁")
    let business = DeviceBusiness(store: store)
    func call(_ method: String, arguments: [String: Any] = [:]) -> Any? {
      let request = FlutterMethodCall(methodName: method, arguments: arguments)
      var replies = [Any?]()
      business.handle(request, catalog: []) { replies.append($0) }
      XCTAssertEqual(replies.count, 1)
      return replies.first ?? nil
    }

    let initial = try XCTUnwrap(call("state") as? [String: Any])
    let scope = try XCTUnwrap(initial["scope"] as? String)
    let chats = ["conversations", "allConversations", "chatScene", "threads", "newThread", "replayVoice"]
    var services = ["services", "serviceList", "builtInServices"]
    if ReviewedCounter.all.contains(where: { MacServiceInstallation(owner: "guest", counter: $0).available }) { services.append("scoreSession") }
    if DeviceBusiness.supportsQwen { services.append("profile.model") }
    let custom = DeviceBusiness.supportsRemote ? ["profile.api"] : []
    XCTAssertEqual(initial["capabilities"] as? [String], ["voice"] + chats + services + custom + HostPreferences.capabilities)
    XCTAssertEqual(initial["cloudReady"] as? Bool, false)
    XCTAssertEqual(initial["engine"] as? String, "local")
    let pages = ["voice", "profile.voice", "profile.lexicon", "roles", "localRoles", "rolePhotoEdit", "roleVoice", "rolePortrait", "role.create", "role.edit", "shareText", "devices", "sharedBle", "bleSession", "bleProbe", "deviceList"]
    let presenter = UIViewController()
    business.presenter = presenter
    let state = try XCTUnwrap(call("state") as? [String: Any])
    var expected = pages + chats + services + custom + HostPreferences.capabilities
    if DeviceBusiness.supportsQwen || DeviceBusiness.supportsRemote { expected.append("pickChatImage") }
    if DeviceBusiness.supportsQwen {
      if HostWeight.model.file == nil { expected.append("qwenInstall") }
      let selected = HostWeight.selected(nil)
      if let projector = selected?.vision {
        if projector.file == nil { expected.append("visionInstall") }
      }
    }
    XCTAssertEqual(Set(state["capabilities"] as? [String] ?? []), Set(expected))
    let roles = try XCTUnwrap(state["roles"] as? [[String: Any]])
    XCTAssertEqual(roles.compactMap { $0["id"] as? String }, [MacRole.xiaopi.id, local.id])
    XCTAssertNil(roles.last?["persona"])
    let stale = call("settings", arguments: ["scope": "old", "voice": true])
    XCTAssertEqual((stale as? FlutterError)?.code, "account_changed")
    XCTAssertFalse(store.preferences.voice)
    XCTAssertEqual(call("settings", arguments: ["scope": scope, "voice": true]) as? Bool, true)
    XCTAssertTrue(store.preferences.voice)
    let unsupported = call("settings", arguments: ["scope": scope, "engine": "cloud"])
    XCTAssertEqual((unsupported as? FlutterError)?.code, "unauthorized")
    let staleVoice = call("speakText", arguments: ["scope": "old", "role": local.id, "text": "角色回复"])
    XCTAssertEqual((staleVoice as? FlutterError)?.code, "account_changed")
    for method in ["history", "conversations", "allConversations", "newThread", "clear",
                   "restoreConversation", "discardConversation", "chatImage", "replayVoice", "localInference"] {
      let result = call(method, arguments: ["scope":scope, "role":local.id])
      XCTAssertEqual((result as? FlutterError)?.code, "unavailable")
    }
    XCTAssertEqual(call("stopVoice", arguments: ["scope": scope]) as? Bool, true)
    let data = try XCTUnwrap(call("roleData", arguments: [
      "scope":scope, "role":local.id, "engine":"local", "text":"你好", "hasImage":false
    ]) as? [String:Any])
    XCTAssertEqual(data["prompt"] as? String, "简洁")
    XCTAssertNil(data["history"])
    XCTAssertNil(data["key"])
    let command = call("roleData", arguments: [
      "scope":scope, "role":local.id, "engine":"local", "text":" /SCORE ", "hasImage":false
    ]) as? [String:Bool]
    XCTAssertEqual(command, ["private":true])
    let photo = Data([1,2,3])
    let token = try store.selectChatImage(local.id, jpeg: photo)
    var imageArgs: [String:Any] = ["scope":scope, "role":local.id, "engine":"local", "text":"看图",
                                   "hasImage":true, "attachment":token]
    let image = call("roleData", arguments: imageArgs) as? [String:Any]
    XCTAssertEqual((image?["jpeg"] as? FlutterStandardTypedData)?.data, photo)
    XCTAssertNil(image?["history"])
    imageArgs["role"] = MacRole.xiaopi.id
    XCTAssertEqual((call("roleData", arguments: imageArgs) as? FlutterError)?.code, "invalid")
    imageArgs["scope"] = "old"
    XCTAssertEqual((call("modelAccess", arguments: imageArgs) as? FlutterError)?.code, "account_changed")
    let mismatchedModel = call("modelAccess", arguments: [
      "scope":scope, "role":local.id, "engine":"cloud", "requestId":"one", "hasImage":false
    ])
    XCTAssertEqual((mismatchedModel as? FlutterError)?.code, "invalid")
    let replayNew = call("speakText", arguments: [
      "scope":scope, "role":local.id, "text":"新消息", "replay":true
    ])
    XCTAssertEqual((replayNew as? FlutterError)?.code, "foreground_required")
    try store.removeGuestRole(local.id)
    let deleted = call("roleData", arguments: ["scope": scope, "role": local.id])
    XCTAssertEqual((deleted as? FlutterError)?.code, "invalid")
    let detached = call("hostRoles", arguments: ["scope": scope, "page": "roles", "action": "list"])
    XCTAssertEqual((detached as? FlutterError)?.code, "foreground_required")

    let runtime = RuntimeHost()
    business.runtime = runtime
    let connected = try XCTUnwrap(call("state") as? [String: Any])
    XCTAssertEqual(Set(connected["capabilities"] as? [String] ?? []),
                   Set(expected + ["market", "downloads", "installedIcons", "entryIcons", "apps.home", "storedVisits"]))
    for operation in ["installedIcons", "market", "downloads", "download", "remove", "verifyLaunch"] {
      let rejected = call(operation, arguments: ["scope": "old", "id": "phaser-stars"])
      XCTAssertEqual((rejected as? FlutterError)?.code, "account_changed")
    }
    let path = call("download", arguments: ["scope": scope, "id": "phaser-stars", "path": "../"])
    XCTAssertEqual((path as? FlutterError)?.code, "invalid")
    let forged = call("verifyLaunch", arguments: ["scope": scope, "id": "../meow-html"])
    XCTAssertEqual((forged as? FlutterError)?.code, "invalid")
  }
}
