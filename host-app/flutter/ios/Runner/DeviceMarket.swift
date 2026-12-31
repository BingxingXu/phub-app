import Foundation
import CryptoKit

/// The app bundle supplies every capability and baseline. Only an explicitly
/// bound release can substitute a signed script for the current owner.
final class DeviceMarket: Sendable {
  typealias Row = [String: Any]
  enum Failure: String, Error { case invalid, unavailable, account_changed, cancelled, busy, failed }
  private typealias Product = ReviewedApp

  private var files: FileManager { .default }
  private let io = DispatchQueue(label: "phub.ios.offline", qos: .utility)
  private let owner: String
  private let support: URL
  let packages: URL
  private let limit = 4 * 1024 * 1024
  @MainActor private var revisions = [String: UUID]()

  init(owner: String = "guest", bundle: URL = Bundle.main.bundleURL,
       support: URL = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]) {
    precondition(owner == "guest" || (owner.count == 64 && owner.allSatisfy { $0.isHexDigit }))
    self.owner = owner
    self.packages = bundle.appendingPathComponent("PHubApps")
    self.support = support
  }

  func title(_ id: String) -> String? { Product.lookup(id)?.title }

  func mediaFeatures(_ id: String, versions: [String:Int]) -> Row? {
    guard let app = Product.lookup(id), app.role == .media,
          let file = try? resources(app).first(where: { $0.lastPathComponent == "app.json" }),
          let raw = try? Data(contentsOf: file),
          let manifest = try? JSONSerialization.jsonObject(with: raw) as? Row,
          let features = manifest["hostCapabilities"] as? Row,
          let required = features["required"] as? [String], !required.isEmpty,
          required.allSatisfy({ versions[$0] == 1 }),
          let optional = (features["optional"] ?? [String]()) as? [String]
    else { return nil }
    return ["capabilities": versions, "required": required, "optional": optional]
  }

  func catalog(hasLynx: Bool) -> [String] {
    Product.all.compactMap { app in
      // Stars runs from its compiled C++ resources, also in pre-market builds.
      if app.engine == .Phaser { return app.rawValue }
      guard app.engine != .Lynx || hasLynx, (try? resources(app)) != nil else { return nil }
      return app.rawValue
    }
  }

  private func attributes(_ url: URL) throws -> [FileAttributeKey: Any]? {
    do { return try files.attributesOfItem(atPath: url.path) }
    catch CocoaError.fileReadNoSuchFile { return nil }
    catch CocoaError.fileNoSuchFile { return nil }
  }

  private func directory(_ url: URL, create: Bool = false) throws {
    if try attributes(url) == nil && create {
      try files.createDirectory(at: url, withIntermediateDirectories: false,
                                attributes: [.posixPermissions: 0o700])
    }
    guard try attributes(url)?[.type] as? FileAttributeType == .typeDirectory else { throw Failure.invalid }
  }

  private func regularSize(_ url: URL) throws -> Int? {
    guard let item = try attributes(url) else { return nil }
    guard item[.type] as? FileAttributeType == .typeRegular, let size = item[.size] as? Int
    else { throw Failure.invalid }
    return size
  }

  var orbitEngine: URL { packages.deletingLastPathComponent().appendingPathComponent("PHubOrbit") }

  private func checkOrbit(_ pack: URL, digest: String) throws {
    if #unavailable(iOS 15.0) { throw Failure.unavailable }
    try directory(orbitEngine)
    let frameworks = orbitEngine.deletingLastPathComponent().appendingPathComponent("Frameworks")
    let runtime = frameworks.appendingPathComponent("PHubGodot.framework")
    try directory(frameworks)
    try directory(runtime)
    let binary = runtime.appendingPathComponent("PHubGodot")
    guard let size = try regularSize(binary), size > 0, files.isExecutableFile(atPath: binary.path)
    else { throw Failure.invalid }

    func hash(_ data: Data) -> String {
      SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }
    let marker = orbitEngine.appendingPathComponent("version")
    let bootstrap = orbitEngine.appendingPathComponent("Orbit.gd")
    // Pin the complete iOS review, including its association with the
    // distribution entry. Never take a replacement digest from the package.
    guard let length = try regularSize(marker), (1...1024).contains(length),
          let scriptSize = try regularSize(bootstrap), (1...65536).contains(scriptSize)
    else { throw Failure.invalid }
    let review = try Data(contentsOf: marker)
    let game = try Data(contentsOf: pack)
    guard hash(review) == "a35796fcb67f9fd149b818ca7d2ce0c6f2a55fb67a95a1e12176e1df4fea7524",
          let info = try JSONSerialization.jsonObject(with: review) as? [String:String],
          info["catalog"] == digest,
          info["engine"] == "4.7.3-rc-swiftgodotkit.1",
          info["script"] == hash(try Data(contentsOf: bootstrap)),
          info["pack"] == hash(game),
          game.starts(with: [71,68,80,67, 2,0,0,0, 4,0,0,0, 4,0,0,0, 1,0,0,0, 0,0,0,0])
    else { throw Failure.invalid }
  }

  private func resources(_ app: Product) throws -> [URL] {
    try directory(packages)
    let root = packages.appendingPathComponent(app.rawValue)
    try directory(root)
    return try app.files.map { name in
      let file = root.appendingPathComponent(name)
      guard let size = try regularSize(file), (1...limit).contains(size),
            files.isReadableFile(atPath: file.path) else { throw Failure.invalid }
      if app.engine == .Godot { try checkOrbit(file, digest: app.bundle) }
      if app.engine == .Lynx || (app.engine == .Web && name == app.entrypoint) {
        let expected = name == "app.json" ? app.manifest : app.bundle
        let digest = SHA256.hash(data: try Data(contentsOf: file)).map { String(format: "%02x", $0) }.joined()
        guard digest == expected else { throw Failure.invalid }
      }
      return file
    }
  }

  private func source(_ app: Product) throws -> Data {
    let urls = try resources(app)
    let bytes = try urls.map { try Data(contentsOf: $0) }
    // No paths from a manifest or caller. A fixed order keeps comparisons exact.
    let data = try PropertyListSerialization.data(fromPropertyList: [app.rawValue, app.files, bytes],
                                                  format: .binary, options: 0)
    guard data.count <= limit else { throw Failure.invalid }
    return data
  }

  private func destination(_ app: Product, create: Bool = false) throws -> URL? {
    var root = support
    for component in ["", "PHub", "Offline-v1", owner] {
      if !component.isEmpty { root.appendPathComponent(component) }
      if !create, try attributes(root) == nil { return nil }
      try directory(root, create: create)
    }
    return root.appendingPathComponent(app.rawValue + ".phub")
  }

  private func matches(_ file: URL, _ expected: Data) throws -> Bool {
    guard try regularSize(file) == expected.count else { return false }
    return try Data(contentsOf: file) == expected
  }

  static func isMedia(_ id: String) -> Bool { Product.lookup(id)?.role == .media }
  static let storageIDs = Product.all.filter { $0.storage }.map { $0.rawValue }
  static let publicTemplates = Product.templates.map { $0.rawValue }

  func lynxEntry(_ id: String) throws -> Data {
    guard Self.publicTemplates.contains(id), let app = Product.lookup(id),
          let file = try resources(app).first(where: { $0.lastPathComponent == app.entrypoint })
    else { throw Failure.invalid }
    return try Data(contentsOf: file)
  }

  func scannedTarget(project: String, digest: String, matches: @escaping (Data) -> Bool,
                     catalog: [String], done: @escaping (String?) -> Void) {
    io.async { [self] in
      let bound = Product.templates.first { !$0.marketId.isEmpty && $0.marketId == project.lowercased() }
      guard let target = bound?.rawValue ?? Product.marketTarget(project:project,digest:digest),
            let app = Product.lookup(target),
            let data = try? launchTemplate(target, catalog:catalog) else {
        return DispatchQueue.main.async { done(nil) }
      }
      let script = LynxApproval.unpack(data,profile:app)?.script ?? data
      guard SHA256.hash(data:script).map({ String(format:"%02x",$0) }).joined() == digest,
            matches(script) else { return DispatchQueue.main.async { done(nil) } }
      DispatchQueue.main.async { done(target) }
    }
  }

  private func checked(_ data: Data, for app: Product) throws -> LynxApproval {
    guard app.acceptsScriptUpdate,
          let grant = LynxApproval.unpack(data,profile:app)?.grant else { throw Failure.invalid }
    return grant
  }

  // Existing binary property lists must still match every embedded file.
  // For a replacement, return the exact snapshot that passed verification.
  private func replacement(_ app: Product) throws -> Data? {
    guard let file = try destination(app), let size = try regularSize(file) else {
      if app.engine != .Phaser { _ = try resources(app) }
      return nil
    }
    let original = try source(app)
    if try matches(file,original) { return nil }
    guard !app.updateKey.isEmpty, (1...(limit + 1024)).contains(size) else { throw Failure.invalid }
    let data = try Data(contentsOf:file)
    guard data.count == size else { throw Failure.invalid }
    _ = try checked(data,for:app)
    return data
  }

  func webUpdate(_ id: String, catalog: [String]) throws -> Data? {
    guard let app = Product.lookup(id), app.engine == .Web, catalog.contains(id) else { throw Failure.invalid }
    return try replacement(app)
  }

  func launchTemplate(_ id: String, catalog: [String]) throws -> Data {
    guard let app = Product.lookup(id), app.marketTemplate, catalog.contains(id) else { throw Failure.invalid }
    if let update = try replacement(app) { return update }
    return try Data(contentsOf:packages.appendingPathComponent(id + "/" + app.entrypoint))
  }

  func verifyLaunch(_ id: String, catalog: [String]) throws -> Bool {
    guard let app = Product.lookup(id), catalog.contains(id) else { throw Failure.invalid }
    let update = try replacement(app)
    let exists = try destination(app).flatMap { try regularSize($0) } != nil
    let plan = try BundledRig.host("marketPlan", ["phase":"inventory","supported":true,
        "exists":exists,"valid":true,"updated":update != nil,"bundled":true])
    guard let source = plan["source"] as? String, source != "deny" else { throw Failure.invalid }
    return true
  }

  private func rows(downloads: Bool, query: String, catalog: [String], forDirectory: Bool) throws -> [Row] {
    let term = query.trimmingCharacters(in: .whitespacesAndNewlines)
    guard term.utf8.count <= 512 else { throw Failure.invalid }
    return try Product.all.compactMap { app in
      let id = app.rawValue
      let file = try destination(app)
      let size = try file.flatMap { try regularSize($0) }
      if downloads && size == nil { return nil }
      let supported = catalog.contains(id) && (try? resources(app)) != nil
      if !downloads && !supported { return nil }
      var valid = false
      var update: LynxApproval?
      if size != nil, supported {
        do {
          if let data = try replacement(app) { update = try checked(data,for:app) }
          valid = true
        } catch { valid = false }
      }
      var row: Row = ["id": id, "title": app.title, "description": "内置应用 · 保存离线副本",
                      "bytes": size ?? 0]
      row.merge(try BundledRig.inventory(exists:size != nil, supported:supported, valid:valid,
          updated:update != nil, downloads:downloads)) { _, value in value }
      if let update {
        row["description"] = downloads ? "已审核更新" : "恢复内置版本"
        row["bytes"] = downloads ? update.bytes : 0
        if forDirectory { row["_installedDigest"] = update.digest }
      }
      if size != nil && !valid { row["reason"] = "离线副本已失效，请移除或重新下载" }
      return row
    }
  }

  private struct Staged {
    let file: URL
    let expected: Data
  }

  private func stage(_ app: Product, replacement: Data?) throws -> Staged {
    let data: Data
    if let replacement {
      _ = try resources(app)
      _ = try checked(replacement,for:app)
      data = replacement
    } else {
      data = try source(app)
    }
    guard let target = try destination(app, create: true) else { throw Failure.failed }
    let temp = target.deletingLastPathComponent().appendingPathComponent(UUID().uuidString + ".part")
    try data.write(to: temp, options: .withoutOverwriting)
    return Staged(file: temp, expected: data)
  }

  // Mutations are staged off the UI thread. The last operation wins, but only
  // while the same account still owns the channel and the task remains closed.
  @MainActor func handle(_ method: String, args: Row, catalog: [String],
                         replacement: Data? = nil, forDirectory: Bool = false,
                         current: @escaping @MainActor () -> Bool,
                         active: @escaping @MainActor (String) -> Bool,
                         reply: @escaping @MainActor (Result<Any, Failure>) -> Void) {
    let mutation = method == "download" || method == "remove"
    let id = args["id"] as? String ?? ""
    let app = Product.lookup(id)
    guard current() else { return reply(.failure(.account_changed)) }
    if method == "market" || method == "downloads" {
      guard args.keys.allSatisfy({ ["scope", "query"].contains($0) }),
            args["query"] == nil || args["query"] is String else { return reply(.failure(.invalid)) }
    } else {
      guard app != nil, args.keys.allSatisfy({ ["scope", "id"].contains($0) }) else {
        return reply(.failure(.invalid))
      }
    }
    let query = args["query"] as? String ?? ""
    let revision = UUID()
    if mutation {
      guard !active(id) else { return reply(.failure(.busy)) }
      revisions[id] = revision
    }
    io.async { [self] in
      var staged: Staged?
      let result: Result<Any, Failure>
      do {
        switch method {
        case "market", "downloads":
          result = .success(try rows(downloads: method == "downloads", query: query, catalog: catalog, forDirectory:forDirectory))
        case "verifyLaunch":
          result = .success(try verifyLaunch(id, catalog: catalog))
        case "download":
          guard let app, catalog.contains(id) else { throw Failure.unavailable }
          staged = try stage(app,replacement:replacement)
          result = .success(true)
        case "remove": result = .success(true)
        default: throw Failure.invalid
        }
      } catch let error as Failure { result = .failure(error) }
      catch { result = .failure(.failed) }

      DispatchQueue.main.async { [self, staged] in
        defer {
          if let staged { _ = unlink(staged.file.path) }
          if revisions[id] == revision { revisions[id] = nil }
        }
        guard current() else { return reply(.failure(.account_changed)) }
        guard mutation, let app else { return reply(result) }
        guard case .success = result else { return reply(result) }
        do {
          let verified = try staged.map { try matches($0.file, $0.expected) } ?? false
          try BundledRig.publication(method, owner:current(), latest:revisions[id] == revision,
              busy:active(id), verified:verified)
          if let target = try destination(app) {
            let exists = try regularSize(target) != nil
            if let staged {
              guard rename(staged.file.path, target.path) == 0 else { throw Failure.failed }
            } else if exists {
              guard unlink(target.path) == 0 else { throw Failure.failed }
            }
          } else if staged != nil { throw Failure.failed }
          reply(.success(true))
        } catch let error as BusinessError { reply(.failure(Failure(rawValue:error.code) ?? .failed)) }
        catch let error as Failure { reply(.failure(error)) }
        catch { reply(.failure(.failed)) }
      }
    }
  }
}
