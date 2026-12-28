import Foundation
import Security
import CryptoKit
import Darwin
#if os(macOS)
import Cocoa

/// A model turn owns its child process, network session and callbacks. Neither
/// credentials nor model locations ever cross the Flutter method channel.
final class MacRig {
    private let helper = Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/PHubRig")
    private var active: RigTurn?
    private(set) var installing = false
    var available: Bool { FileManager.default.isExecutableFile(atPath: helper.path) }
    var selectedWeight: () -> HostWeight? = { HostWeight.selected(nil) }
    private var model: URL? { selectedWeight()?.file }
    var supportsVision: Bool {
        available && Bundle.main.url(forResource: "rig-vision-v1", withExtension: nil) != nil
    }
    var visionReady: Bool { supportsVision && localReady && selectedWeight()?.vision?.file != nil }
    var localReady: Bool { available && model != nil }

    func install(_ weight: HostWeight = .model, completion: @escaping (Result<Bool,BusinessError>) -> Void) {
        guard available, !weight.title.isEmpty || supportsVision else { return completion(.failure(BusinessError("unavailable"))) }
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
              scene: String = "", image: Data? = nil, token: String?, origin: URL?, cloudModel: String? = nil, custom: HostCustomModel? = nil,
              scoreRead: ((@escaping ([String:Int]?) -> Void) -> Void)? = nil,
              delta: @escaping (String) -> Void,
              completion: @escaping (Result<String,BusinessError>) -> Void) {
        guard active == nil, !installing else { return completion(.failure(BusinessError("busy"))) }
        guard available else { return completion(.failure(BusinessError("unavailable"))) }
        guard !prompt.isEmpty, prompt.unicodeScalars.count <= 2000, persona.unicodeScalars.count <= (token == nil ? 16200 : 8000),
              scene.unicodeScalars.count <= 2000 else {
            return completion(.failure(BusinessError("invalid")))
        }
        if scoreRead != nil || ReviewedCounter.isPrivate(prompt) {
            guard scoreRead != nil, ReviewedCounter.all.contains(where: { $0.command == prompt }), context.isEmpty, custom == nil, token == nil, origin == nil else {
                return completion(.failure(BusinessError("unauthorized")))
            }
        }
        var history = [[String:String]]()
        var budget = 24000 - prompt.utf8.count
        for message in context.suffix(18).reversed() {
            guard let content = message["text"], let speaker = message["role"],
                  speaker == "assistant" || speaker == "user", content.utf8.count <= budget else { break }
            history.insert(["role":speaker, "text":content], at:0)
            budget -= content.utf8.count
        }
        if history.first?["role"] == "assistant" { history.removeFirst() }
        var request: [String:Any] = ["prompt":prompt, "context":history, "persona":persona]
        if let image {
            guard custom == nil, token == nil, origin == nil, scoreRead == nil, !ReviewedCounter.isPrivate(prompt),
                  visionReady, let projector = selectedWeight()?.vision?.file,
                  !image.isEmpty, image.count <= 256 * 1024 else {
                return completion(.failure(BusinessError("unavailable")))
            }
            request["projector"] = projector.path
            request["image"] = image.base64EncodedString()
        }
        var cloud: URLRequest?
        if let custom {
            guard token == nil, origin == nil else { return completion(.failure(BusinessError("invalid"))) }
            do { cloud = try custom.request(persona: persona, history: history, prompt: prompt, scene: scene) }
            catch { return completion(.failure(BusinessError("invalid"))) }
        } else if let token = token {
            do {
                cloud = try RigCloud.request(origin: origin, token: token, model: cloudModel, role: role, persona: persona,
                                             history: history, prompt: prompt, scene: scene)
            } catch let error as BusinessError { return completion(.failure(error)) }
            catch { return completion(.failure(BusinessError("invalid"))) }
        } else {
            guard let file = model else { return completion(.failure(BusinessError("model_missing"))) }
            request["file"] = file.path
            if !scene.isEmpty { request["persona"] = persona + "\n当前场景：" + scene }
        }
        if scoreRead != nil {
            request["mode"] = "score"
            request["persona"] = ""
        }
        let turn = RigTurn()
        turn.custom = custom != nil
        turn.scoreRead = scoreRead
        active = turn
        turn.onDelta = { [weak self, weak turn] text in
            if let turn = turn, self?.active === turn { delta(text) }
        }
        turn.onFinish = { [weak self, weak turn] result in
            guard let turn = turn, self?.active === turn else { return }
            self?.active = nil
            completion(result)
        }
        turn.run(helper: helper, request: request, cloud: cloud)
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
    var onDelta: ((String) -> Void)?
    var onFinish: ((Result<String,BusinessError>) -> Void)?
    // A capability confined to this turn. Only the Rust tool event can
    // consume it, and no model token or history accompanies the request.
    var scoreRead: ((@escaping ([String:Int]?) -> Void) -> Void)?
    private var scoreAnswer: String?
    private let child = Process()
    private let input = Pipe()
    private let output = Pipe()
    private var session: URLSession?
    private var text = ""
    var custom = false
    private var completed = false
    private let writer = DispatchQueue(label:"phub.rig.input")

    func run(helper: URL, request: [String:Any], cloud: URLRequest?) {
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
                    DispatchQueue.main.async { [weak self] in self?.receive(event,request:request,cloud:cloud) }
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

    private func receive(_ event: [String:Any], request:[String:Any], cloud: URLRequest?) {
        guard !completed else { return }
        let scoring = request["mode"] as? String == "score"
        switch event["op"] as? String {
        case "tool":
            guard scoring, cloud == nil, event.count == 3, event["name"] as? String == "score_get",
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
        case "model":
            guard !scoring, let cloud = cloud, session == nil, event["prompt"] as? String == request["prompt"] as? String else {
                return finish(.failure(BusinessError("invalid")))
            }
            let delegate = RigCloud(custom: custom) { [weak self] frame in
                guard let self = self, !self.completed else { return }
                switch frame {
                case .success(let dictionary): self.write(dictionary)
                case .failure(let error): self.finish(.failure(error))
                }
            }
            let session = delegate.session()
            self.session = session
            session.dataTask(with:cloud).resume()
        case "delta":
            guard !scoring, let piece = event["text"] as? String, text.utf8.count + piece.utf8.count <= 480000 else {
                return finish(.failure(BusinessError("failed")))
            }
            text += piece
            onDelta?(piece)
        case "done":
            guard let reply = event["text"] as? String,
                  (scoring ? reply == scoreAnswer : reply == text),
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
        session?.invalidateAndCancel()
        session = nil
        if child.isRunning { child.terminate() }
        let destination = input.fileHandleForWriting
        writer.async { destination.closeFile() }
        onFinish?(result)
        onFinish = nil
        onDelta = nil
    }
}

#endif

/// Convert the PHub character chat event format into the Rig helper stream.
/// An interrupted HTTP response must never be committed as a complete turn.
final class RigCloud: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    static func request(origin: URL?, token: String, model: String? = nil, role: String, persona: String,
                        history: [[String: String]], prompt: String, scene: String) throws -> URLRequest {
        guard let origin, origin.scheme == "https", origin.host != nil, origin.user == nil,
              origin.password == nil, origin.query == nil, origin.fragment == nil,
              !token.isEmpty, !role.isEmpty, !role.hasPrefix("local:") else { throw BusinessError("unauthorized") }
        guard (1...2000).contains(prompt.unicodeScalars.count), !ReviewedCounter.isPrivate(prompt),
              persona.unicodeScalars.count <= 2000, scene.unicodeScalars.count <= 2000 else {
            throw BusinessError("invalid")
        }
        let messages = Self.messages(history, prompt)
        var api = URLRequest(url: origin.appendingPathComponent("api/host/characters/chat"))
        api.httpMethod = "POST"
        api.timeoutInterval = 60
        api.setValue("Bearer " + token, forHTTPHeaderField:"Authorization")
        api.setValue("application/json", forHTTPHeaderField:"Content-Type")
        api.setValue("text/event-stream", forHTTPHeaderField:"Accept")
        var body: [String: Any] = ["characterId":role, "messages":messages]
        if !persona.isEmpty { body["systemPrompt"] = persona }
        if !scene.isEmpty { body["scenario"] = scene }
        body["model"] = model
        api.httpBody = try JSONSerialization.data(withJSONObject: body)
        return api
    }

    static func messages(_ history: [[String: String]], _ prompt: String) -> [[String: String]] {
        var messages = [[String: String]]()
        var budget = 24000 - prompt.utf8.count
        for message in history.suffix(18).reversed() {
            guard let content = message["text"], let speaker = message["role"],
                  speaker == "assistant" || speaker == "user", content.utf8.count <= budget else { break }
            messages.insert(["role":speaker, "content":content], at:0)
            budget -= content.utf8.count
        }
        if messages.first?["role"] == "assistant" { messages.removeFirst() }
        messages.append(["role":"user", "content":prompt])
        return messages
    }

    func session() -> URLSession {
        let config = HostProxy.configuration()
        config.httpShouldSetCookies = false
        config.urlCache = nil
        config.urlCredentialStorage = nil
        config.timeoutIntervalForResource = 90
        return URLSession(configuration:config, delegate:self, delegateQueue:.main)
    }

    private var buffer = Data()
    private var bodyBytes = 0
    private var sse = false
    private var event = ""
    private var payload = [String]()
    private var ended = false
    private let emit: (Result<[String:Any], BusinessError>) -> Void
    private let custom: Bool
    init(custom: Bool = false, emit:@escaping (Result<[String:Any],BusinessError>)->Void) { self.custom = custom; self.emit = emit }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard let http = response as? HTTPURLResponse, http.statusCode == 200 else {
            completionHandler(.cancel)
            let unauthorized = (response as? HTTPURLResponse)?.statusCode == 401
            return fail(unauthorized && !custom ? "unauthorized" : "failed")
        }
        sse = response.mimeType == "text/event-stream"
        completionHandler(.allow)
    }

    private func fail(_ code: String = "failed") {
        guard !ended else { return }
        ended = true
        emit(.failure(BusinessError(code)))
    }

    private func dispatch() {
        defer { event = ""; payload.removeAll() }
        if custom {
            guard event != "error" else { return fail() }
            guard !payload.isEmpty else { return }
            let raw = payload.joined(separator:"\n").trimmingCharacters(in:.whitespacesAndNewlines)
            if raw == "[DONE]" {
                ended = true
                return emit(.success(["end":true]))
            }
            guard let row = try? JSONSerialization.jsonObject(with:Data(raw.utf8)) as? [String:Any],
                  row["error"] == nil, let choices = row["choices"] as? [[String:Any]] else { return fail() }
            guard !choices.isEmpty else { return }
            guard let delta = choices.first?["delta"] as? [String:Any] else { return fail() }
            guard let content = delta["content"], !(content is NSNull) else { return }
            guard let piece = content as? String else { return fail() }
            if !piece.isEmpty { emit(.success(["text":piece])) }
            return
        }
        switch event {
        case "delta":
            let data = Data(payload.joined(separator:"\n").utf8)
            guard let row = try? JSONSerialization.jsonObject(with:data) as? [String:Any],
                  let delta = row["text"] as? String else { return fail() }
            if !delta.isEmpty { emit(.success(["text":delta])) }
        case "done":
            ended = true
            emit(.success(["end":true]))
        case "error": fail()
        default: break
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard !ended else { return }
        bodyBytes += data.count
        if bodyBytes > 1_048_576 { return fail() }
        buffer.append(data)
        guard sse else { return }
        while !ended, let index = buffer.firstIndex(of:10) {
            guard var line = String(data:buffer[..<index],encoding:.utf8) else { return fail() }
            buffer.removeSubrange(...index)
            if line.hasSuffix("\r") { line.removeLast() }
            if line.isEmpty { dispatch() }
            else if line.hasPrefix("event:") { event = line.dropFirst(6).trimmingCharacters(in:.whitespaces) }
            else if line.hasPrefix("data:") { payload.append(String(line.dropFirst(5))) }
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard !ended else { return }
        guard error == nil else { return fail("offline") }
        if sse {
            if let task = task as? URLSessionDataTask { urlSession(session, dataTask:task, didReceive:Data([10,10])) }
            if !ended { fail() }
        } else {
            guard let row = try? JSONSerialization.jsonObject(with:buffer) as? [String:Any], row["error"] == nil else { return fail() }
            let message = (row["choices"] as? [[String:Any]])?.first?["message"] as? [String:Any]
            guard let reply = (custom ? message?["content"] : row["reply"]) as? String, !reply.isEmpty else { return fail() }
            emit(.success(["text":reply]))
            ended = true
            emit(.success(["end":true]))
        }
    }
}

/// Only the normalized endpoint and model name cross back into Flutter.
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

    func request(persona: String, history: [[String: String]], prompt: String, scene: String) throws -> URLRequest {
        guard let url = URL(string: address), !ReviewedCounter.isPrivate(prompt) else { throw BusinessError("invalid") }
        var messages = [[String: String]]()
        if !persona.isEmpty { messages.append(["role":"system", "content":persona]) }
        if !scene.isEmpty { messages.append(["role":"system", "content":"本轮场景：" + scene]) }
        messages += RigCloud.messages(history, prompt)
        var api = URLRequest(url: url)
        api.httpMethod = "POST"
        api.timeoutInterval = 90
        api.setValue("Bearer " + secret, forHTTPHeaderField:"Authorization")
        api.setValue("application/json", forHTTPHeaderField:"Content-Type")
        api.setValue("text/event-stream", forHTTPHeaderField:"Accept")
        api.httpBody = try JSONSerialization.data(withJSONObject: ["model": model, "stream": true, "messages": messages])
        return api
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
            guard let stream = InputStream(url: file) else { return nil }
            stream.open()
            defer { stream.close() }
            var hash = SHA256()
            var bytes = 0
            let size = 1024 * 1024
            var block = [UInt8](repeating: 0, count: size)
            while !cancelled {
                let n = stream.read(&block, maxLength: size)
                guard n >= 0 else { return nil }
                if n == 0 { break }
                bytes += n
                guard bytes <= weight.size else { return nil }
                hash.update(data: Data(block.prefix(n)))
            }
            guard !cancelled, bytes == weight.size,
                  hash.finalize().map({String(format: "%02x", $0)}).joined() == weight.digest
            else { return nil }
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
