import AVFoundation
import CoreImage
import CryptoKit
import Foundation
import ImageIO

/// A QR is a locator only. Neither its proof nor credentials enter Dart.
struct ScanLocator {
  let url: URL
  let app: String
  let build: String?
  private let assets: URL

  init(_ raw: String, origin: URL) throws {
    let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    guard text.utf8.count <= 2048, !text.unicodeScalars.contains(where: { $0.value <= 32 }), !text.contains("\\"), !text.contains("%"),
          let parts = URLComponents(string: text), let host = parts.host,
          parts.user == nil, parts.password == nil, parts.fragment == nil, parts.query == nil,
          let scheme = parts.scheme?.lowercased(), ["https", "http"].contains(scheme)
    else { throw BusinessError("invalid_qr") }
    let path = parts.percentEncodedPath
    let s = path.components(separatedBy: "/")
    guard s.count == 6 || s.count == 8, s[0].isEmpty, ["v1", "v2"].contains(s[2]),
          s[3] == "apps", UUID(uuidString: s[4]) != nil, s.last == "manifest"
    else { throw BusinessError("invalid_qr") }
    if s.count == 8 {
      let proof = s[6]
      guard s[1] == "development", UUID(uuidString: s[5]) != nil,
            UUID(uuidString: String(proof.prefix(36))) != nil,
            String(proof.dropFirst(36)).range(of: #"^\.[0-9]{1,16}\.[A-Za-z0-9_-]{43}(?:\.(?:[1-9]|1[0-5]))?$"#,
                                             options: .regularExpression) != nil
      else { throw BusinessError("invalid_qr") }
      build = s[5]
      assets = origin.appendingPathComponent("development/v1/apps/\(s[4])/\(s[5])/\(proof)/assets")
    } else {
      guard s[1] == "distribution" else { throw BusinessError("invalid_qr") }
      build = nil
      assets = origin.appendingPathComponent("distribution/v1/apps/\(s[4])/assets")
    }
    guard scheme == "https", scheme == origin.scheme, host.lowercased() == origin.host?.lowercased(),
          (parts.port ?? 443) == (origin.port ?? 443) else { throw BusinessError("wrong_origin") }
    app = s[4]
    url = origin.appendingPathComponent(String(path.dropFirst()))
  }

  struct File: Decodable {
    let path, sha256, url: String
    let bytes: Int
    func matches(_ data: Data) -> Bool {
      data.count == bytes && SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined() == sha256
    }
  }

  private struct Manifest: Decodable {
    let schemaVersion: Int
    let appId, releaseId, buildId, entrypoint: String
    let files: [File]
    let `public`: Bool?
  }

  // Other files never become execution inputs. All assets and capability
  // declarations come from the signed runner, including its own app.json.
  func entry(_ data: Data, authenticated: Bool) throws -> File {
    guard data.count <= 1 << 20, let m = try? JSONDecoder().decode(Manifest.self, from: data),
          (1...2).contains(m.schemaVersion), m.appId == app,
          UUID(uuidString: m.releaseId) != nil, UUID(uuidString: m.buildId) != nil,
          build == nil || (m.buildId == build && m.releaseId == build),
          authenticated || (build == nil && m.public == true),
          (1...256).contains(m.files.count),
          Set(m.files.map(\.path)).count == m.files.count, Set(m.files.map(\.url)).count == m.files.count
    else { throw BusinessError("invalid_qr") }
    let root = build == nil ? assets.appendingPathComponent(m.releaseId) : assets
    let bound = ReviewedApp.templates.first { $0.marketId == app.lowercased() }
    guard m.entrypoint == (bound?.entrypoint ?? "main.lynx.bundle"),
          let entry = m.files.first(where: { $0.path == m.entrypoint }),
          entry.url == root.appendingPathComponent(entry.path).absoluteString,
          (1...(16 << 20)).contains(entry.bytes), entry.sha256.count == 64
    else { throw BusinessError("unsupported_package") }
    return entry
  }
}

private final class ScanRequest: NSObject, URLSessionDataDelegate, @unchecked Sendable {
  private var data = Data()
  private var status = 0
  private let done: (Int, Data) -> Void
  init(done: @escaping (Int, Data) -> Void) { self.done = done }

  func start(_ url: URL, token: String?) -> URLSession {
    let config = HostProxy.configuration()
    config.timeoutIntervalForResource = 25
    config.httpCookieStorage = nil
    config.urlCredentialStorage = nil
    config.urlCache = nil
    var request = URLRequest(url: url)
    request.setValue("application/json", forHTTPHeaderField: "Accept")
    if url.lastPathComponent == "manifest" { request.setValue("1", forHTTPHeaderField: "X-Phub-MiniGame") }
    if let token { request.setValue("Bearer " + token, forHTTPHeaderField: "Authorization") }
    let session = URLSession(configuration: config, delegate: self, delegateQueue: .main)
    session.dataTask(with: request).resume()
    return session
  }

  func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                  newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
    completionHandler(nil)
  }

  func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                  completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
    status = (response as? HTTPURLResponse)?.statusCode ?? 0
    completionHandler(status == 200 && response.expectedContentLength <= 1 << 20 ? .allow : .cancel)
  }

  func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive bytes: Data) {
    if data.count + bytes.count > 1 << 20 { dataTask.cancel(); return }
    data.append(bytes)
  }

  func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
    session.finishTasksAndInvalidate()
    done(error == nil || status != 200 ? status : 0, data)
  }
}

private final class ScanCamera: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate, @unchecked Sendable {
  private let queue = DispatchQueue(label: "phub.scan.camera", qos: .userInitiated)
  private let context = CIContext()
  private let session = AVCaptureSession()
  private var last = Date.distantPast
  private var pending: ((String?, Data?) -> Void)?

  static func decode(_ image: CIImage, _ context: CIContext) -> String? {
    guard let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: context,
                                    options: [CIDetectorAccuracy: CIDetectorAccuracyHigh]) else { return nil }
    return detector.features(in: image).compactMap { ($0 as? CIQRCodeFeature)?.messageString }.first
  }

  static func album(_ url: URL) -> String? {
    guard url.isFileURL else { return nil }
    let access = url.startAccessingSecurityScopedResource()
    defer { if access { url.stopAccessingSecurityScopedResource() } }
    let opts: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                  kCGImageSourceCreateThumbnailWithTransform: true,
                                  kCGImageSourceThumbnailMaxPixelSize: 2048]
    guard let info = try? url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey, .isSymbolicLinkKey]),
          info.isRegularFile == true, info.isSymbolicLink == false, (1...(16 << 20)).contains(info.fileSize ?? 0),
          let source = CGImageSourceCreateWithURL(url as CFURL, nil),
          let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
          let w = props[kCGImagePropertyPixelWidth] as? Int, let h = props[kCGImagePropertyPixelHeight] as? Int,
          (1...16384).contains(w), (1...16384).contains(h), w * h <= 64000000,
          let image = CGImageSourceCreateThumbnailAtIndex(source, 0, opts as CFDictionary)
    else { return nil }
    return decode(CIImage(cgImage: image), CIContext())
  }

  func frame(_ reply: @escaping (String?, Data?) -> Void) {
    queue.async { [self] in
      if !session.isRunning {
        guard session.inputs.isEmpty, let camera = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: camera), session.canAddInput(input)
        else { return reply(nil, nil) }
        session.addInput(input)
        let output = AVCaptureVideoDataOutput()
        output.alwaysDiscardsLateVideoFrames = true
        output.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA]
        output.setSampleBufferDelegate(self, queue: queue)
        guard session.canAddOutput(output) else { return reply(nil, nil) }
        session.addOutput(output)
        if session.canSetSessionPreset(.vga640x480) { session.sessionPreset = .vga640x480 }
        #if os(iOS)
        if let connection = output.connection(with: .video), connection.isVideoOrientationSupported {
          connection.videoOrientation = .portrait
        }
        #endif
        session.startRunning()
      }
      pending = reply
    }
  }

  func stop() {
    queue.async { [self] in
      pending = nil
      for case let output as AVCaptureVideoDataOutput in session.outputs {
        output.setSampleBufferDelegate(nil, queue: nil)
      }
      if session.isRunning { session.stopRunning() }
    }
  }

  func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer,
                     from connection: AVCaptureConnection) {
    guard let reply = pending, Date().timeIntervalSince(last) >= 0.14,
          let buffer = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
    pending = nil
    last = Date()
    let image = CIImage(cvPixelBuffer: buffer)
    let text = Self.decode(image, context)
    let preview = text == nil ? context.jpegRepresentation(of: image, colorSpace: CGColorSpaceCreateDeviceRGB(), options: [:]) : nil
    reply(text, preview)
  }
}

// Main-thread state. Flutter asks for the next preview only after consuming
// the previous frame. A stopped or replaced attempt cannot complete a new one.
final class HostScanner {
  typealias Reply = (Result<[String: Any], BusinessError>) -> Void
  typealias Match = (String, ScanLocator.File, @escaping (String?) -> Void) -> Void
  private var camera: ScanCamera?
  private var request: URLSession?
  private var serial = UUID()
  private var waiting: Reply?

  private var continuation: (locator: ScanLocator, expires: TimeInterval, user: String?)?
  private var loginRequested = false

  func login(_ args: [String: Any]) {
    if args["page"] as? String == "login" && args["action"] as? String == "password" {
      loginRequested = args["resumeScan"] as? Bool == true
    }
  }

  func accountChanged(_ user: String?) {
    let pending = continuation
    let allow = loginRequested
    stop()
    if allow, let user, let pending, pending.user == nil, pending.expires > ProcessInfo.processInfo.systemUptime {
      continuation = (pending.locator, pending.expires, user)
    }
  }

  func canResume(_ user: String?) -> Bool {
    guard let user, let pending = continuation else { return false }
    return pending.user == user && pending.expires > ProcessInfo.processInfo.systemUptime
  }

  deinit {
    camera?.stop()
    request?.invalidateAndCancel()
  }

  func stop() {
    continuation = nil
    loginRequested = false
    complete(.failure(BusinessError("cancelled")))
  }

  private func complete(_ result: Result<[String: Any], BusinessError>, preview: Bool = false) {
    let reply = waiting
    serial = UUID()
    waiting = nil
    request?.invalidateAndCancel()
    request = nil
    if preview {
      let idle = serial
      DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in
        if self?.serial == idle { self?.stop() }
      }
    } else {
      camera?.stop()
      camera = nil
    }
    reply?(result)
  }

  func handle(_ args: [String: Any], auth: MacAccount, pick: MacAccount.PickPhoto,
              current: @escaping () -> Bool, match: @escaping Match, reply: @escaping Reply) {
    guard let action = args["action"] as? String else { return reply(.failure(BusinessError("invalid"))) }
    if action == "stop" { stop(); return reply(.success([:])) }
    guard let origin = auth.release, current() else { return reply(.failure(BusinessError("foreground_required"))) }
    let resume = action == "resume" && canResume(auth.session?.id) ? continuation?.locator : nil
    if action != "frame" { stop() }
    guard waiting == nil else { return reply(.failure(BusinessError("busy"))) }
    let attempt = UUID()
    serial = attempt
    waiting = reply
    let valid: () -> Bool = { [weak self] in
      guard let self, self.serial == attempt else { return false }
      guard current() else { self.stop(); return false }
      return true
    }
    let fail: (String) -> Void = { [weak self] code in
      if self?.serial == attempt { self?.complete(.failure(BusinessError(code))) }
    }
    let read: (String) -> Void = { [weak self] raw in
      guard let self, valid() else { return }
      self.camera?.stop()
      self.camera = nil
      do {
        let locator = try ScanLocator(raw, origin: origin)
        self.resolve(locator, auth: auth, signed: locator.build != nil, retry: true,
                     valid: valid, match: match)
      } catch let error as BusinessError { fail(error.code) }
      catch { fail("invalid_qr") }
    }
    if action == "resume" {
      guard let resume else { return fail("cancelled") }
      return resolve(resume, auth: auth, signed: true, retry: true, valid: valid, match: match)
    }
    if action == "album" {
      return pick { url in
        guard let url else { return fail("cancelled") }
        DispatchQueue.global(qos: .userInitiated).async {
          let text = ScanCamera.album(url)
          DispatchQueue.main.async {
            if let text { read(text) } else { fail("qr_missing") }
          }
        }
      }
    }
    let capture: () -> Void = { [weak self] in
      guard let self, valid(), let camera = self.camera else { return fail("camera_unavailable") }
      DispatchQueue.main.asyncAfter(deadline: .now() + 8) { [weak self, weak camera] in
        if let camera, self?.camera === camera { fail("camera_unavailable") }
      }
      camera.frame { [weak self] text, bytes in
        DispatchQueue.main.async {
          guard valid() else { return }
          if let text { read(text) }
          else if let bytes { self?.complete(.success(["state": "preview", "bytes": bytes]), preview: true) }
          else { fail("camera_unavailable") }
        }
      }
    }
    if action == "frame" { return capture() }
    guard action == "camera" else { return fail("invalid") }
    camera = ScanCamera()
    AVCaptureDevice.requestAccess(for: .video) { granted in
      DispatchQueue.main.async {
        if granted { capture() } else { fail("camera_denied") }
      }
    }
  }

  private func resolve(_ locator: ScanLocator, auth: MacAccount, signed: Bool, retry: Bool, rejected: String? = nil,
                       valid: @escaping () -> Bool, match: @escaping Match) {
    if signed && auth.session == nil {
      let expires = ProcessInfo.processInfo.systemUptime + 120
      continuation = (locator, expires, nil)
      DispatchQueue.main.asyncAfter(deadline: .now() + 120) { [weak self] in
        if self?.continuation?.expires == expires { self?.continuation = nil }
      }
      return complete(.success(["state": "login"]))
    }
    let send: MacAccount.TokenReply = { [weak self] result in
      guard let self, valid() else { return }
      guard case let .success(access) = result else {
        return self.complete(.failure(BusinessError("session_expired")))
      }
      let loader = ScanRequest { [weak self] status, data in
        guard let self, valid() else { return }
        self.request = nil
        if !signed && (status == 401 || status == 403) {
          return self.resolve(locator, auth: auth, signed: true, retry: true, valid: valid, match: match)
        }
        if signed && status == 401 && retry {
          return self.resolve(locator, auth: auth, signed: true, retry: false, rejected: access, valid: valid, match: match)
        }
        guard status == 200 else {
          return self.complete(.failure(BusinessError(status == 401 ? "session_expired" : "scan_failed")))
        }
        do {
          let entry = try locator.entry(data, authenticated: signed)
          match(locator.app, entry) { [weak self] id in
            guard let self, valid() else { return }
            guard let id else { return self.complete(.failure(BusinessError("unsupported_package"))) }
            self.complete(.success(["state": "verified", "id": id]))
          }
        } catch let error as BusinessError { self.complete(.failure(error)) }
        catch { self.complete(.failure(BusinessError("invalid_qr"))) }
      }
      self.request = loader.start(locator.url, token: signed ? access : nil)
    }
    if signed { auth.token(rejected: rejected, send) } else { send(.success("")) }
  }
}

// Owner-only listings are ephemeral. Do not forward manifests or credentials
// through Flutter, or install a private release into the public offline cache.
final class OwnerMarket {
  typealias Row = [String:Any]
  typealias Response = (Result<Any,BusinessError>) -> Void
  typealias Fetch = (URL, @escaping (Result<Data,BusinessError>) -> Void) -> Void
  private struct Listing {
    let locator: ScanLocator
    let release: String
    let build: String
    let target: String
    let name: String
    let description: String
  }
  private var scope = ""
  private var listings: [String:Listing] = [:]
  private var revision = UUID()

  func handle(_ method: String, args: Row, auth: MacAccount, available: [String],
              current: @escaping () -> Bool, match: @escaping HostScanner.Match, reply: @escaping Response) {
    guard let user = auth.session?.id, let origin = auth.release else {
      return reply(.failure(BusinessError("unauthorized")))
    }
    let valid = { current() && auth.session?.id == user }
    let fetch: Fetch = { url, finish in
      func send(_ retry: Bool, rejected: String? = nil) {
        guard valid() else { return finish(.failure(BusinessError("account_changed"))) }
        auth.token(rejected: rejected) { result in
          guard valid() else { return finish(.failure(BusinessError("account_changed"))) }
          guard case .success(let token) = result else { return finish(.failure(BusinessError("session_expired"))) }
          let loader = ScanRequest { status, data in
            guard valid() else { return finish(.failure(BusinessError("account_changed"))) }
            if status == 401 && !retry { return send(true, rejected: token) }
            guard status == 200 else {
              return finish(.failure(BusinessError(status == 0 ? "offline" : "unauthorized")))
            }
            finish(.success(data))
          }
          _ = loader.start(url, token:token)
        }
      }
      send(false)
    }
    request(method, args:args, origin:origin, available:available, current:valid,
            fetch:fetch, match:match, reply:reply)
  }

  func request(_ method: String, args: Row, origin: URL, available: [String], current: @escaping () -> Bool,
               fetch: @escaping Fetch, match: @escaping HostScanner.Match, reply: @escaping Response) {
    func fail(_ code: String) { reply(.failure(BusinessError(code))) }
    guard current(), let owner = args["scope"] as? String, !owner.isEmpty else { return fail("account_changed") }
    guard origin.scheme == "https", origin.host != nil, origin.user == nil, origin.password == nil,
          origin.query == nil, origin.fragment == nil else { return fail("invalid") }
    let opening = method == "openPrivate"
    let query = (args["query"] as? String ?? "").trimmingCharacters(in:.whitespacesAndNewlines)
    let selected: Listing?
    if opening {
      guard owner == scope, let id = args["id"] as? String, let entry = listings[id],
            available.contains(entry.target) else { return fail("invalid") }
      selected = entry
    } else {
      guard method == "privateMarket", query.count <= 256 else { return fail("invalid") }
      selected = nil
      scope = owner
      listings.removeAll()
      revision = UUID()
    }
    let ticket = revision
    func valid() -> Bool { current() && ticket == self.revision && self.scope == owner }
    func open(_ item: Listing) {
      fetch(item.locator.url) { result in
        guard valid() else { return fail("account_changed") }
        guard case .success(let data) = result else { return reply(result.map { $0 as Any }) }
        guard let manifest = try? JSONSerialization.jsonObject(with:data) as? Row,
              manifest["public"] == nil || manifest["public"] as? Bool == false,
              manifest["releaseId"] as? String == item.release, manifest["buildId"] as? String == item.build,
              let file = try? item.locator.entry(data,authenticated:true),
              ReviewedApp.marketTarget(project:item.locator.app,digest:file.sha256) == item.target
        else { return fail("unsupported_package") }
        match(item.locator.app,file) { target in
          guard valid() else { return fail("account_changed") }
          guard target == item.target else { return fail("unavailable") }
          reply(.success(item.target))
        }
      }
    }
    var visited = Set<String>(), seen = Set<String>()
    var found = [Listing]()
    func page(_ cursor: String?) {
      guard valid() else { return fail("account_changed") }
      var parts = URLComponents(url:origin.appendingPathComponent("api/host/market/private"),resolvingAgainstBaseURL:false)
      var parameters = [URLQueryItem(name:"limit",value:"50")]
      if let cursor { parameters.append(URLQueryItem(name:"after",value:cursor)) }
      parts?.queryItems = parameters
      guard let url = parts?.url else { return fail("invalid") }
      fetch(url) { result in
        guard valid() else { return fail("account_changed") }
        guard case .success(let data) = result else { return reply(result.map { $0 as Any }) }
        guard let body = try? JSONSerialization.jsonObject(with:data) as? Row,
              let rows = body["apps"] as? [Row], rows.count <= 50 else { return fail("invalid") }
        for row in rows {
          guard let app = row["id"] as? String, let target = ReviewedApp.marketTarget(project:app),
                available.contains(target), let title = row["name"] as? String, !title.isEmpty,
                let release = row["releaseId"] as? String, UUID(uuidString:release) != nil,
                let build = row["buildId"] as? String, UUID(uuidString:build) != nil,
                let raw = row["manifestUrl"] as? String,
                let locator = try? ScanLocator(raw,origin:origin), locator.build == nil, locator.app == app
          else { continue }
          guard seen.insert(target).inserted else { return fail("invalid") }
          let description = String((row["description"] as? String ?? "").prefix(1024))
          let item = Listing(locator:locator,release:release,build:build,target:target,
                             name:String(title.prefix(128)),description:description)
          if let selected {
            if item.target == selected.target {
              guard item.locator.url == selected.locator.url, item.release == selected.release,
                    item.build == selected.build else { return fail("stale_entry") }
              return open(item)
            }
          } else if query.isEmpty || (item.name + " " + description).localizedCaseInsensitiveContains(query) {
            found.append(item)
          }
        }
        do {
          if let id = try BundledRig.cursor(body["nextCursor"], visited, rows.count, owner: true) {
            visited.insert(id)
            return page(id)
          }
        } catch { return fail("invalid") }
        guard !opening else { return fail("unauthorized") }
        let visible: [Row] = found.map { entry in
          let handle = UUID().uuidString
          self.listings[handle] = entry
          return ["id":handle, "target":entry.target, "title":entry.name, "description":entry.description,
                  "remote":true, "private":true, "available":true]
        }
        reply(.success(visible))
      }
    }
    page(nil)
  }
}
