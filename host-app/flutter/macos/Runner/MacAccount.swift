import Foundation
import Darwin
import Security
import ImageIO
import CoreGraphics
import CryptoKit
#if canImport(PHubSpeech)
import PHubSpeech
#endif

// Load only the signed runtime at the fixed path in the app bundle. The
// library stays open as long as any session can hold a function pointer.
enum BundledRig {
  typealias TaskCall = @convention(c) (UnsafePointer<UInt8>?, Int) -> UnsafeMutablePointer<CChar>?
  typealias TaskFree = @convention(c) (UnsafeMutablePointer<CChar>) -> Void
  static let taskCall = library.flatMap { dlsym($0,"phub_task_call") }.map { unsafeBitCast($0,to:TaskCall.self) }
  static let taskFree = library.flatMap { dlsym($0,"phub_task_free") }.map { unsafeBitCast($0,to:TaskFree.self) }

  typealias FileOperation = @convention(c) (UnsafePointer<UInt8>?, Int, UnsafeMutableRawPointer?,
      (@convention(c) (UnsafeMutableRawPointer?) -> Int32)?) -> Int32
  static let videoOutput = library.flatMap { dlsym($0,"phub_video_output") }
      .map { unsafeBitCast($0,to:FileOperation.self) }

  private static let modelVerifier = library.flatMap { dlsym($0,"phub_model_verify") }
      .map { unsafeBitCast($0,to:FileOperation.self) }

  static func verifyModel(_ url: URL, size: Int, digest: String, cancelled: () -> Bool) -> Bool {
    guard let modelVerifier, url.isFileURL,
          let data = try? JSONSerialization.data(withJSONObject:["path":url.path,"size":size,"sha256":digest])
    else { return false }
    // Rust polls synchronously on the calling thread and never retains the callback.
    return withoutActuallyEscaping(cancelled) { stop in
      var probe = stop
      return withUnsafeMutablePointer(to:&probe) { pointer in
        data.withUnsafeBytes { bytes in
          modelVerifier(bytes.bindMemory(to:UInt8.self).baseAddress,bytes.count,pointer) { raw in
            guard let raw else { return 0 }
            return raw.assumingMemoryBound(to:(() -> Bool).self).pointee() ? 0 : 1
          } == 1
        }
      }
    }
  }

  static func publishVideo(_ url: URL, _ input: [String:Any]) throws -> Int32 {
    guard let videoOutput else { throw BusinessError("unavailable") }
    var request = input
    request["path"] = url.path
    let data = try JSONSerialization.data(withJSONObject: request)
    let flags = data.withUnsafeBytes { videoOutput($0.bindMemory(to: UInt8.self).baseAddress, $0.count, nil, nil) }
    guard flags != 0 else { throw BusinessError("failed") }
    return flags
  }

  static func host(_ op: String, _ args: [String: Any]) throws -> [String: Any] {
    var request = args
    request["cmd"] = "hostCore"
    request["op"] = op
    let bytes = try JSONSerialization.data(withJSONObject: request)
    guard let taskCall, let taskFree,
          let raw = bytes.withUnsafeBytes({ taskCall($0.bindMemory(to: UInt8.self).baseAddress, $0.count) })
    else { throw BusinessError("unavailable") }
    defer { taskFree(raw) }
    guard let result = try JSONSerialization.jsonObject(with: Data(bytes: raw, count: strlen(raw))) as? [String: Any],
          result["ok"] as? Bool == true else { throw BusinessError("invalid") }
    return result
  }

  static func inventory(exists: Bool, supported: Bool, valid: Bool, updated: Bool,
                        downloads: Bool) throws -> [String:Any] {
    let plan = try host("marketPlan", ["phase":"inventory","exists":exists,"supported":supported,
        "valid":valid,"updated":updated,"bundled":true])
    guard let launch = plan["launch"] as? Bool, let installed = plan["installed"] as? Bool else {
      throw BusinessError("invalid")
    }
    return ["installed":downloads ? launch : installed,"available":downloads ? launch : supported]
  }

  static func publication(_ action: String, owner: Bool, latest: Bool, busy: Bool, verified: Bool) throws {
    let plan = try host("marketPlan", ["phase":"publish","action":action,"owner":owner,
        "latest":latest,"busy":busy,"verified":verified])
    guard let next = plan["next"] as? String else { throw BusinessError("invalid") }
    if next != "replace" && next != "remove" { throw BusinessError(next) }
  }

  static func marketURL(_ origin: URL, _ cursor: String?, owner: Bool = false) -> URL? {
    var args: [String:Any] = ["private":owner]
    args["cursor"] = cursor
    guard let plan = try? host("marketRequest", args), let path = plan["path"] as? String,
          path.hasPrefix(owner ? "/api/host/market/private?" : "/api/host/market?")
    else { return nil }
    return URL(string:path, relativeTo:origin)?.absoluteURL
  }

  static func marketItems(_ page: [String:Any]) -> [[String:Any]]? {
    (try? host("marketItems", page))?["apps"] as? [[String:Any]]
  }

  static func cursor(_ next: Any?, _ visited: Set<String>, _ count: Int, owner: Bool = false) throws -> String? {
    try host("catalog", ["next": next ?? NSNull(), "visited": Array(visited), "count": count,
                         "private": owner])["cursor"] as? String
  }

  typealias Step = @convention(c) (UnsafePointer<UInt8>?, Int, UnsafeMutablePointer<UInt8>?, Int) -> Int
  static let library: UnsafeMutableRawPointer? = {
    #if PHUB_COACH_TEST || PHUB_PROVIDER_TEST || PHUB_TASK_TEST
      let binary = Bundle.main.executableURL?.deletingLastPathComponent().appendingPathComponent("libPHubRig.dylib")
    #elseif os(iOS)
      let binary = Bundle.main.privateFrameworksURL?.appendingPathComponent("PHubRig.framework/PHubRig")
    #else
      let binary = Bundle.main.privateFrameworksURL?.appendingPathComponent("libPHubRig.dylib")
    #endif
    guard let binary else { return nil }
    return dlopen(binary.path, RTLD_LOCAL | RTLD_NOW | RTLD_FIRST)
  }()
}

struct BusinessError: Error {
  let code: String
  init(_ code: String) { self.code = code }

  // Only stable codes may cross the Rig channel. Never include a URL,
  // response body, account detail or localized network error.
  static func rigFailure(status: Int?, network: URLError.Code?, exceeded: Bool) -> String {
    if exceeded { return "too_large" }
    // Rejecting a non-200 response also causes URLSession to report cancelled.
    if let status, status != 200 { return "http_\(status)" }
    switch network {
    case .timedOut: return "timeout"
    case .cancelled: return "cancelled"
    case .some: return "network_error"
    case .none: return "model_failed"
    }
  }
}

struct MacAccountSession: Codable {
  let id: String
  let name: String
  let access: String
  let refresh: String
  let expiry: TimeInterval
  var email: String?
}

// No redirects to a second origin carrying authentication headers or a password.
/// v1 covered miniapps only. Do not route account requests through it without an explicit save.
enum HostProxy {
  private static var file: URL {
    FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
      .appendingPathComponent("PHub/host-proxy-v2")
  }

  static func normalize(_ value: String) throws -> String {
    if value.isEmpty { return "system" }
    let text = value.contains("://") ? value : "http://" + value
    guard text.utf8.count <= 290,
          text.range(of: #"^(http|socks5)://(\[[a-fA-F0-9:]+\]|[a-zA-Z0-9.-]+):[0-9]{1,5}$"#, options: .regularExpression) != nil,
          let parts = URLComponents(string: text), let host = parts.host, let port = parts.port,
          (1...65535).contains(port), let scheme = parts.scheme else { throw BusinessError("invalid") }
    if host.contains(":") {
      let raw = host.trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
      var binary = in6_addr()
      guard inet_pton(AF_INET6, raw, &binary) == 1 else { throw BusinessError("invalid") }
      return "\(scheme)://[\(raw.lowercased())]:\(port)"
    } else {
      guard host.utf8.count <= 253, host.split(separator: ".", omittingEmptySubsequences: false).allSatisfy({
        !$0.isEmpty && $0.utf8.count <= 63 && $0.first != "-" && $0.last != "-"
      }) else { throw BusinessError("invalid") }
    }
    return "\(scheme)://\(host.lowercased()):\(port)"
  }

  static var route: String {
    do {
      let stored = try String(contentsOf: file, encoding: .utf8)
      if stored == "system" || stored == "direct" { return stored }
      if !stored.isEmpty, (try? normalize(stored)) == stored { return stored }
    } catch let error as CocoaError where error.code == .fileReadNoSuchFile { return "system" }
    catch {}
    return "invalid"
  }

  static func configuration(_ route: String = HostProxy.route) -> URLSessionConfiguration {
    let config = URLSessionConfiguration.ephemeral
    if route == "system" { return config }
    if route == "direct" {
      config.connectionProxyDictionary = [:]
      return config
    }
    guard let parts = URLComponents(string: route), let host = parts.host, let port = parts.port else {
      // A malformed saved route must not silently switch to direct connections.
      config.protocolClasses = [BlockedProxyRequest.self]
      return config
    }
    let server = host.trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
    if parts.scheme == "socks5" {
      config.connectionProxyDictionary = ["SOCKSEnable":1, "SOCKSProxy":server, "SOCKSPort":port]
    } else {
      config.connectionProxyDictionary = ["HTTPEnable":1, "HTTPProxy":server, "HTTPPort":port,
                                          "HTTPSEnable":1, "HTTPSProxy":server, "HTTPSPort":port]
    }
    return config
  }

  static func settings(_ args: [String: Any], origin: URL?, reply: @escaping ([String: Any]) -> Void) throws {
    let address = (args["address"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    let candidate = args["action"] as? String == "save" && args["enabled"] as? Bool == false
      ? "direct" : try normalize(address)
    let action = args["action"] as? String
    if action == "save" {
      guard let enabled = args["enabled"] as? Bool else { throw BusinessError("invalid") }
      try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
      try (enabled ? candidate : "direct").write(to: file, atomically: true, encoding: .utf8)
    } else if action != "read" && action != "test" { throw BusinessError("invalid") }
    let current = route
    let state: [String: Any] = ["enabled": current != "direct", "canTest": origin != nil,
      "available": current != "invalid", "system": "（由系统决定）",
      "address": current.contains("://") ? current : ""]
    guard action == "test" else { return reply(state) }
    guard let origin else { throw BusinessError("unavailable") }
    let config = configuration(candidate)
    config.timeoutIntervalForResource = 8
    config.httpCookieStorage = nil
    config.urlCache = nil
    config.urlCredentialStorage = nil
    var request = URLRequest(url: origin.appendingPathComponent("workspace"))
    request.httpMethod = "HEAD"
    let session = URLSession(configuration: config, delegate: AccountTransport(), delegateQueue: .main)
    session.dataTask(with: request) { _, response, error in
      var value = state
      value["tested"] = error == nil && (200..<300).contains((response as? HTTPURLResponse)?.statusCode ?? 0)
      reply(value)
    }.resume()
    session.finishTasksAndInvalidate()
  }
}

private final class BlockedProxyRequest: URLProtocol {
  override class func canInit(with request: URLRequest) -> Bool { true }
  override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
  override func startLoading() { client?.urlProtocol(self, didFailWithError: URLError(.cannotConnectToHost)) }
  override func stopLoading() {}
}

private final class AccountTransport: NSObject, URLSessionTaskDelegate {
  func urlSession(_ session: URLSession, task: URLSessionTask,
                  willPerformHTTPRedirection response: HTTPURLResponse,
                  newRequest request: URLRequest,
                  completionHandler: @escaping (URLRequest?) -> Void) {
    completionHandler(nil)
  }
}

private final class RolePackageTransfer: NSObject, URLSessionDataDelegate, @unchecked Sendable {
  private let finish: (Int,Data?) -> Void
  private var body = Data()
  private var status = 0
  private let limit, minimum: Int

  init(limit: Int = 64 * 1024 * 1024, minimum: Int = 22, _ finish: @escaping (Int,Data?) -> Void) {
    self.limit = limit
    self.minimum = minimum
    self.finish = finish
  }

  func start(_ request: URLRequest) {
    let config = HostProxy.configuration()
    config.httpCookieStorage = nil
    config.urlCache = nil
    config.urlCredentialStorage = nil
    config.timeoutIntervalForResource = 180
    let session = URLSession(configuration:config,delegate:self,delegateQueue:nil)
    session.dataTask(with:request).resume()
    session.finishTasksAndInvalidate()
  }
  func urlSession(_ session: URLSession, task: URLSessionTask,
                  willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                  completionHandler: @escaping (URLRequest?) -> Void) {
    completionHandler(nil)
  }
  func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                  completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
    status = (response as? HTTPURLResponse)?.statusCode ?? 0
    completionHandler(status == 200 && response.expectedContentLength <= Int64(limit) ? .allow : .cancel)
  }
  func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
    guard data.count <= limit-body.count else { status = 0; dataTask.cancel(); return }
    body.append(data)
  }
  func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
    let result = error == nil && status == 200 && body.count >= minimum ? body : nil
    DispatchQueue.main.async { [self] in finish(status,result) }
  }
}

final class MacAccount {
  typealias TokenReply = (Result<String, BusinessError>) -> Void
  private static func setting(_ key: String) -> String {
    let value = (Bundle.main.object(forInfoDictionaryKey: key) as? String)?
      .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    if !value.isEmpty && !value.hasPrefix("$(") { return value }
    return ProcessInfo.processInfo.environment[key] ?? ""
  }

  static func origin(_ value: String) -> URL? {
    guard let u = URL(string: value), u.scheme == "https", u.host?.isEmpty == false,
          u.user == nil, u.password == nil, u.query == nil, u.fragment == nil,
          u.path.isEmpty || u.path == "/" else { return nil }
    return u
  }

  static func isPublicKey(_ value: String) -> Bool {
    if value.hasPrefix("sb_publishable_") && value.count > 15 {
      return value.range(of: "^[a-zA-Z0-9_\\-]+$", options: .regularExpression) != nil
    }
    let fields = value.components(separatedBy: ".")
    guard fields.count == 3 else { return false }
    var raw = fields[1].replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
    while raw.count % 4 != 0 { raw += "=" }
    guard let bytes = Data(base64Encoded: raw),
          let claims = try? JSONSerialization.jsonObject(with: bytes) as? [String: Any] else { return false }
    return claims["role"] as? String == "anon"
  }

  let release = MacAccount.origin(MacAccount.setting("WORKBENCH_RELEASE_ORIGIN"))
  private let auth = MacAccount.origin(MacAccount.setting("WORKBENCH_AUTH_ORIGIN"))
  private let key = MacAccount.setting("WORKBENCH_AUTH_KEY")
  private var transport: (String, URLSession)?
  private var http: URLSession {
    let route = HostProxy.route
    if let transport, transport.0 == route { return transport.1 }
    transport?.1.finishTasksAndInvalidate()
    let config = HostProxy.configuration(route)
    config.httpCookieStorage = nil
    config.urlCache = nil
    config.urlCredentialStorage = nil
    config.timeoutIntervalForResource = 25
    let session = URLSession(configuration: config, delegate: AccountTransport(), delegateQueue: .main)
    transport = (route, session)
    return session
  }
  private(set) var session: MacAccountSession?
  var configured: Bool { release != nil && auth != nil && MacAccount.isPublicKey(key) }
  var changed: (() -> Void)?
  private var revision = UUID()
  private var refreshing: [TokenReply] = []
  private var authenticating = false

  // Bind the credential to BOTH endpoints. Changing the release origin cannot
  // redirect an existing authenticated customer's requests to another server.
  private var keychain: [String: Any] {
    let endpoints = [auth?.absoluteString ?? "", release?.absoluteString ?? ""].joined(separator: "|")
    return [kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: (Bundle.main.bundleIdentifier ?? "phub") + ".host.auth",
            kSecAttrAccount as String: endpoints]
  }

  init() {
    guard configured else { return }
    var query = keychain
    query[kSecReturnData as String] = true
    query[kSecMatchLimit as String] = kSecMatchLimitOne
    var found: CFTypeRef?
    if SecItemCopyMatching(query as CFDictionary, &found) == errSecSuccess, let bytes = found as? Data {
      session = try? JSONDecoder().decode(MacAccountSession.self, from: bytes)
    }
  }

  private func save(_ next: MacAccountSession) -> Bool {
    guard let data = try? JSONEncoder().encode(next) else { return false }
    var attrs = [kSecValueData as String: data as Any]
    let status = SecItemUpdate(keychain as CFDictionary, attrs as CFDictionary)
    if status == errSecItemNotFound {
      attrs.merge(keychain) { _, attr in attr }
      attrs[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
      guard SecItemAdd(attrs as CFDictionary, nil) == errSecSuccess else { return false }
    } else if status != errSecSuccess { return false }
    session = next
    return true
  }

  private func invalidate() -> Bool {
    let status = SecItemDelete(keychain as CFDictionary)
    guard status == errSecSuccess || status == errSecItemNotFound else { return false }
    session = nil
    modelCredentials = nil
    selectedPhoto = nil
    revision = UUID()
    resetDirectory()
    let listeners = refreshing
    refreshing.removeAll()
    changed?()
    listeners.forEach { $0(.failure(BusinessError("account_changed"))) }
    return true
  }

  func logout() -> Bool {
    guard let current = session, let auth = auth, invalidate() else { return false }
    var components = URLComponents(url: auth.appendingPathComponent("auth/v1/logout"), resolvingAgainstBaseURL: false)
    components?.queryItems = [URLQueryItem(name: "scope", value: "local")]
    if let url = components?.url {
      var req = URLRequest(url: url)
      req.httpMethod = "POST"
      req.setValue(key, forHTTPHeaderField: "apikey")
      req.setValue("Bearer " + current.access, forHTTPHeaderField: "Authorization")
      http.dataTask(with: req).resume()
    }
    return true
  }

  private var portraits = [String: Data]()
  private var portraitGeneration = 0

  func storage(_ args: [String: Any]) throws -> [String: Any] {
    guard release != nil else { throw BusinessError("unavailable") }
    switch args["action"] as? String {
    case "read": break
    case "clear":
      guard args["id"] as? String == "IMAGES" else { throw BusinessError("invalid") }
      portraitGeneration += 1
      portraits.removeAll()
    default: throw BusinessError("invalid")
    }
    return ["previewOnly": true, "IMAGES": portraits.values.reduce(0) { $0 + $1.count }]
  }
  private var directoryRows = [String: [String: Any]]()
  private var modelCredentials: (owner: String, base: URL, key: String, expires: TimeInterval)?
  private var catalogUpdated: Int64 = 0
  private var chatModels = [[String: String]]() {
    didSet { catalogUpdated = Int64(Date().timeIntervalSince1970 * 1000) }
  }
  private func chatChoice(_ model: String?) -> [String:Any]? {
    try? BundledRig.host("chatChoice", [
      "model":model ?? "", "ids":chatModels.compactMap { $0["id"] },
      "updated":catalogUpdated, "now":Int64(Date().timeIntervalSince1970 * 1000)
    ])
  }
  private func resetDirectory() {
    chatModels.removeAll()
    portraitGeneration += 1
    portraits.removeAll()
    directoryRows.removeAll()
  }

  var pages: [String] {
    var result = ["accountPages", "profile.account"]
    if release != nil { result += ["role.directory", "profile.storage"] }
    if configured { result += session == nil ? ["login"] : ["profile.profile", "profile.redeem", "profile.auth"] }
    return result
  }

  typealias PageReply = (Result<[String: Any], BusinessError>) -> Void
  private var pageBusy = false
  private var selectedPhoto: (id: String, jpeg: Data)?
  typealias PickPhoto = (@escaping (URL?) -> Void) -> Void

  func accountPage(_ args: [String: Any], foreground: Bool, pick: PickPhoto, completion: @escaping PageReply) {
    guard let page = args["page"] as? String, (page == "login" || page.hasPrefix("profile.")), pages.contains(page),
          let action = args["action"] as? String else { return completion(.failure(BusinessError("unavailable"))) }
    if page == "profile.account" && action == "read" {
      return completion(.success(["signedIn": session != nil, "configured": configured, "email": session?.email ?? ""]))
    }
    if page == "login" && action == "read" { return completion(.success(["google": false])) }
    guard foreground else { return completion(.failure(BusinessError("foreground_required"))) }
    guard !pageBusy else { return completion(.failure(BusinessError("busy"))) }
    pageBusy = true
    let done: PageReply = { result in
      self.pageBusy = false
      completion(result)
    }
    if page == "login" { return loginPage(args, action: action, completion: done) }
    guard let user = session, let release else { return done(.failure(BusinessError("unauthorized"))) }
    do {
      if page == "profile.auth" {
        let plan = try BundledRig.host("grantRequest", args)
        guard let path = plan["path"] as? String, let method = plan["method"] as? String,
              let query = plan["query"] as? String else { throw BusinessError("invalid") }
        var components = URLComponents()
        components.percentEncodedQuery = query.isEmpty ? nil : query
        return catalogRequest(path, query: components.queryItems ?? [], signed: true, method: method, completion: done)
      }
      if page == "profile.profile" && action == "pick" {
        let expected = revision
        return pick { url in
          guard let url else { return done(.failure(BusinessError("cancelled"))) }
          DispatchQueue.global(qos: .userInitiated).async {
            let data = Self.avatar(url)
            DispatchQueue.main.async {
              guard self.revision == expected else { return done(.failure(BusinessError("account_changed"))) }
              guard let data else { return done(.failure(BusinessError("invalid_image"))) }
              let id = UUID().uuidString
              self.selectedPhoto = (id, data)
              done(.success(["selection": id, "preview": data]))
            }
          }
        }
      }
      let request = try Self.accountRequest(page, action: action, args: args, release: release,
                                            user: user.id, photo: selectedPhoto)
      perform(request, page: page, action: action, user: user.id, revision: revision, retry: true, completion: done)
    } catch { done(.failure(BusinessError("invalid"))) }
  }

  private func loginPage(_ args: [String: Any], action: String, completion: @escaping PageReply) {
    guard session == nil, let email = args["email"] as? String,
          ["signup", "recover", "password"].contains(action) else {
      return completion(.failure(BusinessError("invalid")))
    }
    let password = args["password"] as? String ?? ""
    if action != "password" {
      request(grant: action, body: ["email":email, "password":password]) { result in
        completion(result.map { _ in [:] }.mapError {
          $0.code == "unauthorized" ? BusinessError("auth_rejected") : $0
        })
      }
      return
    }
    login(email: email, password: password) { result in
      switch result {
      case .success: completion(.success([:]))
      case let .failure(error):
        completion(.failure(error.code == "unauthorized" ? BusinessError("auth_rejected") : error))
      }
    }
  }

  func login(email: String, password: String, completion: @escaping TokenReply) {
    guard session == nil && !authenticating else { return completion(.failure(BusinessError("busy"))) }
    authenticating = true
    request(grant: "password", body: ["email": email, "password": password]) { result in
      self.authenticating = false
      if case .success = result {
        self.revision = UUID()
        self.resetDirectory()
        self.changed?()
      }
      completion(result)
    }
  }

  func token(rejected: String? = nil, _ completion: @escaping TokenReply) {
    guard let current = session else { return completion(.failure(BusinessError("unauthorized"))) }
    guard let next = try? BundledRig.host("sessionStep", ["phase":"read","expiry":Int64(current.expiry),
        "now":Int64(Date().timeIntervalSince1970), "rejected":rejected != nil, "rotated":rejected != current.access,
        "inflight":!refreshing.isEmpty])["next"] as? String else {
      return completion(.failure(BusinessError("unavailable")))
    }
    switch next {
    case "use": return completion(.success(current.access))
    case "join": refreshing.append(completion); return
    case "refresh": refreshing.append(completion)
    default: return completion(.failure(BusinessError("failed")))
    }
    let generation = revision
    request(grant: "refresh_token", body: ["refresh_token": current.refresh]) { result in
      guard self.revision == generation else { return }
      let listeners = self.refreshing
      self.refreshing.removeAll()
      // A listener may synchronously invalidate the generation before the next runs.
      for listener in listeners {
        listener(self.revision == generation ? result : .failure(BusinessError("account_changed")))
      }
    }
  }

  static func parse(_ data: Data, previous: MacAccountSession?) -> MacAccountSession? {
    guard data.count <= 128 * 1024,
          let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
    var input: [String: Any] = ["response":json, "now":Int64(Date().timeIntervalSince1970)]
    if let previous {
      input["previous"] = ["id":previous.id, "name":previous.name, "email":previous.email ?? ""]
    }
    guard let result = try? BundledRig.host("session", input),
          let raw = try? JSONSerialization.data(withJSONObject: result) else { return nil }
    return try? JSONDecoder().decode(MacAccountSession.self, from: raw)
  }

  private func tokenRequest(_ action: String, _ fields: [String:String]) -> URLRequest? {
    var input = fields
    input["action"] = action
    guard let auth, let plan = try? BundledRig.host("grant", input),
          let path = plan["path"] as? String, let body = plan["body"] as? [String:String],
          let url = URL(string: path, relativeTo: auth.appendingPathComponent("", isDirectory: true))?.absoluteURL,
          let bytes = try? JSONSerialization.data(withJSONObject: body) else { return nil }
    var req = URLRequest(url:url)
    req.httpMethod = "POST"
    req.setValue(key, forHTTPHeaderField: "apikey")
    req.setValue("application/json", forHTTPHeaderField: "Content-Type")
    req.httpBody = bytes
    return req
  }

  private func request(grant: String, body: [String: String], completion: @escaping TokenReply) {
    guard configured else { return completion(.failure(BusinessError("unavailable"))) }
    guard let req = tokenRequest(grant, body) else { return completion(.failure(BusinessError("invalid"))) }
    let initiated = revision
    http.dataTask(with: req) { data, response, error in
      guard let decision = try? BundledRig.host("sessionStep", ["phase":"commit",
          "expected":initiated.uuidString, "current":self.revision.uuidString]),
          decision["next"] as? String == "accept" else {
        return completion(.failure(BusinessError("account_changed")))
      }
      guard error == nil, let response = response as? HTTPURLResponse, let data = data else {
        return completion(.failure(BusinessError("offline")))
      }
      guard let step = try? BundledRig.host("sessionStep", ["phase":"exchange","grant":grant,
          "status":response.statusCode]) else { return completion(.failure(BusinessError("failed"))) }
      switch step["next"] as? String {
      case "discard": return completion(.success(""))
      case "persist": break
      case "clear":
        if self.invalidate() { return }
        return completion(.failure(BusinessError("unauthorized")))
      default: return completion(.failure(BusinessError(step["code"] as? String ?? "failed")))
      }
      guard let next = Self.parse(data, previous: self.session),
            self.save(next) else { return completion(.failure(BusinessError("failed"))) }
      completion(.success(next.access))
    }.resume()
  }
}

extension MacAccount {
  // Decode only the selected local file, apply EXIF rotation, then strip all metadata.
  static func rolePhoto(_ url: URL?, chat: Bool = false, completion: @escaping (Data?) -> Void) {
    guard let url else { return completion(nil) }
    DispatchQueue.global(qos: .userInitiated).async {
      let data = Self.avatar(url, chat: chat)
      DispatchQueue.main.async { completion(data) }
    }
  }

  private static func avatar(_ url: URL, chat: Bool = false) -> Data? {
    guard url.isFileURL else { return nil }
    let access = url.startAccessingSecurityScopedResource()
    defer { if access { url.stopAccessingSecurityScopedResource() } }
    guard let info = try? url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey, .isSymbolicLinkKey]),
          info.isRegularFile == true, info.isSymbolicLink != true,
          let size = info.fileSize, (1...16 * 1024 * 1024).contains(size),
          let source = CGImageSourceCreateWithURL(url as CFURL, nil),
          let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
          let width = props[kCGImagePropertyPixelWidth] as? Int,
          let height = props[kCGImagePropertyPixelHeight] as? Int,
          (1...16384).contains(width), (1...16384).contains(height), width * height <= 64000000 else { return nil }
    let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                    kCGImageSourceCreateThumbnailWithTransform: true,
                                    kCGImageSourceThumbnailMaxPixelSize: chat ? 512 : 1024]
    guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary),
          !chat || max(image.width, image.height) <= min(image.width, image.height) * 32 else { return nil }
    let outWidth = chat ? image.width : 256
    let outHeight = chat ? image.height : 256
    guard let context = CGContext(data: nil, width: outWidth, height: outHeight, bitsPerComponent: 8, bytesPerRow: 0,
                                  space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)
    else { return nil }
    let scale: CGFloat = chat ? 1 : 256 / CGFloat(min(image.width, image.height))
    let w = CGFloat(image.width) * scale, h = CGFloat(image.height) * scale
    context.interpolationQuality = .high
    context.setFillColor(gray: 1, alpha: 1)
    context.fill(CGRect(x: 0, y: 0, width: CGFloat(outWidth), height: CGFloat(outHeight)))
    context.draw(image, in: CGRect(x: (CGFloat(outWidth) - w) / 2, y: (CGFloat(outHeight) - h) / 2, width: w, height: h))
    let bytes = NSMutableData()
    guard let output = context.makeImage(),
          let dest = CGImageDestinationCreateWithData(bytes, "public.jpeg" as CFString, 1, nil) else { return nil }
    CGImageDestinationAddImage(dest, output, [kCGImageDestinationLossyCompressionQuality: chat ? 0.85 : 0.9] as CFDictionary)
    guard CGImageDestinationFinalize(dest), bytes.length <= (chat ? 256 : 192) * 1024 else { return nil }
    return bytes as Data
  }

  static func accountRequest(_ page: String, action: String, args: [String: Any],
                             release: URL, user: String, photo: (id: String, jpeg: Data)? = nil) throws -> URLRequest {
    let profile = page == "profile.profile"
    guard profile || page == "profile.redeem" else { throw BusinessError("invalid") }
    var request = URLRequest(url: release.appendingPathComponent(profile ? "api/profile" : "api/credits"))
    request.setValue("application/json", forHTTPHeaderField: "Accept")
    if action == "read" { return request }
    var body: [String: String] = ["id": user]
    if profile {
      guard action == "save", let name = args["name"] as? String, name.unicodeScalars.count <= 40,
            let bio = args["bio"] as? String, bio.unicodeScalars.count <= 200,
            let version = args["version"] as? String, (1...128).contains(version.count) else { throw BusinessError("invalid") }
      body["display_name"] = name
      body["bio"] = bio
      body["updated_at"] = version
      if args["remove"] as? Bool == true {
        body["avatar_url"] = ""
      } else if args["selection"] != nil {
        guard let photo, photo.id == args["selection"] as? String else { throw BusinessError("invalid") }
        body["avatar_url"] = "data:image/jpeg;base64," + photo.jpeg.base64EncodedString()
      }
      request.httpMethod = "PATCH"
    } else {
      guard action == "redeem", let code = (args["code"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
            (1...128).contains(code.utf8.count) else { throw BusinessError("invalid") }
      body["code"] = code
      request.httpMethod = "POST"
    }
    request.setValue("application/json", forHTTPHeaderField: "Content-Type")
    request.httpBody = try JSONSerialization.data(withJSONObject: body)
    return request
  }

  private static func refreshRejected(_ status: Int, _ retry: Bool) -> Bool {
    let step = try? BundledRig.host("sessionStep", ["phase":"authorized","status":status,"attempt": retry ? 0 : 1])
    return step?["next"] as? String == "refresh"
  }

  private func perform(_ original: URLRequest, page: String, action: String, user: String,
                       revision expected: UUID, retry: Bool, rejected: String? = nil, completion: @escaping PageReply) {
    token(rejected: rejected) { token in
      guard self.revision == expected, self.session?.id == user else {
        return completion(.failure(BusinessError("account_changed")))
      }
      guard case let .success(access) = token else {
        if case let .failure(error) = token { completion(.failure(error)) }
        return
      }
      var request = original
      request.setValue("Bearer " + access, forHTTPHeaderField: "Authorization")
      self.http.dataTask(with: request) { data, response, error in
        guard self.revision == expected, self.session?.id == user else {
          return completion(.failure(BusinessError("account_changed")))
        }
        guard error == nil, let status = (response as? HTTPURLResponse)?.statusCode else {
          return completion(.failure(BusinessError("offline")))
        }
        if Self.refreshRejected(status, retry) {
          return self.perform(original, page: page, action: action, user: user,
                              revision: expected, retry: false, rejected: access, completion: completion)
        }
        guard (200..<300).contains(status) else {
          let reason: String
          switch status {
          case 401, 403: reason = "unauthorized"
          case 409: reason = "profile_conflict"
          case 422: reason = page == "profile.redeem" ? "invalid_code" : "invalid"
          case 429: reason = "rate_limited"
          default: reason = "failed"
          }
          return completion(.failure(BusinessError(reason)))
        }
        guard let data, data.count <= 512 * 1024,
              let row = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              row["id"] as? String == user else { return completion(.failure(BusinessError("failed"))) }
        if page == "profile.profile" {
          guard let version = row["updated_at"] as? String, !version.isEmpty else {
            return completion(.failure(BusinessError("failed")))
          }
          let name = row["display_name"] as? String ?? ""
          let image = row["avatar_url"] as? String ?? ""
          self.selectedPhoto = nil
          var result: [String: Any] = ["name": name, "bio": row["bio"] as? String ?? "", "version": version,
                                       "canPickPhoto": true, "hasPhoto": !image.isEmpty]
          let prefix = "data:image/jpeg;base64,"
          if image.hasPrefix(prefix), let bytes = Data(base64Encoded: String(image.dropFirst(prefix.count))),
             bytes.count <= 192 * 1024 { result["preview"] = bytes }
          return completion(.success(result))
        }
        let redeemed = row["redeemed"] as? Bool == true
        if action == "redeem" && !redeemed { return completion(.failure(BusinessError("invalid_code"))) }
        if let points = row["points"] as? NSNumber, CFGetTypeID(points) != CFBooleanGetTypeID() {
          let format = NumberFormatter()
          format.numberStyle = .decimal
          format.maximumFractionDigits = 4
          return completion(.success(["balance": format.string(from: points) ?? points.stringValue,
                                      "redeemed": redeemed, "stale": false]))
        }
        // A successful redemption can omit the balance. Never resubmit the code.
        guard action == "redeem", redeemed, let site = self.release else {
          return completion(.failure(BusinessError("failed")))
        }
        self.perform(URLRequest(url: site.appendingPathComponent("api/credits")), page: page, action: "read",
                     user: user, revision: expected, retry: true) { result in
          guard self.revision == expected else { return completion(.failure(BusinessError("account_changed"))) }
          var output = (try? result.get()) ?? ["stale": true]
          output["redeemed"] = true
          completion(.success(output))
        }
      }.resume()
    }
  }
}

extension MacAccount {
  static func validCardID(_ value: String) -> Bool {
    (1...80).contains(value.utf8.count) &&
      value.range(of: #"\A[A-Za-z0-9][A-Za-z0-9._-]*\z"#, options: .regularExpression) != nil
  }

  static func card(_ raw: [String: Any]) throws -> [String: Any] {
    guard let id = raw["id"] as? String, validCardID(id),
          let name = (raw["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
          !name.isEmpty else { throw BusinessError("failed") }
    var row: [String: Any] = ["id": id, "name": String(String.UnicodeScalarView(name.unicodeScalars.prefix(120))),
      "tags": Array((raw["tags"] as? [String] ?? []).prefix(40)), "editable": false]
    for (source, target) in [("description", "description"), ("persona", "prompt"), ("greeting", "greeting"), ("scenario", "scenario")] {
      row[target] = String(String.UnicodeScalarView((raw[source] as? String ?? "").unicodeScalars.prefix(8000)))
    }
    row["portraitHash"] = raw["portraitHash"] as? String
    row["voiceHash"] = raw["voiceHash"] as? String
    row["recording"] = raw["voiceHash"] is String
    if let avatar = raw["avatar"] as? [String:Any] {
      guard let hash = avatar["sha256"] as? String, hash.utf8.count == 64,
            hash.allSatisfy({ $0.isASCII && $0.isHexDigit && !$0.isUppercase }),
            let scale = avatar["scale"] as? Double, (0.55...1.65).contains(scale),
            let motion = avatar["motion"] as? Double, (0.25...1).contains(motion),
            let x = avatar["x"] as? Double, (0...1).contains(x),
            let y = avatar["y"] as? Double, (0...1).contains(y) else { throw BusinessError("invalid") }
      row["model"] = true
      row["avatarSpec"] = ["sha256":hash,"scale":scale,"motion":motion,"x":x,"y":y] as [String:Any]
    }
    return row
  }

  static func referencePCM(_ data: Data) -> Data? {
    guard data.count <= 1_000_000,
          let row = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
          let text = (row["text"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
          (1...300).contains(text.utf16.count), let encoded = row["pcm"] as? String,
          let pcm = Data(base64Encoded: encoded), (48000...720000).contains(pcm.count),
          pcm.count.isMultiple(of: 2) else { return nil }
    return pcm
  }

  private static func digest(_ bytes: Data) -> String {
    SHA256.hash(data: bytes).map { String(format: "%02x", $0) }.joined()
  }

  private func mediaFile(_ id: String, hash: String) -> URL? {
    guard let user = session?.id, let release, Self.validCardID(id),
          hash.utf8.count == 64, hash.allSatisfy({ $0.isASCII && $0.isHexDigit }),
          let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
    else { return nil }
    let key = Self.digest(Data("\(release.absoluteString)|\(user)|\(id)".utf8))
    return base.appendingPathComponent("PHub/RoleMedia-v1/\(key)/\(hash)")
  }

  private func media(_ id: String, hash: String, voice: Bool, install: Bool,
                     offline: Bool = false, completion: @escaping (Data?) -> Void) {
    guard Self.validCardID(id), hash.utf8.count == 64, hash.allSatisfy({ $0.isASCII && $0.isHexDigit }),
          !voice || session != nil else { return completion(nil) }
    let file = mediaFile(id, hash: hash)
    let limit = voice ? 1_000_000 : 262144
    if let file, let info = try? file.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey]),
       info.isRegularFile == true, info.isSymbolicLink == false, (info.fileSize ?? Int.max) <= limit,
       let bytes = try? Data(contentsOf: file), Self.digest(bytes) == hash {
      return completion(voice ? Self.referencePCM(bytes) : bytes)
    }
    if offline { return completion(nil) }
    if !voice && !install, let bytes = portraits[hash] { return completion(bytes) }
    let generation = portraitGeneration
    let kind = voice ? "reference" : "portrait"
    catalogRequest("characters/\(id)/\(kind)", query: [URLQueryItem(name: "sha256", value: hash)],
                   signed: voice, mediaLimit: limit) { result in
      guard case let .success(row) = result, let bytes = row["media"] as? Data,
            Self.digest(bytes) == hash else { return completion(nil) }
      let decoded: Data? = voice ? Self.referencePCM(bytes) : bytes
      guard decoded != nil else { return completion(nil) }
      if install {
        guard let file else { return completion(nil) }
        do {
          try FileManager.default.createDirectory(at: file.deletingLastPathComponent(),
            withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
          try bytes.write(to: file, options: .atomic)
        } catch { return completion(nil) }
      }
      if !voice && !install && self.portraitGeneration == generation {
        // Each verified portrait is at most 256 KiB.
        if self.portraits.count >= 32, let first = self.portraits.keys.first {
          self.portraits.removeValue(forKey: first)
        }
        self.portraits[hash] = bytes
      }
      completion(decoded)
    }
  }

  func portrait(_ args: [String: Any], installedHash: String?, completion: @escaping (Data?) -> Void) {
    guard let id = args["id"] as? String else { return completion(nil) }
    let remote = args["page"] as? String == "role.directory"
    let hash = remote ? directoryRows[id]?["portraitHash"] as? String : installedHash
    guard let hash else { return completion(nil) }
    media(id, hash: hash, voice: false, install: false, offline: !remote, completion: completion)
  }

  func recording(_ args: [String: Any], installedHash: String?, completion: @escaping (Data?) -> Void) {
    guard let id = args["id"] as? String, session != nil else { return completion(nil) }
    let remote = args["page"] as? String == "role.directory" && args["action"] as? String == "recording"
    let local = args["page"] as? String == "role.edit" && args["action"] as? String == "sample"
    let hash = remote ? directoryRows[id]?["voiceHash"] as? String : installedHash
    guard remote || local, let hash else { return completion(nil) }
    media(id, hash: hash, voice: true, install: false, offline: local, completion: completion)
  }

  private func installMedia(_ id: String, card: [String: Any], completion: @escaping (Bool) -> Void) {
    let audio: () -> Void = {
      guard let hash = card["voiceHash"] as? String else { return completion(true) }
      self.media(id, hash: hash, voice: true, install: true) { completion($0 != nil) }
    }
    guard let hash = card["portraitHash"] as? String else { return audio() }
    media(id, hash: hash, voice: false, install: true) { data in
      if data == nil { completion(false) } else { audio() }
    }
  }

  struct ChatAccess {
    let base: URL
    let key, model: String
  }

  func invalidateModelCredentials() { modelCredentials = nil }

  func chatAccess(model: String?, done: @escaping (Result<ChatAccess, BusinessError>) -> Void) {
    guard let user = session?.id else { return done(.failure(BusinessError("unauthorized"))) }
    let expected = revision
    func resolve(_ selected: String) {
      guard expected == revision, session?.id == user else { return done(.failure(BusinessError("account_changed"))) }
      if let cached = modelCredentials, cached.owner == user, cached.expires > ProcessInfo.processInfo.systemUptime {
        return done(.success(ChatAccess(base: cached.base, key: cached.key, model: selected)))
      }
      catalogRequest("newapi-credentials", body: [:], signed: true) { result in
        done(result.flatMap { row in
          guard let plan = try? BundledRig.host("cloudCredentials", row),
                let address = plan["base"] as? String, let base = URL(string: address),
                let ttl = plan["ttlSeconds"] as? Int, let secret = row["apiKey"] as? String
          else { return .failure(BusinessError("unavailable")) }
          self.modelCredentials = (user, base, secret, ProcessInfo.processInfo.systemUptime + Double(ttl))
          return .success(ChatAccess(base: base, key: secret, model: selected))
        })
      }
    }
    func choice() -> String? {
      self.chatChoice(model)?["model"] as? String
    }
    guard let selected = choice() else { return done(.failure(BusinessError("invalid"))) }
    if !selected.isEmpty { return resolve(selected) }
    catalogRequest("models", signed: true) { result in
      switch result {
      case .failure(let error): done(.failure(error))
      case .success(let row):
        self.chatModels = row["models"] as? [[String: String]] ?? []
        guard let first = choice(), !first.isEmpty else { return done(.failure(BusinessError("unavailable"))) }
        resolve(first)
      }
    }
  }

  func modelSettings(_ args: [String: Any], selected: String?, engine: String,
                     select: (String?) throws -> Void, completion: @escaping PageReply) throws {
    guard session != nil, configured else { throw BusinessError("unauthorized") }
    func snapshot(_ name: String, _ id: String?) -> [String: Any] {
      var result: [String: Any] = ["cloud": true, "cloudModels": chatModels, "cloudRefresh": chatChoice(nil)?["refreshCatalog"] as? Bool ?? true, "engine": name]
      result["selected"] = id
      return result
    }
    switch args["action"] as? String {
    case "read": completion(.success(snapshot(engine, selected)))
    case "cloud":
      guard let id = args["id"] as? String else { throw BusinessError("invalid") }
      let plan = try BundledRig.host("chatChoice", ["save":true, "model":id, "ids":chatModels.compactMap { $0["id"] }])
      guard plan["deny"] == nil else { throw BusinessError("invalid") }
      let choice = plan["selection"] as? String
      try select(choice)
      completion(.success(snapshot("cloud", choice)))
    case "cloudList":
      catalogRequest("models", signed: true) { result in
        completion(result.map { value in
          self.chatModels = value["models"] as? [[String: String]] ?? []
          return snapshot(engine, selected)
        })
      }
    default: throw BusinessError("invalid")
    }
  }

  static func parseChatModels(_ rows: [[String: Any]]) -> [[String: String]] {
    let result = try? BundledRig.host("chatModels", ["rows":rows])
    return result?["models"] as? [[String:String]] ?? []
  }

  private func catalogRequest(_ path: String, query: [URLQueryItem] = [], body: [String: Any]? = nil,
                              signed: Bool, method: String = "GET", retry: Bool = true, rejected: String? = nil, mediaLimit: Int? = nil, completion: @escaping PageReply) {
    let modelAPI = path == "models" || path == "newapi-credentials"
    let route = path == "models" ? "rest/v1/ai_models" :
      (path == "newapi-credentials" ? "functions/v1/newapi-credentials" : "api/host/" + path)
    guard let base = modelAPI ? auth : release, var parts = URLComponents(url: base.appendingPathComponent(route),
      resolvingAgainstBaseURL: false) else { return completion(.failure(BusinessError("unavailable"))) }
    if path == "models" {
      guard let query = (try? BundledRig.host("chatCatalog", [:]))?["query"] as? String
        else { return completion(.failure(BusinessError("unavailable"))) }
      parts.query = query
    }
    if !query.isEmpty { parts.queryItems = query }
    guard let url = parts.url else { return completion(.failure(BusinessError("invalid"))) }
    let expected = revision
    let send: TokenReply = { result in
      guard expected == self.revision else { return completion(.failure(BusinessError("account_changed"))) }
      guard case let .success(access) = result else {
        if case let .failure(error) = result { completion(.failure(error)) }
        return
      }
      var request = URLRequest(url: url, timeoutInterval: mediaLimit == nil ? 25 : 8)
      request.setValue(mediaLimit == nil ? "application/json" : "*/*", forHTTPHeaderField: "Accept")
      request.httpMethod = method
      if modelAPI { request.setValue(self.key, forHTTPHeaderField: "apikey") }
      if signed { request.setValue("Bearer " + access, forHTTPHeaderField: "Authorization") }
      if let body {
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try? JSONSerialization.data(withJSONObject: body)
      }
      if mediaLimit == 67108864 {
        request.timeoutInterval = 180
        request.setValue("application/zip", forHTTPHeaderField:"Accept")
        RolePackageTransfer { status,bytes in
          guard expected == self.revision else { return completion(.failure(BusinessError("account_changed"))) }
          if Self.refreshRejected(status, retry) {
            return self.catalogRequest(path,query:query,signed:true,retry:false,rejected:access,mediaLimit:mediaLimit,completion:completion)
          }
          guard let bytes else { return completion(.failure(BusinessError("failed"))) }
          completion(.success(["media":bytes]))
        }.start(request)
        return
      }
      self.http.dataTask(with: request) { data, response, error in
        guard expected == self.revision else { return completion(.failure(BusinessError("account_changed"))) }
        guard error == nil, let status = (response as? HTTPURLResponse)?.statusCode else {
          return completion(.failure(BusinessError("offline")))
        }
        if signed && Self.refreshRejected(status, retry) {
          return self.catalogRequest(path, query: query, body: body, signed: true, method: method, retry: false, rejected: access, mediaLimit: mediaLimit, completion: completion)
        }
        if path == "models", status == 200, let data, data.count <= 2 * 1024 * 1024,
           let rows = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] {
          return completion(.success(["models": Self.parseChatModels(rows)]))
        }
        if let mediaLimit {
          guard status == 200, let data, (1...mediaLimit).contains(data.count) else {
            return completion(.failure(BusinessError("failed")))
          }
          return completion(.success(["media": data]))
        }
        guard (200..<300).contains(status), let data, data.count <= 2 * 1024 * 1024,
              let value = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
        else { return completion(.failure(BusinessError(status == 429 ? "rate_limited" : "failed"))) }
        completion(.success(value))
      }.resume()
    }
    if signed { token(rejected: rejected, send) } else { send(.success("")) }
  }

  func directory(_ args: [String: Any], installed: [[String: Any]],
                 install: @escaping ([String: Any]) throws -> Void, completion: @escaping PageReply) {
    guard !pageBusy else { return completion(.failure(BusinessError("busy"))) }
    guard let action = args["action"] as? String, release != nil else {
      return completion(.failure(BusinessError("unavailable")))
    }
    let signed = session != nil
    let expected = revision
    pageBusy = true
    let done: PageReply = { result in
      self.pageBusy = false
      completion(self.revision == expected ? result : .failure(BusinessError("account_changed")))
    }
    if action != "list" {
      guard signed, let id = args["id"] as? String,
            let entry = directoryRows[id] else {
        return done(.failure(BusinessError("invalid")))
      }
      if action == "avatarPackage" {
        guard let spec = entry["avatarSpec"] as? [String:Any],
              let hash = spec["sha256"] as? String else { return done(.failure(BusinessError("invalid"))) }
        return catalogRequest("characters/\(id)/avatar",query:[URLQueryItem(name:"sha256",value:hash)],
                              signed:true,mediaLimit:67108864) { result in
          guard case .success(let response) = result, let data = response["media"] as? Data,
                Self.digest(data) == hash else { return done(.failure(BusinessError("failed"))) }
          done(.success(["zip":data,"digest":hash]))
        }
      }
      if action == "install" {
        if installed.contains(where: { $0["id"] as? String == id }) { return done(.success([:])) }
        var card = entry
        card["modelToken"] = args["modelToken"] as? String
        return installMedia(id, card: card) { ok in
          guard self.revision == expected, ok else { return done(.failure(BusinessError("failed"))) }
          do { try install(card); done(.success([:])) }
          catch { done(.failure(BusinessError("invalid"))) }
        }
      }
      guard ["like", "favorite"].contains(action), let enabled = args["enabled"] as? Bool else {
        return done(.failure(BusinessError("invalid")))
      }
      return catalogRequest("catalog/reactions", body: ["kind": "role", "ids": [id], "action": action,
        "enabled": enabled], signed: true) { result in
        guard self.revision == expected,
              case let .success(value) = result,
              let items = value["items"] as? [[String: Any]],
              let item = items.first(where: { $0["id"] as? String == id })
        else { return done(.failure(BusinessError("failed"))) }
        done(.success(item.filter { ["liked", "favorite", "likes"].contains($0.key) }))
      }
    }
    let cursor = args["cursor"] as? String
    var query = [URLQueryItem(name: "limit", value: "20")]
    if let cursor {
      guard Self.validCardID(cursor) else { return done(.failure(BusinessError("invalid"))) }
      query.append(URLQueryItem(name: "cursor", value: cursor))
    }
    catalogRequest(signed ? "characters" : "characters/catalog", query: query, signed: signed) { result in
      if case .failure = result { return done(result) }
      guard case let .success(value) = result, let raw = value["characters"] as? [[String: Any]], raw.count <= 20,
            let cards = try? raw.map(Self.card) else { return done(.failure(BusinessError("failed"))) }
      let ids = cards.compactMap { $0["id"] as? String }
      var page: [String: Any] = ["rows":cards.map { $0.filter { $0.key != "avatarSpec" } }, "installedRows":installed]
      page["nextCursor"] = value["nextCursor"] as? String
      func finish() {
        guard expected == self.revision else { return done(.failure(BusinessError("account_changed"))) }
        if cursor == nil { self.resetDirectory() }
        for (id, card) in zip(ids,cards) { self.directoryRows[id] = card }
        done(.success(page))
      }
      if ids.isEmpty { return finish() }
      func add(_ result: Result<[String: Any],BusinessError>, _ key: String) {
        guard case let .success(data) = result, let items = data["items"] as? [[String:Any]]
        else { page["partial"] = true; return }
        page[key] = items
      }
      let labels = [URLQueryItem(name: "kind", value: "role")] + ids.map { URLQueryItem(name: "id", value: $0) }
      self.catalogRequest("catalog/labels", query: labels, signed: false) { result in
        guard expected == self.revision else { return done(.failure(BusinessError("account_changed"))) }
        add(result, "labels")
        if !signed { return finish() }
        self.catalogRequest("catalog/reactions", body: ["kind": "role", "ids": ids], signed: true) { reactions in
          add(reactions, "reactions")
          finish()
        }
      }
    }
  }
}

// Only IDs in the native catalog may resolve to a file. An optional build
// without PHubSpeech retains the original pinned Qwen import.
struct HostWeight: Equatable {
    let index: Int32
    let id, name, title: String
    let size: Int
    let digest: String
    let visionIndex: Int32

    #if canImport(PHubSpeech)
    private static let restore: Void = {
        if let directory = model.installed?.deletingLastPathComponent() {
            _ = phub_weight_catalog(directory.path, nil)
        }
    }()
    private static func entry(_ index: Int32) -> HostWeight {
        let value = phub_weight_info(index)
        return HostWeight(index: index, id: String(cString: value.id), name: String(cString: value.name),
                          title: String(cString: value.title), size: Int(value.bytes),
                          digest: String(cString: value.digest), visionIndex: value.projector)
    }
    static let model = entry(0)
    static let projector = entry(1)
    static var all: [HostWeight] {
        _ = restore
        return (0..<phub_weight_count()).map(entry)
    }
    #else
    static let model = HostWeight(index: 0, id: "qwen", name: "rig-qw08", title: "Unsloth", size: 532517120,
        digest: "bd258782e35f7f458f8aced1adc053e6e92e89bc735ba3be89d38a06121dc517", visionIndex: 1)
    static let projector = HostWeight(index: 1, id: "vision", name: "rig-qw08-mmproj", title: "", size: 204987232,
        digest: "56e4c6cfe73b0c82e3e82bc518d7591997e61d81f723fc41a586f4fa69ea2453", visionIndex: -1)
    static var all: [HostWeight] { [model, projector] }
    #endif

    static var models: [HostWeight] { all.filter { !$0.title.isEmpty } }
    static func find(_ id: String?) -> HostWeight? { models.first { $0.id == id } }
    static func selected(_ id: String?) -> HostWeight? {
        let installed = models.filter { $0.file != nil }
        guard let plan = try? BundledRig.host("localChoice", [
            "model":id ?? "", "ids":installed.map { $0.id }
        ]), let chosen = plan["model"] as? String else { return nil }
        return installed.first { $0.id == chosen }
    }
    var vision: HostWeight? { visionIndex < 0 ? nil : Self.all.first { $0.index == visionIndex } }
    static func importTarget(_ id: Any?, vision: Bool, fallback: HostWeight?) throws -> HostWeight {
        guard let item = id == nil ? (vision ? fallback : model) : find(id as? String),
              let target = vision ? (item.file != nil ? item.vision : nil) : item
        else { throw BusinessError("invalid") }
        return target
    }
    var label: String { id == "miniCPM" ? "MiniCPM5 1B · Q4_K_M" : "Qwen3.5 0.8B · Q4_K_M" }
    var displayName: String { id == "qwen" ? "Qwen3.5 0.8B" : title + " · " + label }
    var removable: Bool { installed != nil && file == installed }
    func remove() throws {
        guard removable else { throw BusinessError("invalid") }
        for part in [vision, self].compactMap({ $0 }) where part.removable {
            if let file = part.installed { try FileManager.default.removeItem(at: file) }
        }
    }
    var installed: URL? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)
            .first?.appendingPathComponent("PHub/Models/" + name + ".gguf")
    }
    var file: URL? {
        [installed, Bundle.main.url(forResource: name, withExtension: "gguf")].compactMap { $0 }.first {
            guard let info = try? $0.resourceValues(forKeys: [.fileSizeKey,.isRegularFileKey,.isSymbolicLinkKey]) else { return false }
            return info.isRegularFile == true && info.isSymbolicLink != true && info.fileSize == size
        }
    }

    func install(_ source: URL) -> Result<Bool,BusinessError> {
        guard source.isFileURL, let destination = installed else { return .failure(BusinessError("invalid")) }
        let access = source.startAccessingSecurityScopedResource()
        defer { if access { source.stopAccessingSecurityScopedResource() } }
        let fm = FileManager.default
        let directory = destination.deletingLastPathComponent()
        let staging = directory.appendingPathComponent(UUID().uuidString)
        defer { try? fm.removeItem(at: staging) }
        do {
            let info = try source.resourceValues(forKeys: [.fileSizeKey,.isRegularFileKey,.isSymbolicLinkKey])
            guard info.isRegularFile == true, info.isSymbolicLink != true, info.fileSize == size else {
                return .failure(BusinessError("invalid"))
            }
            try fm.createDirectory(at: directory, withIntermediateDirectories: true)
            try fm.copyItem(at: source, to: staging)
            guard BundledRig.verifyModel(staging, size:size, digest:digest, cancelled:{ false }) else {
                return .failure(BusinessError("invalid"))
            }
            if fm.fileExists(atPath: destination.path) {
                _ = try fm.replaceItemAt(destination, withItemAt: staging)
            } else {
                try fm.moveItem(at: staging, to: destination)
            }
            return .success(true)
        } catch { return .failure(BusinessError("failed")) }
    }

}

// Only the Flutter host calls this transport. Never accept an absolute URL,
// arbitrary API path, authorization header or executable destination from Dart.
extension MacAccount {
  func serviceTransfer(_ args: [String: Any], owner: String, completion: @escaping PageReply) {
    guard let release, let action = args["action"] as? String, session != nil else {
      return completion(.failure(BusinessError("unauthorized")))
    }
    let key = args["key"] as? String ?? ""
    let expected = revision
    if action == "read" || action == "save" {
      let data = args["content"] as? String
      let grant = args["grant"] as? String
      let path = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("PHub/Services-v1/" + Self.serviceDigest(Data(owner.utf8)))
      let file = path.appendingPathComponent("packages.json")
      do {
        let original = FileManager.default.fileExists(atPath:file.path) ? try Data(contentsOf:file,options:.mappedIfSafe) : Data()
        guard original.count <= 12 * 1024 * 1024, let content = String(data:original,encoding:.utf8) else {
          throw BusinessError("storage_error")
        }
        let stamp = Self.serviceDigest(original)
        if action == "read" {
          return completion(.success(["content":content,"stamp":stamp,
              "origin":release.absoluteString.trimmingCharacters(in:CharacterSet(charactersIn:"/"))]))
        }
        guard key == stamp, let data, data.utf8.count <= 12 * 1024 * 1024,
              grant == nil || grant == session.map({ Self.serviceDigest(Data($0.access.utf8)) }) else {
          throw BusinessError("account_changed")
        }
        try FileManager.default.createDirectory(at:path,withIntermediateDirectories:true,attributes:[.posixPermissions:0o700])
        try Data(data.utf8).write(to:file,options:.atomic)
        try FileManager.default.setAttributes([.posixPermissions:0o600],ofItemAtPath:file.path)
        return completion(.success([:]))
      } catch let error as BusinessError { return completion(.failure(error)) }
      catch { return completion(.failure(BusinessError("storage_error"))) }
    }
    let uuid = #"[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"#
    var path: String
    var body: [String:Any]?
    var limit = 65536
    switch action {
    case "catalog" where key.utf8.count <= 2048:
      var parts = URLComponents()
      parts.queryItems = [URLQueryItem(name:"limit",value:"20")]
      if !key.isEmpty { parts.queryItems?.append(URLQueryItem(name:"cursor",value:key)) }
      path = "/api/host/services?" + (parts.percentEncodedQuery ?? "").replacingOccurrences(of:"+",with:"%2B")
      limit = 2097152
    case "resolve" where key.range(of:"^"+uuid+"\\z",options:.regularExpression) != nil:
      path = "/api/host/services/resolve"
      body = ["serviceId":key,"versionRange":"^1.0.0","apiVersion":1,"hostAbi":"phub-service-js-v1"]
    case "manifest", "session", "file":
      let file = action == "file"
      let pattern = "^"+uuid+"/"+uuid+(file ? #"/files/[A-Za-z0-9._/-]{1,512}\z"# : #"/manifest\z"#)
      guard key.range(of:pattern,options:.regularExpression) != nil,
            key.components(separatedBy:"/").allSatisfy({ !$0.isEmpty && $0 != "." && $0 != ".." }) else {
        return completion(.failure(BusinessError("invalid")))
      }
      if file { limit = 2097152 }
      path = "/distribution/v1/services/" + key + (action == "session" ? "?sessionServiceV1=1" : "")
    default: return completion(.failure(BusinessError("invalid")))
    }
    let origin = release.absoluteString.trimmingCharacters(in:CharacterSet(charactersIn:"/"))
    guard let url = URL(string:origin + path) else { return completion(.failure(BusinessError("invalid"))) }
    func fetch(_ retry: Bool, rejected: String? = nil) {
      token(rejected: rejected) { result in
        guard case .success(let access) = result, expected == self.revision else {
          return completion(.failure(BusinessError("unauthorized")))
        }
        let grant = Self.serviceDigest(Data(access.utf8))
        if let expectedGrant = args["grant"] as? String, grant != expectedGrant {
          return completion(.failure(BusinessError("account_changed")))
        }
        var request = URLRequest(url:url,timeoutInterval:25)
        request.setValue("Bearer " + access, forHTTPHeaderField:"Authorization")
        request.setValue(action == "file" ? "*/*" : "application/json", forHTTPHeaderField:"Accept")
        if let body {
          request.httpMethod = "POST"
          request.setValue("application/json",forHTTPHeaderField:"Content-Type")
          request.httpBody = try? JSONSerialization.data(withJSONObject:body)
        }
        RolePackageTransfer(limit:limit,minimum:0) { status, bytes in
          guard expected == self.revision, self.session?.access == access else {
            return completion(.failure(BusinessError("account_changed")))
          }
          if Self.refreshRejected(status, retry) { return fetch(false, rejected: access) }
          guard let bytes else { return completion(.failure(BusinessError("failed"))) }
          completion(.success(["origin":origin,"grant":grant,"content":bytes.base64EncodedString()]))
        }.start(request)
      }
    }
    fetch(true)
  }

  private static func serviceDigest(_ bytes: Data) -> String {
    SHA256.hash(data:bytes).map { String(format:"%02x",$0) }.joined()
  }
}
