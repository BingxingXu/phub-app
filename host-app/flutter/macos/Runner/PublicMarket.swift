import Foundation
import CryptoKit

/// Public catalog transport. No account bearer, ambient cookies, redirects or
/// caller-selected URL. The byte budget applies to the decoded response too.
private final class MarketFetch: NSObject, URLSessionDataDelegate, @unchecked Sendable {
  private var data = Data()
  private let limit: Int
  private let finish: (Data?) -> Void

  init(url: URL, limit: Int, finish: @escaping (Data?) -> Void) {
    self.limit = limit
    self.finish = finish
    super.init()
    let config = HostProxy.configuration()
    config.httpCookieStorage = nil
    config.urlCache = nil
    config.urlCredentialStorage = nil
    config.timeoutIntervalForResource = 8
    var request = URLRequest(url: url)
    request.setValue("1", forHTTPHeaderField: "X-Phub-MiniGame")
    if url.lastPathComponent == "manifest" {
      request.setValue("1", forHTTPHeaderField: "X-Phub-Lynx-Approval")
      request.setValue("1", forHTTPHeaderField: "X-Phub-Web-Approval")
    }
    let session = URLSession(configuration: config, delegate: self, delegateQueue: nil)
    session.dataTask(with: request).resume()
    session.finishTasksAndInvalidate()
  }

  func urlSession(
    _ session: URLSession, task: URLSessionTask,
    willPerformHTTPRedirection response: HTTPURLResponse,
    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
  ) {
    completionHandler(nil)
  }

  func urlSession(
    _ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
  ) {
    let ok =
      (response as? HTTPURLResponse)?.statusCode == 200 && response.expectedContentLength <= limit
    completionHandler(ok ? .allow : .cancel)
  }

  func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive bytes: Data) {
    if bytes.count > limit - data.count { dataTask.cancel() } else { data.append(bytes) }
  }

  func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
    finish(error == nil ? data : nil)
  }
}

/// Access on the supplied serial file queue. All user-visible identifiers
/// are opaque and scoped. Replacements require a pinned signer and policy.
final class PublicMarket {
  static let embeddedTemplates = Dictionary(uniqueKeysWithValues: ReviewedApp.templates.map { ($0.rawValue, $0.title) })
  typealias Row = [String: Any]
  private let io: DispatchQueue
  private var catalogRevision = UUID()
  private var offers: [String: Offer] = [:]
  typealias Fetch = (URL, Int, @escaping (Data?) -> Void) -> Void
  private let fetch: Fetch
  private let allowUpdates: Bool
  private var iconOwner = ""
  private var iconCache: [String:String] = [:]
  private var iconRevision = UUID()
  private struct Offer {
    let app: String, release: String, build: String, target: String
    let manifest: URL, asset: URL
    let icon: String?
    let cover: String?
    var approval: LynxApproval? = nil
  }

  init(io: DispatchQueue, allowUpdates: Bool = false, fetch: Fetch? = nil) {
    self.allowUpdates = allowUpdates
    self.io = io
    self.fetch =
      fetch ?? { url, limit, finish in
        _ = MarketFetch(url: url, limit: limit, finish: finish)
      }
  }

  private static func digest(_ data: Data) -> String {
    SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
  }

  private static func icon(_ item: Row, origin: URL, app: String, cover: Bool = false) -> String? {
    let prefix = origin.appendingPathComponent((cover ? "market-covers/" : "market-icons/") + app).absoluteString + "/"
    guard let url = item[cover ? "coverUrl" : "iconUrl"] as? String, url.hasPrefix(prefix),
          url.dropFirst(prefix.count).range(of: #"^[0-9]{1,20}\.jpg\z"#, options: .regularExpression) != nil
    else { return nil }
    return url
  }

  // A background icon refresh must not replace the active store's install handles.
  func installedIcons(_ local: [Row], refresh: Bool, origin: URL?, scope: String,
                      source: @escaping (String) throws -> Data, current: @escaping () -> Bool,
                      finish: @escaping (Result<[String:String], BusinessError>) -> Void) {
    guard current() else { return finish(.failure(BusinessError("account_changed"))) }
    let ids = Set(local.compactMap { $0["installed"] as? Bool == true ? $0["id"] as? String : nil })
    if iconOwner != scope { iconOwner = scope; iconCache.removeAll(); iconRevision = UUID() }
    iconCache = iconCache.filter { ids.contains($0.key.hasPrefix("cover:") ? String($0.key.dropFirst(6)) : $0.key) }
    guard refresh, !ids.isEmpty, origin != nil else { return finish(.success(iconCache)) }
    let revision = UUID()
    iconRevision = revision
    let directory = PublicMarket(io: io, allowUpdates: allowUpdates, fetch: fetch)
    directory.browse(local: local, origin: origin, scope: scope, source: source, current: current) { result in
      guard current(), revision == self.iconRevision else { return finish(.failure(BusinessError("cancelled"))) }
      if case .failure(let error) = result { return finish(.failure(error)) }
      let matches = Dictionary(grouping: directory.offers.values, by: \.target)
      self.iconCache = matches.filter { ids.contains($0.key) && $0.value.count == 1 }.compactMapValues { $0.first?.icon }
      for (key, entries) in matches where ids.contains(key) && entries.count == 1 {
        self.iconCache["cover:" + key] = entries.first?.cover
      }
      finish(.success(self.iconCache))
    }
  }

  // Matching names only select candidates. Each manifest must match the signed helper.
  private func listings(_ apps: [Row], scope: String, origin: URL, local: [Row], candidates: inout [String: Offer]) -> [Row] {
    var seen = Set<String>()
    var legacyChecks = 0
    return apps.compactMap { item in
      guard let id = item["id"] as? String, UUID(uuidString: id) != nil, seen.insert(id.lowercased()).inserted,
        let name = item["name"] as? String, !name.isEmpty,
        let release = item["releaseId"] as? String, UUID(uuidString: release) != nil,
        let build = item["buildId"] as? String, UUID(uuidString: build) != nil
      else { return nil }
      let root = origin.appendingPathComponent("distribution/v1/apps/" + id)
      let v1 = root.appendingPathComponent("manifest")
      let v2 = origin.appendingPathComponent("distribution/v2/apps/" + id + "/manifest")
      let manifest = item["manifestUrl"] as? String == v2.absoluteString ? v2 : v1
      let key = "market-" + Self.digest(Data([scope, id, release, build].joined(separator: "/").utf8))
      let description = String((item["description"] as? String ?? "").prefix(1024))
      var row: Row = [
        "id": key, "title": String(name.prefix(128)), "description": "线上市场 · " + description,
        "installed": false, "available": false, "remote": true, "reason": "当前运行器暂未支持该应用",
      ]
      // The directory binds the release. Flutter validates the complete public
      // manifest and hashes on download, then reuses the offline installer.
      if item["manifestUrl"] as? String == manifest.absoluteString {
        row["packageUrl"] = manifest.absoluteString
        row["packageRelease"] = release
        row["packageBuild"] = build
        row["iconUrl"] = Self.icon(item, origin: origin, app: id)
      }
      // Project IDs are unique and bounded by the reviewed catalog. Keep
      // the small request budget for legacy display-name candidates only.
      if let target = ReviewedApp.marketTarget(project: id, title: name),
        let profile = ReviewedApp.lookup(target), !profile.marketId.isEmpty || legacyChecks < 4,
        (item["manifestUrl"] as? String) == manifest.absoluteString,
        let builtin = local.first(where: { $0["id"] as? String == target }),
        builtin["available"] as? Bool == true
      {
        if profile.marketId.isEmpty { legacyChecks += 1 }
        candidates[key] = Offer(
          app: id, release: release, build: build, target: target,
          manifest: manifest,
          asset: root.appendingPathComponent("assets/" + release + "/" + profile.entrypoint),
          icon: Self.icon(item, origin: origin, app: id),
          cover: Self.icon(item, origin: origin, app: id, cover: true))
        row["target"] = target
        row["available"] = true
        row["installed"] = builtin["installed"]
        if allowUpdates { row["_installedDigest"] = builtin["_installedDigest"] }
        row.removeValue(forKey: "reason")
      }
      return row
    }
  }

  /// Preflight the public manifest before showing a download button. Recheck
  /// it at installation, as the site can change while this screen is open.
  private func checkListings(
    source: (String) throws -> Data,
    _ rows: [Row], candidates: [String: Offer], scope: String, revision: UUID,
    current: @escaping () -> Bool, done: @escaping (Result<[Row], BusinessError>) -> Void
  ) {
    let group = DispatchGroup()
    let checks = ListingChecks()
    for (key, offer) in candidates {
      guard let pinned = try? source(offer.target) else { continue }
      group.enter()
      fetch(offer.manifest, 1 << 20) { data in
        self.io.async {
          defer { group.leave() }
          if let confirmed = self.approved(data, offer, pinned) { checks.confirmed[key] = confirmed }
          else if data != nil { checks.rejected.insert(key) }
        }
      }
    }
    group.notify(queue: io) {
      guard self.catalogRevision == revision else { return done(.failure(BusinessError("cancelled"))) }
      guard current() else { return done(.failure(BusinessError("account_changed"))) }
      let result = rows.map { item -> Row in
        guard let key = item["id"] as? String, candidates[key] != nil else { return item }
        if let offer = checks.confirmed[key] {
          self.offers[scope + "/" + key] = offer
          var verified = item
          verified.removeValue(forKey: "packageUrl")
          verified["iconUrl"] = offer.icon
          if let grant = offer.approval {
            let state = try? BundledRig.host("copy", [
              "valid":true, "key":offer.target, "wantedKey":item["target"] ?? "",
              "digest":item["_installedDigest"] ?? "", "wantedDigest":grant.digest
            ])
            verified["installed"] = state?["installed"] as? Bool ?? false
            verified["bytes"] = grant.bytes
            verified["description"] = "线上市场 · 已审核更新"
          }
          verified.removeValue(forKey: "_installedDigest")
          return verified
        }
        var row = item
        row.removeValue(forKey: "_installedDigest")
        row["available"] = false
        row["installed"] = false
        row["reason"] = checks.rejected.contains(key)
          ? "线上版本未通过内置版本校验，请使用内置应用"
          : "暂时无法验证线上版本，请刷新重试"
        return row
      }
      done(.success(result))
    }
  }

  // Accessed exclusively on the file queue.
  private final class ListingChecks {
    var confirmed: [String: Offer] = [:]
    var rejected = Set<String>()
  }

  // Build one bounded result before handing out any install handles. An older
  // page must never publish offers over a newer query or a new account.
  private func fetchCatalog(
    _ origin: URL, revision: UUID, cursor: String? = nil, visited: Set<String> = [],
    rows: [Row] = [], current: @escaping () -> Bool, done: @escaping (Result<[Row], BusinessError>) -> Void
  ) {
    guard var url = URLComponents(url: origin, resolvingAgainstBaseURL: true) else {
      return done(.failure(BusinessError("invalid")))
    }
    url.path = "/api/host/market"
    url.queryItems = [URLQueryItem(name: "limit", value: "50")]
    if let cursor {
      url.queryItems?.append(URLQueryItem(name: "cursor", value: cursor))
      url.percentEncodedQuery = url.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
    }
    guard let endpoint = url.url else { return done(.failure(BusinessError("invalid"))) }
    fetch(endpoint, 1 << 20) { data in
      self.io.async {
        guard self.catalogRevision == revision else { return done(.failure(BusinessError("cancelled"))) }
        guard current() else { return done(.failure(BusinessError("account_changed"))) }
        // Offline listing still exposes the signed inventory. Never expose half
        // of a catalog as though a remote operation had completed successfully.
        guard let data else { return done(.success([])) }
        guard let page = try? JSONSerialization.jsonObject(with: data) as? Row,
          let items = page["apps"] as? [Row], items.count <= 50
        else { return done(.failure(BusinessError("invalid"))) }
        let result = rows + items
        let value: String
        do {
          guard let next = try BundledRig.cursor(page["nextCursor"], visited, items.count) else {
            return done(.success(result))
          }
          value = next
        } catch { return done(.failure(BusinessError("invalid"))) }
        self.fetchCatalog(origin, revision: revision, cursor: value, visited: visited.union([value]),
                          rows: result, current: current, done: done)
      }
    }
  }

  private struct Manifest: Decodable {
    struct File: Decodable {
      let path, sha256, url: String
      let bytes: Int
    }
    let schemaVersion: Int
    let `public`: Bool
    let appId, releaseId, buildId, entrypoint: String
    let files: [File]
    let lynxApproval, webApproval: String?
    struct Game: Decodable {
      let protocolVersion: Int
      let mode, renderer, engine, deviceOrientation: String
      let webOnly: Bool
      enum CodingKeys: String, CodingKey {
        case protocolVersion = "protocol", mode, renderer, engine, deviceOrientation, webOnly
      }
    }
    let miniGame: Game?
    let artifactType: String?
  }

  private func approved(_ manifest: Data?, _ offer: Offer, _ source: Data) -> Offer? {
    guard let data = manifest, let m = try? JSONDecoder().decode(Manifest.self, from: data),
      (1...2).contains(m.schemaVersion), m.public, m.appId == offer.app, m.releaseId == offer.release,
      m.buildId == offer.build, let profile = ReviewedApp.lookup(offer.target), m.entrypoint == profile.entrypoint, m.files.count <= 256,
      Set(m.files.map(\.path)).count == m.files.count, Set(m.files.map(\.url)).count == m.files.count
    else { return nil }
    if profile.engine == .Web {
      guard m.artifactType == "minigame", let game = m.miniGame, game.protocolVersion == 1,
            game.engine == "none", game.renderer == "web", game.mode == "html",
            game.deviceOrientation == "portrait", game.webOnly, profile.marketId == offer.app else { return nil }
    }
    let matches = m.files.filter { $0.path == m.entrypoint }
    guard matches.count == 1, let file = matches.first, file.url == offer.asset.absoluteString else { return nil }
    var checked = offer
    checked.approval = nil
    if file.bytes == source.count, file.sha256 == Self.digest(source) { return checked }
    guard allowUpdates, profile.acceptsScriptUpdate,
          profile.marketId == offer.app, profile.bundle == Self.digest(source),
          let text = profile.engine == .Web ? m.webApproval : m.lynxApproval,
          let grant = LynxApproval(text, profile: profile, release: offer.release, build: offer.build),
          grant.bytes == file.bytes, grant.digest == file.sha256 else { return nil }
    checked.approval = grant
    return checked
  }

  // Catalog filtering is shared in Dart. Keep the external label for signed package preflight.
  func browse(local: [Row], query _: String = "", origin: URL?, scope: String,
              source: @escaping (String) throws -> Data, current: @escaping () -> Bool,
              finish: @escaping (Result<[Row], BusinessError>) -> Void) {
    let revision = UUID()
    catalogRevision = revision
    offers.removeAll()
    let show: ([Row]) -> Void = { rows in
      let visible = rows.map { item -> Row in
        var row = item
        row.removeValue(forKey: "_installedDigest")
        return row
      }
      finish(.success(visible))
    }
    guard let site = origin, site.scheme == "https", site.host != nil, site.user == nil,
      site.password == nil, site.query == nil, site.fragment == nil
    else { return show(local) }
    fetchCatalog(site, revision: revision, current: current) { result in
      switch result {
      case .success(let apps):
        var candidates = [String: Offer]()
        let rows = self.listings(apps, scope: scope, origin: site, local: local, candidates: &candidates)
        self.checkListings(source: source, rows, candidates: candidates, scope: scope, revision: revision, current: current) {
          switch $0 {
          case .success(let verified): show(local + verified)
          case .failure(let error): finish(.failure(error))
          }
        }
      case .failure(let error): finish(.failure(error))
      }
    }
  }

  func target(_ id: String, scope: String) -> String? {
    offers[scope + "/" + id]?.target
  }

  func obtain(_ id: String, scope: String, pinned: Data, current: @escaping () -> Bool,
              finish: @escaping (Result<Data, BusinessError>) -> Void) {
    guard let offer = offers[scope + "/" + id] else { return finish(.failure(BusinessError("invalid"))) }
    let revision = catalogRevision
    fetch(offer.manifest, 1 << 20) { data in
      self.io.async {
        guard current() else { return finish(.failure(BusinessError("account_changed"))) }
        guard self.catalogRevision == revision else { return finish(.failure(BusinessError("cancelled"))) }
        guard let fresh = self.approved(data, offer, pinned), fresh.approval == offer.approval else {
          return finish(.failure(BusinessError(data == nil ? "offline" : "unavailable")))
        }
        self.fetch(offer.asset, offer.approval?.bytes ?? pinned.count) { payload in
          self.io.async {
            guard current() else { return finish(.failure(BusinessError("account_changed"))) }
            guard self.catalogRevision == revision else { return finish(.failure(BusinessError("cancelled"))) }
            guard let payload else { return finish(.failure(BusinessError("offline"))) }
            if let grant = offer.approval {
              guard grant.expires > Int64(Date().timeIntervalSince1970), grant.matches(payload) else {
                return finish(.failure(BusinessError("invalid")))
              }
              return finish(.success(Data((grant.text + "\n").utf8) + payload))
            }
            guard payload == pinned else {
              return finish(.failure(BusinessError("invalid")))
            }
            finish(.success(payload))
          }
        }
      }
    }
  }
}
