import Foundation
import Security
import CryptoKit
import Darwin
#if os(macOS)
import Cocoa

/// Isolated helper for games, score grants and benchmarks. Ordinary chat
/// opens the bundled llama.cpp function table directly from Rust.
final class MacRig {
    private let helper = Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/PHubRig")
    private let cloudHelper = Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/PHubRigCloud")
    var chatAvailable: Bool {
        guard let url = Bundle.main.privateFrameworksURL?.appendingPathComponent("libPHubLlama.dylib") else { return false }
        return FileManager.default.isReadableFile(atPath: url.path)
    }
    var remoteAvailable: Bool { available || FileManager.default.isExecutableFile(atPath: cloudHelper.path) }
    private var active: RigTurn?
    private(set) var installing = false
    var available: Bool { FileManager.default.isExecutableFile(atPath: helper.path) }
    var selectedWeight: () -> HostWeight? = { HostWeight.selected(nil) }
    private var model: URL? { selectedWeight()?.file }
    var supportsVision: Bool {
        chatAvailable && Bundle.main.url(forResource: "rig-vision-v1", withExtension: nil) != nil
    }
    var visionReady: Bool { supportsVision && model != nil && selectedWeight()?.vision?.file != nil }
    var localReady: Bool { available && model != nil }

    func install(_ weight: HostWeight = .model, completion: @escaping (Result<Bool,BusinessError>) -> Void) {
        guard chatAvailable || available, !weight.title.isEmpty || supportsVision else { return completion(.failure(BusinessError("unavailable"))) }
        guard !installing, active == nil else { return completion(.failure(BusinessError("busy"))) }
        let panel = NSOpenPanel()
        panel.message = "选择 " + weight.name + ".gguf"
        panel.allowedFileTypes = ["gguf"]
        panel.allowsMultipleSelection = false
        installing = true
        panel.begin { result in
            guard result == .OK, let source = panel.url else {
                self.installing = false
                return completion(.failure(BusinessError("cancelled")))
            }
            DispatchQueue.global(qos: .userInitiated).async {
                let reply = weight.install(source)
                DispatchQueue.main.async {
                    self.installing = false
                    completion(reply)
                }
            }
        }
    }

    func cancel() { active?.finish(.failure(BusinessError("cancelled"))) }

    func send(prompt: String, context: [[String:String]], role: String, persona: String,
              token: String?, origin: URL?, cloudModel: String? = nil, custom: HostCustomModel? = nil,
              scoreRead: ((@escaping ([String:Int]?) -> Void) -> Void)? = nil,
              delta: @escaping (String) -> Void,
              completion: @escaping (Result<String,BusinessError>) -> Void) {
        guard active == nil, !installing else { return completion(.failure(BusinessError("busy"))) }
        guard available else { return completion(.failure(BusinessError("unavailable"))) }
        guard scoreRead != nil, ReviewedCounter.all.contains(where: { $0.command == prompt }),
              context.isEmpty, custom == nil, token == nil, origin == nil, cloudModel == nil else {
            return completion(.failure(BusinessError("unauthorized")))
        }
        guard let file = model else { return completion(.failure(BusinessError("model_missing"))) }
        let request: [String:Any] = ["prompt":prompt,"context":[],"file":file.path,"mode":"score"]
        let turn = RigTurn()
        turn.scoreRead = scoreRead
        active = turn
        turn.onFinish = { [weak self, weak turn] result in
            guard let turn = turn, self?.active === turn else { return }
            self?.active = nil
            completion(result)
        }
        turn.run(helper: helper, request: request)
    }
}

private func writeRigFrame(_ data: Data, to destination: FileHandle) -> Bool {
    return data.withUnsafeBytes { (raw: UnsafeRawBufferPointer) -> Bool in
        var offset = 0
        while offset < raw.count {
            let n = Darwin.write(destination.fileDescriptor, raw.baseAddress! + offset, raw.count-offset)
            if n < 0 && errno == EINTR { continue }
            if n <= 0 { return false }
            offset += n
        }
        return true
    }
}

private final class RigTurn {
    var onFinish: ((Result<String,BusinessError>) -> Void)?
    // A capability confined to this turn. Only the Rust tool event can
    // consume it, and no model token or history accompanies the request.
    var scoreRead: ((@escaping ([String:Int]?) -> Void) -> Void)?
    private var scoreAnswer: String?
    private let child = Process()
    private let input = Pipe()
    private let output = Pipe()
    private var completed = false
    private let writer = DispatchQueue(label:"phub.rig.input")

    func run(helper: URL, request: [String:Any]) {
        child.executableURL = helper
        child.environment = [:]
        child.standardInput = input
        child.standardOutput = output
        child.standardError = FileHandle.nullDevice
        let destination = input.fileHandleForWriting
        _ = fcntl(destination.fileDescriptor, F_SETNOSIGPIPE, 1)
        do { try child.run() } catch { return finish(.failure(BusinessError("unavailable"))) }
        write(request)
        DispatchQueue.main.asyncAfter(deadline:.now()+120) { [weak self] in self?.finish(.failure(BusinessError("failed"))) }
        let source = output.fileHandleForReading
        DispatchQueue.global(qos:.userInitiated).async { [weak self] in
            var buffer = Data()
            while true {
                let data = source.availableData
                if data.isEmpty { break }
                buffer.append(data)
                if buffer.count > 1024*1024 { break }
                while let index = buffer.firstIndex(of:10) {
                    let line = buffer[..<index]
                    buffer.removeSubrange(...index)
                    guard let event = try? JSONSerialization.jsonObject(with:line) as? [String:Any] else {
                        DispatchQueue.main.async { [weak self] in self?.finish(.failure(BusinessError("failed"))) }
                        return
                    }
                    DispatchQueue.main.async { [weak self] in self?.receive(event) }
                }
            }
            DispatchQueue.main.async { [weak self] in self?.finish(.failure(BusinessError("failed"))) }
        }
    }

    private func write(_ object: [String:Any]) {
        let destination = input.fileHandleForWriting
        writer.async { [weak self] in
            guard var data = try? JSONSerialization.data(withJSONObject:object, options: .withoutEscapingSlashes) else { return }
            data.append(10)
            let ok = writeRigFrame(data, to: destination)
            if !ok { DispatchQueue.main.async { [weak self] in self?.finish(.failure(BusinessError("failed"))) } }
        }
    }

    private func receive(_ event: [String:Any]) {
        guard !completed else { return }
        switch event["op"] as? String {
        case "tool":
            guard event.count == 3, event["name"] as? String == "score_get",
                  let args = event["args"] as? [String:Any], args.isEmpty, let read = scoreRead else {
                return finish(.failure(BusinessError("unauthorized")))
            }
            scoreRead = nil
            read { [weak self] receipt in
                DispatchQueue.main.async { [weak self] in
                    guard let self = self, !self.completed, self.scoreAnswer == nil else { return }
                    guard let receipt = receipt, receipt.count == 2,
                          let value = receipt["score"], (0...999).contains(value),
                          let revision = receipt["revision"], (0...Int(Int32.max)).contains(revision) else {
                        return self.finish(.failure(BusinessError("unauthorized")))
                    }
                    self.scoreAnswer = String(value)
                    self.write(receipt)
                }
            }
        case "done":
            guard let reply = event["text"] as? String,
                  reply == scoreAnswer,
                  !reply.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty else {
                return finish(.failure(BusinessError("failed")))
            }
            finish(.success(reply))
        default:
            finish(.failure(BusinessError("failed")))
        }
    }

    func finish(_ result: Result<String,BusinessError>) {
        guard !completed else { return }
        completed = true
        scoreRead = nil
        scoreAnswer = nil
        if child.isRunning { child.terminate() }
        let destination = input.fileHandleForWriting
        writer.async { destination.closeFile() }
        onFinish?(result)
        onFinish = nil
    }
}

#endif

// The signed Rig library owns the wire format for both remote game routes.
// The endpoint, bearer credential and URLSession never cross this boundary.
extension BundledRig {
    private static let provider: Step? = {
        guard let library, let symbol = dlsym(library, "phub_provider") else { return nil }
        return unsafeBitCast(symbol, to: Step.self)
    }()

    fileprivate static func exchange(_ value: [String:Any]) throws -> [String:Any] {
        guard let provider else { throw BusinessError("unavailable") }
        let data = try JSONSerialization.data(withJSONObject: value, options: .withoutEscapingSlashes)
        var output = Data(count: 4 * 1024 * 1024)
        let size = data.withUnsafeBytes { (input: UnsafeRawBufferPointer) in
            output.withUnsafeMutableBytes { (result: UnsafeMutableRawBufferPointer) in
                provider(input.bindMemory(to: UInt8.self).baseAddress, input.count,
                         result.bindMemory(to: UInt8.self).baseAddress, result.count)
            }
        }
        guard size > 0, size <= output.count,
              let result = try? JSONSerialization.jsonObject(with: output.prefix(size)) as? [String:Any]
        else { throw BusinessError("model") }
        if let error = result["error"] as? String { throw BusinessError(error) }
        return result
    }

    static func gameBody(route: String, model: String, persona: String, prompt: String) throws -> Data {
        let result = try exchange(["op":"request", "route":route, "model":model,
                                   "system":persona, "input":prompt, "stream":true])
        guard let body = result["body"] as? [String:Any] else { throw BusinessError("model") }
        return try JSONSerialization.data(withJSONObject: body, options: .withoutEscapingSlashes)
    }

    static func gameReply(status: Int, data: Data) throws -> String {
        guard let body = String(data: data, encoding: .utf8) else { throw BusinessError("model") }
        let result = try exchange(["op":"response", "status":status, "body":body])
        guard let text = result["text"] as? String, (1...65536).contains(text.utf8.count)
        else { throw BusinessError("model") }
        return text
    }
}

/// The Rust game turn already owns the prompt, admission and cancellation.
/// Supply just one complete model response. Credentials stay in the host.
final class CompanionProvider {
    private var network: URLSession?
    private var cancelled = false

    static func start(_ request: CompanionChannel.Request, auth: MacAccount?, owner: String,
                      selected: String?, current: @escaping () -> Bool,
                      reply: @escaping (String?) -> Void) -> (() -> Void)? {
        guard current() else { return nil }
        let provider = CompanionProvider()
        provider.startRequest(request, auth:auth, owner:owner, selected:selected,
                              current:current, reply:reply, previous:nil)
        return { provider.cancel() }
    }

    // The main queue owns the session. Rust decides whether a new credential
    // may be requested, and checks its destination before URLSession sees it.
    private func startRequest(_ request: CompanionChannel.Request, auth: MacAccount?, owner: String,
                              selected: String?, current: @escaping () -> Bool,
                              reply: @escaping (String?) -> Void, previous: [String:Any]?) {
        guard !cancelled, current(),
              let plan = try? BundledRig.host("modelAccess", [
                "role":request.role, "engine":request.engine, "requested":request.engine,
                "model":selected ?? "", "signedIn":auth?.session != nil && auth?.configured == true,
                "refresh":previous != nil
              ]), let route = plan["source"] as? String else { return reply(nil) }
        func send(_ url: URLRequest, model: String) {
            guard !cancelled, current(), let address = url.url?.absoluteString else { return reply(nil) }
            var input: [String:Any] = ["op":"attempt","route":route,"model":model,"url":address]
            input["previous"] = previous
            guard let target = try? BundledRig.exchange(input) else { return reply(nil) }
            let delegate = RigCloud { [weak self] status, text in
                guard let self, !self.cancelled else { return }
                self.network?.finishTasksAndInvalidate()
                self.network = nil
                guard current(), let step = try? BundledRig.exchange([
                    "op":"received", "target":target, "status":status
                ]) else { return reply(nil) }
                if step["refresh"] as? Bool == true {
                    self.startRequest(request, auth:auth, owner:owner, selected:selected,
                                      current:current, reply:reply, previous:target)
                } else {
                    reply(text)
                }
            }
            let session = delegate.session()
            network = session
            session.dataTask(with: url).resume()
        }
        if route == "custom", let endpoint = HostCustomModel.read(owner),
           let url = try? endpoint.request(persona:request.persona, prompt:request.prompt) {
            send(url, model:endpoint.model)
        } else if route == "cloud", let auth {
            if plan["refresh"] as? Bool == true { auth.invalidateModelCredentials() }
            auth.chatAccess(model:plan["model"] as? String) { result in
                guard !self.cancelled, current(), let access = try? result.get(),
                      let url = try? RigCloud.request(origin:access.base, token:access.key, model:access.model,
                          role:request.role, persona:request.persona, prompt:request.prompt) else { return reply(nil) }
                send(url, model:access.model)
            }
        } else { reply(nil) }
    }

    private func cancel() {
        cancelled = true
        network?.invalidateAndCancel()
        network = nil
    }
}

/// An interrupted HTTP response must never be committed as a complete turn.
final class RigCloud: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    static func request(origin: URL?, token: String, model: String?, role: String, persona: String,
                        prompt: String) throws -> URLRequest {
        guard let origin, origin.scheme == "https", origin.host != nil, origin.user == nil,
              origin.password == nil, origin.query == nil, origin.fragment == nil,
              !token.isEmpty, !role.isEmpty, !role.hasPrefix("local:") else { throw BusinessError("unauthorized") }
        guard (1...2000).contains(prompt.unicodeScalars.count), !ReviewedCounter.isPrivate(prompt),
              persona.unicodeScalars.count <= 16200 else {
            throw BusinessError("invalid")
        }
        guard let model else { throw BusinessError("unavailable") }
        let base = origin.lastPathComponent == "v1" ? origin : origin.appendingPathComponent("v1")
        return try HostCustomModel(address: base.absoluteString, model: model, secret: token)
            .request(persona: persona, prompt: prompt, route: "cloud")
    }

    func session() -> URLSession {
        let config = HostProxy.configuration()
        config.httpShouldSetCookies = false
        config.urlCache = nil
        config.urlCredentialStorage = nil
        config.timeoutIntervalForResource = 90
        return URLSession(configuration:config, delegate:self, delegateQueue:nil)
    }

    // URLSession serializes these callbacks. Keep the complete bounded
    // body until transport success so an interrupted SSE cannot be committed.
    private var buffer = Data()
    private var status = 0
    private var exceeded = false
    private let reply: (Int, String?) -> Void
    init(reply: @escaping (Int, String?) -> Void) { self.reply = reply }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        status = (response as? HTTPURLResponse)?.statusCode ?? 0
        completionHandler(status == 200 ? .allow : .cancel)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard !exceeded else { return }
        guard data.count <= 1_048_576 - buffer.count else {
            exceeded = true
            return dataTask.cancel()
        }
        buffer.append(data)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        // Declining an HTTP error in didReceive also produces a cancellation.
        let complete = status != 0 && !exceeded && (error == nil || status != 200)
        let text = complete ? try? BundledRig.gameReply(status: status, data: buffer) : nil
        DispatchQueue.main.async { [reply,status] in reply(status, text) }
    }
}

/// Settings never expose the secret. Only scoped modelAccess can retrieve it.
struct HostCustomModel: Codable {
    let address: String
    let model: String
    private let secret: String

    init(address: String, model: String, secret: String) throws {
        var base = address
        while base.last == "/" { base.removeLast() }
        guard base.utf8.count <= 2048, !base.unicodeScalars.contains(where: CharacterSet.whitespacesAndNewlines.union(.controlCharacters).contains), !base.contains("\\"),
              let parts = URLComponents(string: base), parts.scheme?.lowercased() == "https",
              let host = parts.host, !host.isEmpty, parts.user == nil, parts.password == nil,
              parts.query == nil, parts.fragment == nil, let url = parts.url,
              (1...65535).contains(parts.port ?? 443),
              (1...512).contains(model.utf8.count), !model.unicodeScalars.contains(where: CharacterSet.controlCharacters.contains),
              (1...8192).contains(secret.utf8.count), secret.utf8.allSatisfy({ (33...126).contains($0) })
        else { throw BusinessError("invalid") }
        self.address = (parts.percentEncodedPath.hasSuffix("/chat/completions")
            ? url : url.appendingPathComponent("chat/completions")).absoluteString
        guard self.address.utf8.count <= 2048 else { throw BusinessError("invalid") }
        self.model = model
        self.secret = secret
    }

    // Return credentials only to the scoped Flutter host, never to a game
    // channel, a role card, settings, or a persisted conversation.
    static func modelAccess(_ plan: [String:Any], owner: String, auth: MacAccount?, available: Bool,
                            done: @escaping (Result<[String:String],BusinessError>) -> Void) throws {
        guard available else { throw BusinessError("unavailable") }
        if plan["source"] as? String == "custom" {
            guard let endpoint = read(owner) else { throw BusinessError("unavailable") }
            return done(.success(endpoint.access))
        }
        guard plan["source"] as? String == "cloud", let auth,
              let model = plan["model"] as? String else { throw BusinessError("unauthorized") }
        if plan["refresh"] as? Bool == true { auth.invalidateModelCredentials() }
        auth.chatAccess(model: model.isEmpty ? nil : model) { result in
            done(result.flatMap { access in
                let base = access.base.lastPathComponent == "v1" ? access.base : access.base.appendingPathComponent("v1")
                guard let endpoint = try? Self(address: base.absoluteString, model: access.model, secret: access.key)
                    else { return .failure(BusinessError("invalid")) }
                return .success(endpoint.access)
            })
        }
    }

    private var access: [String:String] { ["url":address, "key":secret, "model":model] }

    private static func query(_ owner: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: (Bundle.main.bundleIdentifier ?? "phub") + ".host.custom",
         kSecAttrAccount as String: owner]
    }

    static func read(_ owner: String) -> Self? {
        var match = query(owner)
        match[kSecReturnData as String] = true
        var value: CFTypeRef?
        guard SecItemCopyMatching(match as CFDictionary, &value) == errSecSuccess,
              let data = value as? Data, let saved = try? JSONDecoder().decode(Self.self, from: data)
        else { return nil }
        return try? Self(address: saved.address, model: saved.model, secret: saved.secret)
    }

    static func settings(_ args: [String: Any], owner: String, engine: String,
                         select: (String) throws -> Void) throws -> [String: Any] {
        var current = read(owner)
        var selected = engine
        let target = query(owner)
        switch args["action"] as? String {
        case "read": break
        case "save":
            func field(_ name: String) -> String {
                (args[name] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            }
            let address = field("address")
            var key = field("secret")
            if key.isEmpty, current?.address == address { key = current?.secret ?? "" }
            let next = try Self(address: address, model: field("model"), secret: key)
            var values: [String: Any] = [kSecValueData as String: try JSONEncoder().encode(next)]
            var status = SecItemUpdate(target as CFDictionary, values as CFDictionary)
            if status == errSecItemNotFound {
                values.merge(target) { _, new in new }
                values[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
                status = SecItemAdd(values as CFDictionary, nil)
            }
            guard status == errSecSuccess else { throw BusinessError("failed") }
            current = next
            selected = "custom"
            try select(selected)
        case "clear":
            let status = SecItemDelete(target as CFDictionary)
            guard status == errSecSuccess || status == errSecItemNotFound else { throw BusinessError("failed") }
            current = nil
            if selected == "custom" { selected = "local"; try select(selected) }
        default: throw BusinessError("invalid")
        }
        guard let current else { return ["enabled": false] }
        return ["address": current.address, "model": current.model, "enabled": selected == "custom"]
    }

    var videoDestination: String { address + " · " + model }
    func videoRequest(_ body: [String: Any]) throws -> URLRequest {
        guard let url = URL(string: address) else { throw BusinessError("invalid") }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.timeoutInterval = 100
        request.setValue("Bearer " + secret, forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        var payload = body
        payload["model"] = model
        request.httpBody = try JSONSerialization.data(withJSONObject: payload)
        return request
    }

    func request(persona: String, prompt: String, route: String = "custom") throws -> URLRequest {
        guard let url = URL(string: address), !ReviewedCounter.isPrivate(prompt) else { throw BusinessError("invalid") }
        var api = URLRequest(url: url)
        api.httpMethod = "POST"
        api.timeoutInterval = 90
        api.setValue("Bearer " + secret, forHTTPHeaderField:"Authorization")
        api.setValue("application/json", forHTTPHeaderField:"Content-Type")
        api.setValue("text/event-stream", forHTTPHeaderField:"Accept")
        api.httpBody = try BundledRig.gameBody(route: route, model: model, persona: persona, prompt: prompt)
        return api
    }
}

extension HostWeight {
    // File contents are checked off the UI thread. Only a catalog entry can
    // select a file, and a changed inode or ctime invalidates the cached hash.
    private static let verification = DispatchQueue(label: "phub.weights.verify", qos: .userInitiated)
    private static var verified = [String:String]()

    func verify(_ file: URL, cancelled: () -> Bool) -> Bool {
        guard let stream = InputStream(url: file) else { return false }
        stream.open()
        defer { stream.close() }
        var hash = SHA256(), bytes = 0
        var block = [UInt8](repeating: 0, count: 1024 * 1024)
        while !cancelled() {
            let n = stream.read(&block, maxLength: 1024 * 1024)
            guard n >= 0 else { return false }
            if n == 0 { break }
            bytes += n
            guard bytes <= size else { return false }
            hash.update(data: Data(block.prefix(n)))
        }
        return !cancelled() && bytes == size && hash.finalize().map { String(format: "%02x", $0) }.joined() == digest
    }

    private static func signature(_ file: URL, weight: HostWeight) -> String? {
        var info = stat()
        guard file.isFileURL, file.path.hasPrefix("/"), lstat(file.path, &info) == 0,
              info.st_mode & S_IFMT == S_IFREG, info.st_size == weight.size else { return nil }
        return "\(weight.digest):\(info.st_dev):\(info.st_ino):\(info.st_ctimespec.tv_sec):\(info.st_ctimespec.tv_nsec)"
    }

    private func verifiedPath() -> String? {
        dispatchPrecondition(condition: .onQueue(Self.verification))
        guard let file, let before = Self.signature(file, weight: self) else { return nil }
        if Self.verified[file.path] != before {
            guard verify(file, cancelled: { false }), Self.signature(file, weight: self) == before else { return nil }
            Self.verified[file.path] = before
        }
        return file.path
    }

    var profile: String {
        if id == "miniCPM" { return "mini" }
        return name.hasPrefix("phub-qwen35-08b-v") ? "companion" : "qwen"
    }

    func modelAccess(image: Bool, done: @escaping (Result<[String:String], BusinessError>) -> Void) {
        let projector = image ? vision : nil
        Self.verification.async {
            let result: Result<[String:String],BusinessError>
            if let path = verifiedPath() {
                if !image {
                    result = .success(["path":path, "profile":profile])
                } else if let projection = projector?.verifiedPath() {
                    result = .success(["path":path, "profile":profile, "projector":projection])
                } else {
                    result = .failure(BusinessError("vision_missing"))
                }
            } else {
                result = .failure(BusinessError("model_missing"))
            }
            DispatchQueue.main.async { done(result) }
        }
    }
}

// Owned by one Runner. All state changes except Ticket cancellation occur on
// the main queue. The prompt and generated tokens never enter chat storage.
final class ModelBenchmark {
    private final class Ticket: @unchecked Sendable {
        private let lock = NSLock()
        private var stopped = false
        #if os(macOS)
        private var child: Process?
        #endif
        var cancelled: Bool {
            lock.lock()
            defer { lock.unlock() }
            return stopped
        }
        func cancel() {
            lock.lock()
            defer { lock.unlock() }
            stopped = true
            #if os(macOS)
            if let child, child.isRunning { child.terminate() }
            #endif
        }

        func run(_ file: URL, weight: HostWeight) throws -> [String: NSNumber]? {
            guard weight.verify(file, cancelled: { self.cancelled }) else { return nil }
            #if os(macOS)
            let process = Process(), input = Pipe(), output = Pipe()
            process.executableURL = Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/PHubRig")
            process.environment = [:]
            process.standardInput = input
            process.standardOutput = output
            process.standardError = FileHandle.nullDevice
            let writer = input.fileHandleForWriting
            _ = fcntl(writer.fileDescriptor, F_SETNOSIGPIPE, 1)
            let request = try JSONSerialization.data(withJSONObject: ["mode":"benchmark","file":file.path])
            try process.run()
            lock.lock()
            child = process
            if stopped && process.isRunning { process.terminate() }
            lock.unlock()
            defer { if process.isRunning { process.terminate() } }
            guard writeRigFrame(request + Data([10]), to: writer) else { return nil }
            writer.closeFile()
            let reply = output.fileHandleForReading.readDataToEndOfFile()
            process.waitUntilExit()
            guard !cancelled, process.terminationStatus == 0, reply.count <= 1024 else { return nil }
            return try JSONSerialization.jsonObject(with: reply) as? [String: NSNumber]
            #else
            return PHBenchmark(file.path) { [self] in cancelled }
            #endif
        }
    }

    private var task: Ticket?
    private var measured: String?
    private var result: [String: NSNumber]?
    private var failed = false
    var busy: Bool { task != nil }
    func cancel() {
        task?.cancel()
        result = nil
        failed = false
    }
    deinit { task?.cancel() }

    func settings(_ args: [String: Any], canStart: Bool, local: inout [String: Any]) throws {
        let action = args["action"] as? String
        if action == "cancel" || action == "download" || action == "delete" || action == "refresh" { cancel() }
        if action == "benchmark" {
            guard !busy, canStart, local["working"] as? Bool != true else { throw BusinessError("busy") }
            guard let weight = HostWeight.find(args["id"] as? String), let file = weight.file else {
                throw BusinessError("invalid")
            }
            measured = weight.id
            let ticket = Ticket()
            task = ticket
            result = nil
            failed = false
            DispatchQueue.main.asyncAfter(deadline: .now() + 120) { [weak self, weak ticket] in
                guard let self, let ticket, self.task === ticket, !ticket.cancelled else { return }
                self.failed = true
                ticket.cancel()
            }
            DispatchQueue.global(qos: .userInitiated).async {
                let value = try? ticket.run(file, weight: weight)
                DispatchQueue.main.async { [weak self] in
                    guard let self, self.task === ticket else { return }
                    self.task = nil
                    if ticket.cancelled { return }
                    if let value, let count = value["count"]?.intValue, (2...64).contains(count),
                       let rate = value["rate"]?.doubleValue, rate.isFinite, rate > 0,
                       let ms = value["firstMs"]?.intValue, ms >= 0 {
                        self.result = value
                    } else { self.failed = true }
                }
            }
        }
        if busy || result != nil { local["workingOn"] = measured }
        if busy {
            local["operation"] = "benchmark"
            local["working"] = true
        }
        if failed { local["benchmarkFailed"] = true }
        if let result { local["speed"] = result }
    }
}
