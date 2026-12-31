import CryptoKit
import Foundation
import Security

/// The signed helper supplies the baseline and all capabilities. An optional
/// replacement is scoped to this account and authenticated again by the helper.
final class MacMarket {
  typealias Row = [String: Any]
  private static let titles = Dictionary(uniqueKeysWithValues: ReviewedApp.all
    .filter { $0.engine == .Phaser || $0.marketTemplate }
    .map { ($0.rawValue, $0.title) })
  private let files = FileManager.default
  private let io: DispatchQueue
  private let helpers: URL
  private let base: URL
  private let online: PublicMarket
  private var mutations: [String: UUID] = [:]
  private var inventory: [String: Data] = [:]  // signed resources, shared by all owners
  typealias Fetch = PublicMarket.Fetch
  init(
    helpers: URL = Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers"),
    base: URL = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
      .appendingPathComponent("PHub/offline-v1"), fetch: Fetch? = nil
  ) {
    self.helpers = helpers
    self.base = base
    let queue = DispatchQueue(label: "phub.market.files", qos: .utility)
    self.io = queue
    self.online = PublicMarket(io: queue, allowUpdates: true, fetch: fetch)
  }

  private static func digest(_ data: Data) -> String {
    SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
  }

  private func bytes(_ url: URL, limit: Int) throws -> Data {
    let attrs = try url.resourceValues(forKeys: [
      .isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey,
    ])
    guard attrs.isRegularFile == true, attrs.isSymbolicLink != true, let size = attrs.fileSize,
      size > 0, size <= limit
    else { throw BusinessError("invalid") }
    let data = try Data(contentsOf: url)
    guard data.count == size else { throw BusinessError("invalid") }
    return data
  }

  /// The binary plist retains the full pinned Stars game tree, not its
  /// generic engine. The engine is independently checked by its helper.
  private func source(_ id: String, refresh: Bool = false) throws -> Data {
    if !refresh, let data = inventory[id] { return data }
    inventory.removeValue(forKey: id)
    let data = try readSignedSource(id)
    inventory[id] = data
    return data
  }

  var hasScanTarget: Bool {
    ReviewedApp.templates.contains { profile in
      files.isReadableFile(atPath: helpers.appendingPathComponent(
        "PHub \(profile.engine.rawValue).app/Contents/Resources/\(profile.rawValue)/\(profile.entrypoint)").path)
    }
  }

  func scannedTarget(project: String, digest: String, account: String, matches: @escaping (Data) -> Bool,
                     done: @escaping (String?) -> Void) {
    io.async { [self] in
      let bound = ReviewedApp.templates.first { $0.marketId == project.lowercased() && !$0.marketId.isEmpty }
      guard let target = bound?.rawValue ?? ReviewedApp.marketTarget(project: project, digest: digest),
            let baseline = try? source(target, refresh: true),
            let url = try? location(account, target) else {
        return DispatchQueue.main.async { done(nil) }
      }
      var data = baseline
      if files.fileExists(atPath: url.path), !valid(url, against: baseline) {
        guard let profile = bound, profile.acceptsScriptUpdate,
              let file = try? bytes(url, limit: (4 << 20) + 1024),
              let approved = LynxApproval.unpack(file, profile: profile) else {
          return DispatchQueue.main.async { done(nil) }
        }
        data = approved.script
      }
      guard Self.digest(data) == digest, matches(data) else {
        return DispatchQueue.main.async { done(nil) }
      }
      DispatchQueue.main.async { done(target) }
    }
  }

  private func validateHelper(_ app: URL) throws {
    var code: SecStaticCode?
    guard SecStaticCodeCreateWithPath(app as CFURL, SecCSFlags(), &code) == errSecSuccess,
      let signed = code,
      SecStaticCodeCheckValidity(signed, SecCSFlags(rawValue: kSecCSStrictValidate), nil)
        == errSecSuccess
    else { throw BusinessError("unavailable") }
  }

  // Optional demos are available only if their native runner and corresponding
  // resources were bundled together. They cannot use the market install path.
  func included(_ role: ReviewedApp.Role) -> [ReviewedApp] {
    ReviewedApp.all.filter { app in
      if app.engine == .Godot {
        return role == .companion && (try? validateBundled(app.rawValue)) != nil
      }
      return app.marketTemplate && app.role == role && files.isReadableFile(atPath: helpers
        .appendingPathComponent("PHub Lynx.app/Contents/Resources/\(app.rawValue)/main.lynx.bundle").path)
    }
  }
  func includes(_ role: ReviewedApp.Role) -> Bool { !included(role).isEmpty }

  var supportsPermissions: Bool {
    ReviewedApp.all.contains { media in
      media.role == .media && files.fileExists(atPath: helpers.appendingPathComponent(
        "PHub Lynx.app/Contents/Resources/\(media.rawValue)/capabilities.json").path)
    }
  }

  private func reviewedLynx(_ id: String, resources: URL) throws -> Data {
    guard let profile = ReviewedApp.lookup(id), profile.engine == .Lynx else { throw BusinessError("invalid") }
    let folder = resources.appendingPathComponent(id)
    let manifest = try bytes(folder.appendingPathComponent("app.json"), limit: 4 << 20)
    let script = try bytes(folder.appendingPathComponent("main.lynx.bundle"), limit: 16 << 20)
    guard Self.digest(manifest) == profile.manifest, Self.digest(script) == profile.bundle else {
      throw BusinessError("invalid")
    }
    return script
  }

  private func validateBundled(_ id: String) throws {
    let helper: String
    let resource: String
    guard let product = ReviewedApp.lookup(id) else { throw BusinessError("invalid") }
    switch product.engine {
    case .Lynx where product.role == .media:
      helper = "Lynx"
      resource = "Resources/" + id + "/main.lynx.bundle"
    case .Web:
      helper = "Web"
      resource = "Resources/" + id + "/minigame.js"
    case .Godot:
      helper = "Godot"
      resource = "Helpers/" + id + ".app/Contents/Info.plist"
    default: throw BusinessError("invalid")
    }
    let app = helpers.appendingPathComponent("PHub " + helper + ".app")
    try validateHelper(app)
    if product.engine == .Lynx {
      _ = try reviewedLynx(id, resources: app.appendingPathComponent("Contents/Resources"))
      return
    }
    let source = app.appendingPathComponent("Contents/" + resource)
    guard files.isReadableFile(atPath: source.path) else { throw BusinessError("unavailable") }
  }

  private func readSignedSource(_ id: String) throws -> Data {
    guard Self.titles[id] != nil else { throw BusinessError("invalid") }
    if let profile = ReviewedApp.lookup(id), profile.engine == .Web {
      let helper = helpers.appendingPathComponent("PHub Web.app")
      try validateHelper(helper)
      let root = helper.appendingPathComponent("Contents/Resources/" + id)
      let html = try bytes(root.appendingPathComponent(profile.entrypoint), limit: 4 << 20)
      guard Self.digest(html) == profile.bundle, files.isReadableFile(atPath:root.appendingPathComponent("minigame.js").path)
      else { throw BusinessError("invalid") }
      return html
    }
    let stars = ReviewedApp.lookup(id)?.engine == .Phaser
    let app = helpers.appendingPathComponent(stars ? "PHub Phaser.app" : "PHub Lynx.app")
    try validateHelper(app)
    let res = app.appendingPathComponent("Contents/Resources")
    if !stars {
      return try reviewedLynx(id, resources: res)
    }
    let index = try bytes(res.appendingPathComponent("games/" + id + ".index.json"), limit: 1 << 20)
    guard Self.digest(index) == ReviewedApp.lookup(id)?.bundle,
      let rows = try JSONSerialization.jsonObject(with: index) as? [[Any]]
    else { throw BusinessError("invalid") }
    var archive = [index]
    for row in rows {
      guard row.count == 3, let path = row[0] as? String,
        let length = row[1] as? Int, length > 0, length <= 16 << 20
      else { throw BusinessError("invalid") }
      let data = try bytes(res.appendingPathComponent("games/" + id + "/" + path), limit: length)
      guard data.count == length, Self.digest(data) == row[2] as? String else {
        throw BusinessError("invalid")
      }
      archive.append(data)
    }
    return try PropertyListSerialization.data(
      fromPropertyList: archive, format: .binary, options: 0)
  }

  private func location(_ owner: String, _ id: String) throws -> URL {
    guard !owner.isEmpty, Self.titles[id] != nil else { throw BusinessError("invalid") }
    let root = base.appendingPathComponent(Self.digest(Data(owner.utf8)))
    try files.createDirectory(
      at: root, withIntermediateDirectories: true,
      attributes: [.posixPermissions: 0o700])
    guard try root.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink != true
    else { throw BusinessError("invalid") }
    return root.appendingPathComponent(id + ".package")
  }

  private func valid(_ url: URL, against data: Data) -> Bool {
    guard let copy = try? bytes(url, limit: data.count) else { return false }
    return Self.digest(copy) == Self.digest(data)
  }

  struct Replacement {
    let file: Data
    let fileHash, scriptHash: String
    let size: Int
  }

  private func replacement(_ url: URL, _ id: String) -> Replacement? {
    guard let profile = ReviewedApp.lookup(id), profile.acceptsScriptUpdate, !profile.updateKey.isEmpty,
          let file = try? bytes(url, limit: (4 << 20) + 1024),
          let result = LynxApproval.unpack(file, profile: profile) else { return nil }
    return Replacement(file: file, fileHash: Self.digest(file), scriptHash: result.grant.digest, size: result.grant.bytes)
  }

  private func installed(_ account: String, market: Bool) throws -> [Row] {
    var result = [Row]()
    for id in Self.titles.keys.sorted() {
      let url = try location(account, id)
      let exists = files.fileExists(atPath: url.path)
      if !market && !exists { continue }
      let package = try? source(id)
      if market && ReviewedApp.lookup(id)?.role == .table && package == nil { continue }
      let baseline = package.map { exists && valid(url, against: $0) } ?? false
      let update = exists && package != nil && !baseline ? replacement(url, id) : nil
      let verified = baseline || update != nil
      var row: Row = [
        "id": id, "title": Self.titles[id]!,
        "bytes": verified ? (package?.count ?? 0) : 0,
        "description": "内置应用 · 保存离线副本",
      ]
      row.merge(try BundledRig.inventory(exists:exists, supported:package != nil, valid:verified,
          updated:update != nil, downloads:!market)) { _, value in value }
      if let update {
        if market {
          row["_installedDigest"] = update.scriptHash
          row["description"] = "恢复内置版本"
        } else {
          row["bytes"] = update.size
          row["description"] = "已审核更新"
        }
      }
      if package == nil {
        row["reason"] = "未包含此运行器或签名校验失败"
      } else if exists && !verified {
        row["reason"] = "离线副本已失效，请重新安装"
      }
      result.append(row)
    }
    return result
  }

  func handle(
    _ method: String, args: Row, account: String, origin: URL?, token: String?,
    active: @escaping (String) -> Bool = { _ in false },
    isCurrent: @escaping () -> Bool, completion: @escaping (Result<Any, BusinessError>) -> Void
  ) {
    // Public listing and public release assets require no access token.
    guard let scope = args["scope"] as? String, !scope.isEmpty, isCurrent() else {
      return completion(.failure(BusinessError("account_changed")))
    }
    let current = { DispatchQueue.main.sync(execute: isCurrent) }
    let idle: (String) throws -> Void = { id in
      if DispatchQueue.main.sync(execute: { active(id) }) { throw BusinessError("busy") }
    }
    let finish: (Result<Any, BusinessError>) -> Void = { result in
      DispatchQueue.main.async {
        completion(isCurrent() ? result : .failure(BusinessError("account_changed")))
      }
    }
    io.async { [self] in
      do {
        let id = args["id"] as? String ?? ""
        switch method {
        case "installedIcons":
          let local = try installed(account, market: false)
          online.installedIcons(local, refresh: args["refresh"] as? Bool == true, origin: origin, scope: scope,
                                source: { try self.source($0) }, current: current) { finish($0.map { $0 as Any }) }
        case "market":
          let local = try installed(account, market: true)
          let query = (args["query"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
          guard query.count <= 256 else { throw BusinessError("invalid") }
          online.browse(local: local, origin: origin, scope: scope,
                        source: { try self.source($0) }, current: current) { finish($0.map { $0 as Any }) }
        case "downloads":
          finish(.success(try installed(account, market: false)))
        case "download":
          let remote = online.target(id, scope: scope)
          let target = remote ?? id
          guard Self.titles[target] != nil else { throw BusinessError("invalid") }
          try idle(target)
          // A newer install or removal wins even when an earlier request finishes last.
          let mutation = UUID()
          mutations[target] = mutation
          let write: (String, Data) throws -> Void = { key, data in
            let path = try self.location(account, key)
            let stage = path.deletingLastPathComponent().appendingPathComponent(UUID().uuidString)
            defer { try? self.files.removeItem(at: stage) }
            try data.write(to: stage, options: .withoutOverwriting)
            let verified = self.valid(stage, against:data)
            let latest = self.mutations[key] == mutation
            try DispatchQueue.main.sync {
              try BundledRig.publication("download", owner:isCurrent(), latest:latest,
                  busy:active(key), verified:verified)
              guard rename(stage.path, path.path) == 0 else { throw BusinessError("failed") }
            }
            finish(.success(true))
          }
          guard remote != nil else { return try write(id, source(id)) }
          let pinned = try source(target, refresh: true)
          online.obtain(id, scope: scope, pinned: pinned, current: current) { result in
            do { try write(target, result.get()) }
            catch let error as BusinessError { finish(.failure(error)) }
            catch { finish(.failure(BusinessError("failed"))) }
          }
        case "remove":
          let path = try location(account, id)
          mutations.removeValue(forKey: id)
          try DispatchQueue.main.sync {
            try BundledRig.publication("remove", owner:isCurrent(), latest:true, busy:active(id), verified:true)
            if files.fileExists(atPath: path.path) { try files.removeItem(at: path) }
          }
          finish(.success(true))
        case "verifyLaunch", "resolveLaunch":
          if Self.titles[id] == nil {
            try validateBundled(id)
            return finish(.success(true))
          }
          let url = try location(account, id)
          let package = try source(id, refresh: true)
          let exists = files.fileExists(atPath:url.path)
          let baseline = exists && valid(url, against:package)
          let update = exists && !baseline ? replacement(url, id) : nil
          let plan = try BundledRig.host("marketPlan", ["phase":"inventory","supported":true,
              "exists":exists,"valid":baseline || update != nil,"updated":update != nil,"bundled":true])
          guard let source = plan["source"] as? String, source != "deny" else { throw BusinessError("invalid") }
          if source == "replacement", let update, method == "resolveLaunch" { return finish(.success(update)) }
          finish(.success(true))
        default: throw BusinessError("invalid")
        }
      } catch let error as BusinessError { finish(.failure(error)) } catch {
        finish(.failure(BusinessError("failed")))
      }
    }
  }
}
