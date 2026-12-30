import Cocoa
import CryptoKit
import FlutterMacOS

private final class ChatTurn {
  let request: String
  let scope: String
  let role: String
  let thread: String?
  let reply: FlutterResult
  var search: RigSearch?
  var scoreRead: MacScoreRead?

  init(_ request: String, scope: String, role: String, thread: String?, reply: @escaping FlutterResult) {
    self.request = request
    self.scope = scope
    self.role = role
    self.thread = thread
    self.reply = reply
  }
}

// Keep identity and input validation here, before entering any native service.
// All mutations and channel replies are serialized on the engine's main thread.
final class MacBusiness {
  private weak var window: NSWindow?
  private let channel: FlutterMethodChannel
  private let tasks: FlutterMethodChannel
  private let runtime = AppDelegate.runtimes
  private let auth = MacAccount()
  private let rig = MacRig()
  private let rigAgent: RigAgentChannel
  private let benchmark = ModelBenchmark()
  private var live: MacCoachChannel?
  private let scanner = HostScanner()
  private let ownerMarket = OwnerMarket()
  private var ownerTargets: [String] {
    [ReviewedApp.Role.standard, .companion, .table].flatMap { market.included($0) }
      .filter { !$0.marketId.isEmpty }.map(\.rawValue)
  }
  private let market = MacMarket()
  private let videos = AppleVideos()
  private var devices: MacDevices?
  private var services: MacServiceSession?
  private var replays: MacReplays?
  private var installations: [MacServiceInstallation] {
    ReviewedCounter.all.map { MacServiceInstallation(owner: account, counter: $0) }
  }
  private let speech = ChatVoice()
  private var foreground: Bool {
    NSApp.isActive && !NSApp.isHidden && window?.isVisible == true && window?.isMiniaturized == false
  }
  #if DEBUG
  private var localDemo: Process?
  private var demoHelper: URL? {
    let contents = Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/PHub Lynx.app/Contents")
    let executable = contents.appendingPathComponent("MacOS/PHubLynx")
    guard FileManager.default.fileExists(atPath: contents.appendingPathComponent("Resources/service-demo.enabled").path),
          FileManager.default.isExecutableFile(atPath: executable.path) else { return nil }
    return executable
  }
  #endif
  private var importedProcesses: [UUID: Process] = [:]
  private func stopImports() {
    for process in importedProcesses.values where process.isRunning { process.terminate() }
    importedProcesses.removeAll()
  }
  private var scope = UUID().uuidString
  private var active: ChatTurn?
  private var recent = Set<String>()
  private lazy var store = MacConversations(account: account)

  private var account: String {
    guard let id = auth.session?.id else { return "guest" }
    return MacConversations.hash((auth.release?.absoluteString ?? "") + "|" + id)
  }
  private var cloud: Bool { auth.configured && auth.session != nil && rig.remoteAvailable }
  private var engine: String {
    store.preferences.engine ?? "local"
  }

  init(window: NSWindow, messenger: FlutterBinaryMessenger) {
    self.window = window
    speech.stopOn([NSApplication.willResignActiveNotification, NSApplication.willHideNotification,
                   NSApplication.willTerminateNotification])
    speech.stopOn([NSWindow.willCloseNotification, NSWindow.willMiniaturizeNotification], object: window)
    speech.stopOn([NSWorkspace.willSleepNotification, NSWorkspace.screensDidSleepNotification,
                   NSWorkspace.sessionDidResignActiveNotification], center: NSWorkspace.shared.notificationCenter)
    channel = FlutterMethodChannel(name: "phub/business/v1", binaryMessenger: messenger)
    tasks = FlutterMethodChannel(name: "phub/macos-runtime/v1", binaryMessenger: messenger)
    let accountClient = auth
    rigAgent = RigAgentChannel(messenger,auth) { [weak accountClient] in
      guard let accountClient else { return nil }
      let key = accountClient.session.map { MacConversations.hash((accountClient.release?.absoluteString ?? "") + "|" + $0.id) } ?? "guest"
      return MacConversations.hash(key)
    }
    runtime.onRig = { [weak self] raw, app, instance, reply in
      self?.rigAgent.request(raw,app:app,instance:instance,reply:reply)
    }
    runtime.onRigClose = { [weak self] instance in self?.rigAgent.close(instance) }
    live = MacCoachChannel(account: auth, identity: { [weak self] in self?.scope }) { [weak self] pid, frame in
      self?.runtime.sendCoach(pid: pid, payload: frame)
    }
    runtime.onCoach = { [weak self] pid, frame in self?.live?.request(pid: pid, payload: frame) }
    runtime.onCoachExit = { [weak self] pid in self?.live?.detach(pid: pid) }
    live?.gameBackground = { [weak self] in
      guard let self, let pid = self.live?.activePID else { return nil }
      return self.runtime.coachBackground(pid:pid)
    }
    runtime.companionEngine = { [weak self] in self?.engine }
    runtime.startCompanion = { [weak self] request, reply in
      guard let self, request.engine == self.engine else { return nil }
      let model = MacRig()
      let identity = self.scope
      let selected = self.store.preferences.cloudModel
      func start(_ model: MacRig, _ access: MacAccount.ChatAccess?, _ custom: HostCustomModel?) {
        guard self.scope == identity, self.engine == request.engine else { return reply(nil) }
        model.send(prompt: request.prompt, context: [], role: request.role, persona: request.persona,
                   token: access?.key, origin: access?.base, cloudModel: access?.model, custom: custom,
                   delta: { _ in }) { result in
          reply(self.scope == identity && self.engine == request.engine ? try? result.get() : nil)
        }
      }
      if request.engine == "cloud", self.cloud {
        self.auth.chatAccess(model: selected) { [weak model] result in
          guard let model, self.scope == identity, self.store.preferences.cloudModel == selected,
                let access = try? result.get() else { return reply(nil) }
          start(model, access, nil)
        }
      } else if request.engine == "custom", let endpoint = HostCustomModel.read(self.account) {
        start(model, nil, endpoint)
      } else { return nil }
      return { model.cancel() }
    }
    runtime.gameBackground = RigSearch.game
    runtime.gameWeight = { [weak self] in self?.rig.selectedWeight()?.id }
    rig.selectedWeight = { [weak self] in HostWeight.selected(self?.store.preferences.localModel) }
    runtime.onVisit = { owner, id, instance, frame in
      HostVisits(owner: owner).record(id, instance: instance, frame: frame)
    }
    runtime.onProgress = { owner, id, instance, frame in
      HostVisits(owner: owner).update(id, instance: instance, frame: frame)
    }
    runtime.onState = { [weak self] state in
      guard let self = self else { return }
      var event = state
      event["scope"] = self.scope
      self.tasks.invokeMethod("state", arguments: event)
    }
    tasks.setMethodCallHandler { [weak self] call, reply in
      guard let self = self else { return reply(FlutterMethodNotImplemented) }
      self.task(call, reply: reply)
    }
    auth.changed = { [weak self] in self?.changeAccount() }
    channel.setMethodCallHandler { [weak self] call, reply in
      guard let self = self else { return reply(FlutterMethodNotImplemented) }
      do { try self.handle(call, reply: reply) }
      catch let failure as BusinessError { reply(self.error(failure.code)) }
      catch let failure as GuestInputError { reply(self.error(failure.rawValue)) }
      catch let failure as ChatVoiceError { reply(self.error(failure.rawValue)) }
      catch is MacConversations.InvalidThread { reply(self.error("invalid")) }
      catch { reply(self.error("failed")) }
    }
  }

  deinit {
    stopImports()
    scanner.stop()
    #if DEBUG
    if localDemo?.isRunning == true { localDemo?.terminate() }
    localDemo = nil
    #endif
    videos.close()
    live?.stop()
    replays?.revoke()
    replays = nil
    services?.close()
    services = nil
    devices?.close()
    tasks.setMethodCallHandler(nil)
    channel.setMethodCallHandler(nil)
    active?.search?.cancel()
    rig.cancel()
    speech.stop()
  }

  private func error(_ code: String) -> FlutterError {
    FlutterError(code: code, message: nil, details: nil)
  }

  private func changeAccount() {
    scanner.accountChanged(auth.session?.id)
    #if DEBUG
    if localDemo?.isRunning == true { localDemo?.terminate() }
    localDemo = nil
    #endif
    videos.close()
    rigAgent.reset()
    runtime.revokeAll()
    stopImports()
    scope = UUID().uuidString
    live?.stop()
    replays?.revoke()
    replays = nil
    services?.close()
    services = nil
    devices?.close()
    devices = nil
    cancel(reason: "account_changed")
    recent.removeAll()
    store = MacConversations(account: account)
    DispatchQueue.main.async { [weak self] in
      self?.channel.invokeMethod("stateChanged", arguments: nil)
    }
  }

  private func cancel(reason: String = "cancelled") {
    benchmark.cancel()
    speech.stop()
    guard let old = active else { return }
    active = nil
    if let grant = old.scoreRead { services?.release(grant) }
    old.search?.cancel()
    rig.cancel()
    old.reply(error(reason))
  }

  private var state: [String: Any] {
    var capabilities = ["profile.lexicon", "market", "downloads", "installedIcons", "entryIcons", "apps.home", "storedVisits", "localRoles", "roles", "rolePhotoEdit", "roleVoice", "rolePortrait", "role.create", "role.edit", "voice", "profile.voice", "replayVoice", "shareText", "devices", "sharedBle", "bleSession", "bleProbe", "deviceList", "conversations", "allConversations", "chatScene", "threads", "newThread"]
    #if DEBUG
    if demoHelper != nil { capabilities.append("serviceDemo") }
    #endif
    capabilities += ["services", "serviceList", "builtInServices"]
    if installations.contains(where: { $0.available }) { capabilities.append("scoreSession") }
    if auth.configured { capabilities.append("serviceCatalog") }
    if market.includes(.companion) { capabilities.append("gameCompanion") }
    if market.includes(.table) { capabilities += ["apps.replays", "publicReplays", "seatRoles"] }
    if market.supportsPermissions {
      capabilities += ["permissions", "profile.videos"]
      if VideoPreparation.supported { capabilities.append("videoPreparation") }
    }
    capabilities += auth.pages
    if auth.configured && auth.session != nil && !ownerTargets.isEmpty { capabilities.append("privateMarket") }
    if auth.release != nil && market.hasScanTarget {
      capabilities += ["apps.scan", "scanFrames"]
      if scanner.canResume(auth.session?.id) { capabilities.append("scanResume") }
    }
    if rig.remoteAvailable { capabilities.append("profile.model") }
    let custom = rig.remoteAvailable ? HostCustomModel.read(account) : nil
    if rig.remoteAvailable { capabilities.append("profile.api") }
    if rig.available { capabilities.append("modelInstall") }
    if rig.supportsVision && rig.selectedWeight()?.vision != nil && !rig.visionReady { capabilities.append("visionInstall") }
    if rig.remoteAvailable { capabilities.append("pickChatImage") }
    return [
      "appVersion": Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "",
      "scope": scope, "storageKey": MacConversations.hash(account), "name": auth.session?.name ?? "访客",
      "signedIn": auth.session != nil, "roles": store.roleSummaries,
      "customReady": custom != nil,
      "model": engine == "custom" ? (custom?.model ?? "自定义 API") : engine == "cloud" ? (store.preferences.cloudModel ?? "PHub 云端") : (rig.selectedWeight()?.displayName ?? "未安装本地模型"),
      "localReady": rig.localReady, "cloudReady": cloud, "engine": engine,
      "voice": store.preferences.voice, "appearance": HostPreferences.value("profile.appearance"),
      "language": HostPreferences.value("profile.language"),
      "capabilities": capabilities + HostPreferences.capabilities
    ]
  }

  private var chooseImage: MacAccount.PickPhoto { chooseDocument(lexicon: false) }

  private func chooseDocument(lexicon: Bool, audio: Bool = false, model: Bool = false, hook: Bool = false) -> MacAccount.PickPhoto {
    { [weak self] done in
      guard let window = self?.window, window.attachedSheet == nil else { return done(nil) }
      let panel = NSOpenPanel()
      panel.allowedFileTypes = hook ? ["js"] : model ? ["zip"] : audio ? ["wav","mp3"] : lexicon ? ["csv", "tsv", "txt"] : ["jpg", "jpeg", "png", "heic"]
      panel.allowsMultipleSelection = false
      panel.beginSheetModal(for: window) { response in done(response == .OK ? panel.url : nil) }
    }
  }

  private func handle(_ call: FlutterMethodCall, reply: @escaping FlutterResult) throws {
    let args = call.arguments as? [String: Any] ?? [:]
    if call.method == "state" { return reply(state) }
    guard let expected = args["scope"] as? String, expected == scope else { throw BusinessError("account_changed") }
    let current: () -> Bool = { [weak self] in self?.scope == expected }
    let finish: (Result<Any, BusinessError>) -> Void = { result in
      guard current() else { return reply(self.error("account_changed")) }
      switch result {
      case let .success(value): reply(value)
      case let .failure(failure): reply(self.error(failure.code))
      }
    }
    switch call.method {
    case "localApps.open":
      guard let data = (args["bundle"] as? FlutterStandardTypedData)?.data,
          (12...(128 << 20)).contains(data.count),
          args["id"] as? String == "local-" + SHA256.hash(data: data).map({ String(format: "%02x", $0) }).joined() else { throw BusinessError("invalid") }
      guard let manifest = args["manifest"] as? String, manifest.utf8.count <= 262144,
            let id = args["id"] as? String else { throw BusinessError("invalid") }
      let header = try JSONSerialization.data(withJSONObject: [
        "bytes": data.count, "manifest": manifest, "owner": MacConversations.hash(account), "id": id,
        "project": args["project"] as? String ?? ""
      ])
      var count = UInt32(header.count).bigEndian
      let project = args["project"] as? String ?? ""
      let appID = project.isEmpty ? id : "market-" + project
      let prefix = withUnsafeBytes(of: &count) { Data($0) } + header
      let executable = Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/PHub Local.app/Contents/MacOS/PHubLocal")
      guard foreground, FileManager.default.isExecutableFile(atPath: executable.path) else { throw BusinessError("unavailable") }
      let process = Process(), input = Pipe(), token = UUID()
      process.executableURL = executable
      let output = Pipe()
      process.standardOutput = output
      process.standardInput = input
      guard fcntl(input.fileHandleForWriting.fileDescriptor,F_SETNOSIGPIPE,1) != -1 else { throw BusinessError("unavailable") }
      process.terminationHandler = { [weak self] _ in
        DispatchQueue.main.async {
          self?.rigAgent.close(token.uuidString)
          self?.importedProcesses.removeValue(forKey: token)
          try? input.fileHandleForWriting.close()
        }
      }
      try process.run()
      DispatchQueue.global().async { [weak self] in
        var line = Data()
        var block = [UInt8](repeating:0,count:4096)
        let pipe = output.fileHandleForReading
        while true {
          let n = block.withUnsafeMutableBytes { Darwin.read(pipe.fileDescriptor,$0.baseAddress!,4096) }
          if n < 0 && errno == EINTR { continue }
          guard n > 0 else { break }
          for byte in block.prefix(n) {
            if byte == 10 {
              if line.count <= 87500, line.starts(with:"PHUB rpc ".utf8) {
                let frame = String(decoding:line.dropFirst(9),as:UTF8.self)
                DispatchQueue.main.async { [weak self] in
                  guard let self, self.importedProcesses[token]?.isRunning == true, current() else { return }
                  self.runtime.rigFrame(frame,app:appID,instance:token.uuidString) { value in
                    DispatchQueue.global().async {
                      try? input.fileHandleForWriting.write(contentsOf:Data((value + "\n").utf8))
                    }
                  }
                }
              }
              if line.count <= 87396, line.starts(with: "PHUB studio ".utf8) {
                let value = String(decoding: line.dropFirst(12), as: UTF8.self)
                DispatchQueue.main.async { [weak self] in
                  guard let self, self.importedProcesses[token]?.isRunning == true else { return }
                  self.runtime.studioFrame(value)
                }
              }
              line.removeAll(keepingCapacity: true)
            } else if line.count <= 87500 { line.append(byte) }
          }
        }
      }
      importedProcesses[token] = process
      DispatchQueue.global().async {
        try? input.fileHandleForWriting.write(contentsOf: prefix)
        try? input.fileHandleForWriting.write(contentsOf: data)
      }
      reply(true)
    #if DEBUG
    case "serviceDemo":
      guard foreground, let demoHelper, localDemo?.isRunning != true else { throw BusinessError("busy") }
      let process = Process()
      process.executableURL = demoHelper
      let binding = (args["binding"] as? FlutterStandardTypedData)?.data ?? Data()
      if args["binding"] != nil {
        guard auth.session != nil, (1...2098176).contains(binding.count) else {
          throw BusinessError("invalid")
        }
      }
      process.arguments = ["service-demo"]
      let pipe = Pipe()
      process.standardInput = pipe
      let writer = pipe.fileHandleForWriting
      guard fcntl(writer.fileDescriptor, F_SETNOSIGPIPE, 1) != -1 else { throw BusinessError("unavailable") }
      process.standardOutput = FileHandle.nullDevice
      process.standardError = FileHandle.nullDevice
      try process.run()
      localDemo = process
      // Keep stdin open as a parent lifetime signal after the launch frame.
      DispatchQueue.global(qos: .userInitiated).async {
        var length = UInt32(binding.count).bigEndian
        var frame = withUnsafeBytes(of: &length) { Data($0) }
        frame.append(binding)
        let sent = frame.withUnsafeBytes { (bytes: UnsafeRawBufferPointer) -> Bool in
          var offset = 0
          while offset < bytes.count {
            let n = Darwin.write(writer.fileDescriptor, bytes.baseAddress!.advanced(by: offset), bytes.count - offset)
            if n < 0 && errno == EINTR { continue }
            guard n > 0 else { return false }
            offset += n
          }
          return true
        }
        if !sent { writer.closeFile() }
        DispatchQueue.main.async {
          if sent { finish(.success(true)) }
          else { finish(.failure(BusinessError("unavailable"))) }
        }
      }
    #endif
    case "privateMarket", "openPrivate":
      ownerMarket.handle(call.method, args: args, auth: auth, available: ownerTargets, current: { [weak self] in
        current() && self?.foreground == true
      }, match: { [market, account] project, entry, done in
        market.scannedTarget(project: project, digest: entry.sha256, account: account, matches: entry.matches, done: done)
      }, reply: finish)
    case "hostScanner":
      scanner.handle(args, auth: auth, pick: chooseImage, current: { [weak self] in
        current() && self?.foreground == true
      }, match: { [market, account] project, entry, done in market.scannedTarget(project: project, digest: entry.sha256, account: account, matches: entry.matches, done: done) }) { result in
        switch result {
        case .failure(let error): reply(self.error(error.code))
        case .success(var value):
          if let data = value["bytes"] as? Data { value["bytes"] = FlutterStandardTypedData(bytes: data) }
          reply(value)
        }
      }
    case "hostAvatar":
      if args["action"] as? String == "pick" {
        guard foreground, active == nil else { throw GuestInputError.unavailable }
        let identity = scope
        let pick = chooseDocument(lexicon: false, model: true)
        return pick { [weak self] url in
          guard let url else { return reply(FlutterError(code:"cancelled",message:nil,details:nil)) }
          DispatchQueue.global(qos:.userInitiated).async {
            let bytes = try? MacConversations.importModel(url)
            DispatchQueue.main.async {
              guard let self, self.scope == identity, self.foreground else {
                return reply(FlutterError(code:"account_changed",message:nil,details:nil))
              }
              guard let bytes else { return reply(FlutterError(code:"invalid",message:nil,details:nil)) }
              let token = self.store.stageModel(bytes,role:args["id"] as? String)
              reply(["token":token,"zip":FlutterStandardTypedData(bytes:bytes)])
            }
          }
        }
      }
      var value = try store.avatar(args)
      if let bytes = value["zip"] as? Data { value["zip"] = FlutterStandardTypedData(bytes:bytes) }
      reply(value)
    case "hostSettings":
      if args["page"] as? String == "profile.videos" {
        guard market.supportsPermissions else { throw BusinessError("unavailable") }
        guard foreground else { throw BusinessError("foreground_required") }
        return videos.handle(args, owner: MacConversations.hash(account), presenter: window,
          authorize: { [weak self] in
            guard let self, current(), self.foreground else { return nil }
            guard VideoPreparation.supported else { return (self.store.roles, nil) }
            if self.engine == "cloud" {
              guard self.cloud else { return (self.store.roles, nil) }
              let model = self.store.preferences.cloudModel
              return (self.store.roles, .cloud(model) { [weak self] in
                guard let self, current(), self.foreground, self.cloud, self.engine == "cloud",
                      self.store.preferences.cloudModel == model else { return nil }
                return self.auth
              })
            }
            return (self.store.roles, HostCustomModel.read(self.account).map(VideoEndpoint.custom))
          },
          pick: chooseDocument(lexicon: false, hook: true), current: { [weak self] in current() && self?.foreground == true }, command: runtime.video) { result in
            finish(result.map { $0 as Any })
          }
      }
      if args["page"] as? String == "profile.voice" {
        #if canImport(PHubSpeech)
        if args["action"] as? String == "import" {
          guard foreground else { throw ChatVoiceError.foregroundRequired }
          guard active == nil else { throw ChatVoiceError.busy }
          let identity = scope
          return try speech.importVoice(args, store: store, pick: chooseDocument(lexicon: false, audio: true),
            current: { [weak self] in self?.scope == identity && self?.foreground == true }) { result in
              switch result {
              case .success(let value): reply(value)
              case .failure(let error): reply(FlutterError(code: error.rawValue, message: nil, details: nil))
              }
            }
        }
        #endif
        return reply(try speech.settings(args, store: store, foreground: foreground, busy: active != nil))
      }
      if args["page"] as? String == "profile.network" {
        let identity = scope
        return try HostProxy.settings(args, origin: auth.release) { [weak self] value in
          guard self?.scope == identity else { return reply(FlutterError(code: "account_changed", message: nil, details: nil)) }
          reply(value)
        }
      }
      if args["page"] as? String == "profile.model" {
        var modelArgs = args
        var local: [String: Any] = [:]
        #if canImport(PHubSpeech)
        if rig.available {
          local = try ModelDownload.settings(args, vision: rig.supportsVision, canStart: foreground && active == nil && !rig.installing && !benchmark.busy, protected: engine == "local" ? rig.selectedWeight()?.id : nil)
          if let action = args["action"] as? String, ["download", "cancel", "refresh", "delete"].contains(action) {
            modelArgs["action"] = "read"
          }
        }
        #endif
        if rig.available {
          try benchmark.settings(args, canStart: foreground && active == nil && !rig.installing, local: &local)
          if args["action"] as? String == "benchmark" { modelArgs["action"] = "read" }
        }
        if args["action"] as? String == "select" {
          guard foreground, active == nil, !rig.installing, local["working"] as? Bool != true
          else { throw BusinessError("busy") }
          guard rig.available, let item = HostWeight.find(args["id"] as? String), item.file != nil
          else { throw BusinessError("invalid") }
          services?.revokeReader()
          try store.update { $0.engine = "local"; $0.localModel = item.id }
          runtime.refreshGameWeight()
          services?.refresh()
          speech.stop()
          modelArgs["action"] = "read"
        }
        if args["action"] as? String == "delete" { runtime.refreshGameWeight() }
        if engine == "local" && args["action"] as? String != "cloud" { local["local"] = rig.selectedWeight()?.id }
        guard cloud else {
          guard rig.remoteAvailable, modelArgs["action"] as? String == "read" else { throw BusinessError("unauthorized") }
          local["engine"] = engine
          local["cloud"] = false
          return reply(local)
        }
        let transfer = local
        let identity = scope
        return try auth.modelSettings(modelArgs, selected: store.preferences.cloudModel, engine: engine, select: { id in
          services?.revokeReader()
          cancel()
          try store.update { $0.engine = "cloud"; $0.cloudModel = id }
          runtime.refreshGameWeight()
        }) { [weak self] result in
          guard self?.scope == identity else { return reply(FlutterError(code: "account_changed", message: nil, details: nil)) }
          switch result {
          case .success(let value): reply(value.merging(transfer) { _, new in new })
          case .failure(let error): reply(FlutterError(code: error.code, message: nil, details: nil))
          }
        }
      }
      if args["page"] as? String == "profile.api" {
        guard rig.remoteAvailable else { throw GuestInputError.unavailable }
        if args["action"] as? String != "read" { videos.stopPreparation() }
        defer { if args["action"] as? String == "search" { runtime.refreshGameSearch() } }
        let search = RigSearch(MacConversations.hash(account))
        return reply(try search.settings(args) {
          var modelArgs = args
          if args["action"] as? String == "search" { modelArgs["action"] = "read" }
          return try HostCustomModel.settings(modelArgs, owner: account, engine: engine) { selected in
            services?.revokeReader()
            cancel()
            try store.update { $0.engine = selected }
            runtime.refreshGameWeight()
          }
        })
      }
      if args["page"] as? String == "profile.lexicon" {
        let apps = market.included(.companion)
        if args["action"] as? String == "selectCompanion" { return reply(try store.selectCompanion(args, apps: apps)) }
        guard let action = args["action"] as? String else { throw GuestInputError.invalid }
        let identity = scope
        let owner = account
        let run: (URL?) -> Void = { [weak self] selection in
          guard self?.scope == identity else { return reply(FlutterError(code: "account_changed", message: nil, details: nil)) }
          HostLexicon.request(owner: owner, action: action, enabled: args["enabled"] as? Bool,
                              csv: (args["csv"] as? FlutterStandardTypedData)?.data, selection: selection) { enabled, csv, error in
            guard self?.scope == identity else { return reply(FlutterError(code: "account_changed", message: nil, details: nil)) }
            if let error { return reply(FlutterError(code: error, message: nil, details: nil)) }
            let choices = self?.store.companionApps(apps) ?? []
            var value: [String: Any] = ["enabled": enabled, "companionApps":choices]
            if choices.count == 1 { value["companionRole"] = choices[0]["roleId"] }
            if let csv { value["csv"] = FlutterStandardTypedData(bytes: csv) }
            reply(value)
          }
        }
        if action == "import" {
          guard foreground else { throw BusinessError("foreground_required") }
          return chooseDocument(lexicon: true)(run)
        }
        return run(nil)
      }
      if args["page"] as? String == "profile.storage" {
        reply(try auth.storage(args))
      } else { reply(try HostPreferences.handle(args)) }
    case "hostAccount":
      scanner.login(args)
      auth.accountPage(args, foreground: foreground, pick: chooseImage) { result in
        switch result {
        case var .success(value):
          if let image = value["preview"] as? Data { value["preview"] = FlutterStandardTypedData(bytes: image) }
          reply(value)
        case let .failure(failure): reply(self.error(failure.code))
        }
      }
    case "logout":
      guard auth.session != nil else { throw BusinessError("unauthorized") }
      guard auth.logout() else { throw BusinessError("failed") }
      reply(true)
    case "visits":
      let owner = MacConversations.hash(account)
      let visits = HostVisits(owner: owner)
      let action = args["action"] as? String
      let handle = args["handle"] as? String ?? ""
      if action != "list" && !handle.hasPrefix("game:") { return reply(try visits.handle(args)) }
      let store = replays ?? MacReplays(owner: owner, tables:market.included(.table))
      replays = store
      if let action, ["hide", "replay"].contains(action), handle.hasPrefix("game:") {
        store.request(["action": action, "id": String(handle.dropFirst(5))]) { result in
          finish(result.mapError { _ in BusinessError("unavailable") }.map { $0 as Any })
        }
        return
      }
      guard action == "list", let apps = try visits.handle(args)["items"] as? [[String: Any]] else {
        throw BusinessError("invalid")
      }
      store.request(["action": "recent"]) { result in
        let games = try? result.get()
        let played = Set(games?["gameEntries"] as? [String] ?? [])
        let rows = apps.filter { !played.contains($0["entryId"] as? String ?? "") }
          + (games?["items"] as? [[String: Any]] ?? [])
        finish(.success(["items": rows.sorted { ($0["time"] as? Int64 ?? 0) > ($1["time"] as? Int64 ?? 0) }]))
      }
    case "devices":
      reply(try SavedDevices(owner: account).snapshot())
    case "serviceTransfer":
      let identity = scope
      guard foreground || args["action"] as? String == "read" else { return reply(FlutterError(code:"foreground_required",message:nil,details:nil)) }
      #if DEBUG
      if args["action"] as? String == "save", localDemo?.isRunning == true { localDemo?.terminate() }
      #endif
      auth.serviceTransfer(args,owner:account) { result in
        guard identity == self.scope else { return reply(FlutterError(code:"account_changed",message:nil,details:nil)) }
        switch result {
        case .success(let value): reply(value)
        case .failure(let error): reply(FlutterError(code:error.code,message:nil,details:nil))
        }
      }
    case "services":
      reply(installations.flatMap { $0.list(running: services?.counter.id == $0.counter.id && services?.running == true) })
    case "hostManagement":
      if args["page"] as? String == "apps.replays" {
        guard let action = args["action"] as? String, ["list", "read", "saveMemory", "delete"].contains(action) else {
          throw BusinessError("invalid")
        }
        let store = replays ?? MacReplays(owner: MacConversations.hash(account), tables:market.included(.table))
        replays = store
        if action == "saveMemory" && !foreground { throw BusinessError("foreground_required") }
        store.request(args) { [weak self] result in
          guard let self, current(), self.replays === store else { return finish(.failure(BusinessError("account_changed"))) }
          switch result {
          case .success(let value):
            do { finish(.success(try self.store.replayResult(value,args:args))) }
            catch { finish(.failure(BusinessError("invalid"))) }
          case .failure(MacReplays.Failure.busy): finish(.failure(BusinessError("busy")))
          case .failure: finish(.failure(BusinessError("unavailable")))
          }
        }
        return
      }
      if args["page"] as? String == "services" {
        guard let action = args["action"] as? String else { throw BusinessError("invalid") }
        if action == "open" {
          guard let counter = ReviewedCounter.select(args["serviceId"]),
                let installation = installations.first(where: { $0.counter.id == counter.id }), installation.available, let window else { throw BusinessError("unavailable") }
          guard foreground, window.attachedSheet == nil else { throw BusinessError("foreground_required") }
          if let session = services, session.visible {
            guard session.counter.id == counter.id else { throw BusinessError("busy") }
            return reply(session.snapshot)
          }
          let session = MacServiceSession(install: installation, current: current, role: MacRole.xiaopi.id) { [weak self] in
            self?.engine == "local" && self?.rig.localReady == true
          }
          services = session
          session.open(window: window) { [weak self, weak session] in
            DispatchQueue.main.async {
              guard let self, let session, current(), self.services === session else { return }
              self.channel.invokeMethod("scoreChanged", arguments: ["scope": expected, "value": session.snapshot])
            }
          }
          return reply(session.snapshot)
        }
        guard let session = services, args["session"] as? String == session.id else { throw BusinessError("invalid") }
        if action == "close" {
          services = nil
          session.close()
          return reply([String: Any]())
        }
        guard foreground, let sequence = args["sequence"] as? Int else { throw BusinessError("foreground_required") }
        do { try session.perform(action, sequence: sequence) }
        catch MacServiceInstallation.Failure.invalid { throw BusinessError("busy") }
        return reply(session.snapshot)
      }
      guard args["page"] as? String == "devices" else { throw BusinessError("invalid") }
      if args["action"] as? String == "close" {
        devices?.close()
        devices = nil
        return reply([String: Any]())
      }
      if devices == nil {
        devices = MacDevices(owner: account) { [weak self] in current() && self?.foreground == true }
      }
      guard let snapshot = try devices?.handle(args) else { throw BusinessError("invalid") }
      reply(snapshot)
    case "hostRoles":
      if call.method == "hostRoles", args["action"] as? String == "stop" {
        speech.stop()
        return reply([String: Any]())
      }
      guard foreground else { throw BusinessError("foreground_required") }
      if call.method == "hostRoles", args["action"] as? String == "portrait" {
        let role = store.roles.first(where: { $0.id == args["id"] as? String })
        if let data = role?.photo { return reply(["photo": FlutterStandardTypedData(bytes: data)]) }
        let hash = role?.portraitHash
        return auth.portrait(args, installedHash: hash) { data in
          guard let data else { return reply([String: Any]()) }
          reply(["photo": FlutterStandardTypedData(bytes: data)])
        }
      }
      guard active == nil, window?.attachedSheet == nil else { throw BusinessError("busy") }
      speech.stop()
      if args["action"] as? String == "speak" {
        return try speech.audition(args, store: store) { result in
          switch result {
          case .success(let ok): reply(ok)
          case .failure(let error): reply(FlutterError(code: error.rawValue, message: nil, details: nil))
          }
        }
      }
      if let action = args["action"] as? String, action == "recording" || action == "sample" {
        let hash = store.roles.first(where: { $0.id == args["id"] as? String })?.voiceHash
        return speech.preview(fetch: { receive in
          auth.recording(args, installedHash: hash, completion: receive)
        }) { result in
          switch result {
          case .success: reply([String: Any]())
          case let .failure(error): reply(self.error(error.rawValue))
          }
        }
      }
      if args["page"] as? String == "role.directory" {
        let installed = try store.localRoles(["page": "roles", "action": "list"])
        return auth.directory(args, installed: installed["rows"] as? [[String: Any]] ?? [],
                              install: store.installCard) { result in
          switch result {
          case .success(var rows):
            if let data = rows["zip"] as? Data {
              rows["token"] = self.store.stageModel(data,role:args["id"] as? String)
              rows["zip"] = FlutterStandardTypedData(bytes:data)
            }
            reply(rows)
          case let .failure(error): reply(self.error(error.code))
          }
        }
      }
      if args["action"] as? String == "pickPhoto",
         let page = args["page"] as? String, ["role.create", "role.edit"].contains(page) {
        let expected = scope
        return chooseImage { url in
          MacAccount.rolePhoto(url) { image in
            guard expected == self.scope else { return reply(self.error("account_changed")) }
            guard let image else { return reply(self.error(url == nil ? "cancelled" : "invalid_image")) }
            let key = self.store.selectRolePhoto(image, role: args["id"] as? String)
            reply(["photo": FlutterStandardTypedData(bytes: image), "selection": key])
          }
        }
      }
      var value = try store.localRoles(args, tables:market.included(.table))
      if let action = args["action"] as? String, ["save", "remove"].contains(action) {
        videos.roleChanged(args["id"] as? String)
      }
      if let image = value["photo"] as? Data { value["photo"] = FlutterStandardTypedData(bytes: image) }
      reply(value)
    case "settings":
      let selected = args["engine"] as? String
      let voice = args["voice"] as? Bool
      if let selected = selected {
        guard ["local", "cloud", "custom"].contains(selected) else { throw BusinessError("invalid") }
        if selected == "cloud" && !cloud { throw BusinessError("unauthorized") }
        if selected == "custom" && (!rig.remoteAvailable || HostCustomModel.read(account) == nil) { throw BusinessError("unavailable") }
        if selected != engine {
          services?.revokeReader()
          cancel()
        }
      }
      if voice == false { speech.stop() }
      try store.update {
        if let selected = selected { $0.engine = selected }
        if let voice = voice { $0.voice = voice }
      }
      if selected != nil { runtime.refreshGameWeight() }
      services?.refresh()
      reply(true)
    case "installModel", "installVision":
      guard !benchmark.busy else { throw BusinessError("busy") }
      #if canImport(PHubSpeech)
      guard !ModelDownload.busy else { throw BusinessError("busy") }
      #endif
      guard rig.available else { throw BusinessError("unavailable") }
      guard active == nil else { throw BusinessError("busy") }
      let weight = try HostWeight.importTarget(args["id"], vision: call.method == "installVision", fallback: rig.selectedWeight())
      rig.install(weight) { [weak self] result in
        self?.runtime.refreshGameWeight()
        self?.services?.refresh()
        finish(result.map { $0 as Any })
      }
    case "installedIcons", "market", "download", "downloads", "remove", "verifyLaunch":
      // Public catalogue + local caches do not need a token or connectivity
      // to the identity service. Only the verified owner can mutate their cache.
      market.handle(call.method, args: args, account: account, origin: auth.release,
                    token: nil, active: runtime.running, isCurrent: current, completion: finish)
    case "stopVoice":
      speech.stop()
      reply(true)
    case "shareText":
      guard foreground, let view = window?.contentView else { throw BusinessError("foreground_required") }
      guard active == nil, window?.attachedSheet == nil else { throw BusinessError("busy") }
      guard let author = args["author"] as? String else { throw BusinessError("invalid") }
      let message = try store.storedMessage(args, author: author)
      let point = view.convert(window?.mouseLocationOutsideOfEventStream ?? .zero, from: nil)
      let anchor = view.bounds.contains(point) ? point : NSPoint(x: view.bounds.midX, y: view.bounds.midY)
      NSSharingServicePicker(items: [message]).show(relativeTo: NSRect(origin: anchor, size: NSSize(width: 1, height: 1)), of: view, preferredEdge: .minY)
      reply(true)
    case "replayVoice":
      try speech.replay(args, store: store, foreground: foreground, busy: active != nil || window?.attachedSheet != nil) {
        switch $0 {
        case let .success(finished): reply(finished)
        case let .failure(error): reply(FlutterError(code: error.rawValue, message: nil, details: nil))
        }
      }
    case "cancel":
      guard let request = args["requestId"] as? String else { throw BusinessError("invalid") }
      if request == active?.request { cancel() }
      reply(true)
    case "allConversations":
      reply(store.allConversations())
    case "restoreConversation", "discardConversation":
      guard active == nil else { throw BusinessError("busy") }
      speech.stop()
      reply(try store.changeArchive(args, restore: call.method == "restoreConversation"))
    case "conversations":
      let read = store.summaryReader(store.roles)
      DispatchQueue.global(qos: .userInitiated).async {
        let rows = read()
        DispatchQueue.main.async { finish(.success(rows)) }
      }
    case "discardChatImage":
      guard let token = args["token"] as? String else { throw GuestInputError.invalid }
      store.discardChatImage(token)
      return reply(true)
    case "newThread", "history", "clear", "send", "pickChatImage", "chatImage":
      guard let role = store.roles.first(where: { $0.id == args["role"] as? String }) else {
        throw BusinessError("invalid")
      }
      if call.method == "newThread" {
        guard args["thread"] == nil else { throw BusinessError("invalid") }
        speech.stop()
        return reply(try store.newThread(role.id))
      }
      let thread = try store.resolveThread(role.id, args["thread"])
      if call.method == "chatImage" {
        return reply(FlutterStandardTypedData(bytes: try store.storedChatImage(args, role: role.id, thread: thread)))
      }
      if call.method == "pickChatImage" {
        let source = engine
        guard foreground, active == nil, rig.remoteAvailable else { throw GuestInputError.unavailable }
        let identity = scope
        return chooseImage { [self] url in
          guard url != nil else { return reply([:]) }
          MacAccount.rolePhoto(url, chat: true) { [self] data in
            guard self.scope == identity, active == nil, engine == source, let data,
                  let token = try? store.selectChatImage(role.id, thread: thread, jpeg: data)
              else { return reply(FlutterError(code: "invalid", message: nil, details: nil)) }
            reply(["token": token, "bytes": FlutterStandardTypedData(bytes: data)])
          }
        }
      }
      if call.method == "history" {
        reply(try store.history(role.id, thread: thread, limit: args["limit"] as? Int ?? 200))
      } else if call.method == "clear" {
        speech.stop()
        if active?.role == role.id && active?.thread == thread { cancel() }
        try store.clear(role.id, thread: thread)
        reply(true)
      } else { try send(args, role: role, thread: thread, reply: reply) }
    default:
      reply(FlutterMethodNotImplemented)
    }
  }

  private func send(_ args: [String: Any], role: MacRole, thread: String?, reply: @escaping FlutterResult) throws {
    guard active == nil, !benchmark.busy else { throw BusinessError("busy") }
    guard let request = args["requestId"] as? String, !request.isEmpty, request.utf8.count <= 128,
          let text = (args["text"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
          !text.isEmpty, text.unicodeScalars.count <= 2000, !recent.contains(request) else { throw BusinessError("invalid") }
    speech.stop()
    let autoVoice = foreground && store.preferences.voice && args["externalSpeech"] as? Bool != true ? speech.generation : nil
    let hosted = engine == "cloud"
    let custom = engine == "custom" ? HostCustomModel.read(account) : nil
    let remote = engine != "local"
    let scoreTurn = ReviewedCounter.isPrivate(text)
    let counter = ReviewedCounter.all.first { $0.command == text }
    if scoreTurn && counter == nil { throw BusinessError("unavailable") }
    let image = try store.attachment(args, role: role.id, thread: thread)
    if image != nil && scoreTurn { throw BusinessError("invalid") }
    if image != nil && !remote && !rig.visionReady { throw BusinessError("vision_missing") }
    let scene: String
    if scoreTurn { scene = "" }
    else if remote && auth.session == nil { scene = try MacConversations.scene(args) }
    else { scene = try store.chatScene(args, role:role.id) }
    if scoreTurn && (remote || role.id != MacRole.xiaopi.id) { throw BusinessError("score_local_only") }
    if hosted {
      guard cloud else { throw BusinessError("unauthorized") }
      guard !role.id.hasPrefix("local:") else { throw BusinessError("unavailable") }
    } else if remote {
      guard custom != nil else { throw BusinessError("unavailable") }
    } else if !rig.localReady { throw BusinessError("model_missing") }
    // Score queries never receive conversational history and never enter
    // future local or hosted prompts, even when the model changes later.
    let context = scoreTurn ? [] : try store.history(role.id, thread: thread, limit: 12)
    let turn = ChatTurn(request, scope: scope, role: role.id, thread: thread, reply: reply)
    if scoreTurn {
      guard services?.counter.command == text, let grant = services?.claim(role: role.id, local: !remote, onRevoke: { [weak self, weak turn] in
        guard let self = self, let turn = turn, self.active === turn else { return }
        self.cancel(reason: self.scope == turn.scope ? "cancelled" : "account_changed")
      }) else { throw BusinessError("score_grant_required") }
      turn.scoreRead = grant
    }
    active = turn
    if recent.count >= 1024 { recent.removeAll() }
    recent.insert(request)

    let complete: (Result<String, BusinessError>) -> Void = { [weak self] result in
      guard let self = self, self.active === turn, self.scope == turn.scope else { return }
      self.active = nil
      defer { if let grant = turn.scoreRead { self.services?.release(grant) } }
      switch result {
      case let .failure(failure):
        if hosted && failure.code == "model_auth" { self.auth.invalidateModelCredentials() }
        reply(self.error(failure.code))
      case let .success(answer):
        guard !answer.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, answer.utf8.count <= 65536 else {
          return reply(self.error("failed"))
        }
        if let grant = turn.scoreRead {
          guard let counter, grant.valid, let value = grant.value else { return reply(self.error("cancelled")) }
          guard answer.trimmingCharacters(in: .whitespacesAndNewlines) == String(value) else {
            return reply(self.error("failed"))
          }
          // Render the authoritative tool receipt, never model-invented scores.
          return reply(["text": counter.reply.replacingOccurrences(of: "{0}", with: String(value)), "temporary": true])
        }
        do { try self.store.append(role.id, thread: turn.thread, question: text, answer: answer, image: image) }
        catch is MacConversations.InvalidThread { return reply(self.error("invalid")) }
        catch { return reply(self.error("failed")) }
        if let token = args["attachment"] as? String { self.store.discardChatImage(token) }
        if let autoVoice = autoVoice {
          self.speech.automatic(answer, since: autoVoice, enabled: self.store.preferences.voice, foreground: self.foreground, identifier: role.narration ?? self.store.preferences.systemVoice, store: self.store)
        }
        reply(["text": answer])
      }
    }
    let start: (MacAccount.ChatAccess?) -> Void = { [weak self] access in
      guard let self = self, self.active === turn, self.scope == turn.scope else { return }
      let search = RigSearch(MacConversations.hash(self.account))
      turn.search = search
      search.chat(text) { [weak self] prompt in
        guard let self, self.active === turn, self.scope == turn.scope else { return }
        self.rig.send(prompt: prompt, context: context, role: role.id,
                    persona: role.instructions(firstTurn: context.isEmpty),
                    scene: scene, image: image,
                    token: access?.key, origin: access?.base,
                    cloudModel: access?.model, custom: custom, scoreRead: turn.scoreRead?.read,
                    delta: { [weak self] piece in
        guard let self = self, self.active === turn, self.scope == turn.scope, turn.scoreRead == nil else { return }
        self.channel.invokeMethod("delta", arguments: ["scope": turn.scope, "requestId": request, "text": piece])
      }, completion: complete)
      }
    }
    if hosted {
      auth.chatAccess(model: store.preferences.cloudModel) { result in
        switch result {
        case let .success(token): start(token)
        case let .failure(failure): complete(.failure(failure))
        }
      }
    } else { start(nil) }
  }

}

private extension MacBusiness {
  func task(_ call: FlutterMethodCall, reply: @escaping FlutterResult) {
    guard let args = call.arguments as? [String: Any], let expected = args["scope"] as? String,
          expected == scope else { return reply(error("account_changed")) }
    if call.method == "grants" || call.method == "revoke" {
      guard market.supportsPermissions else { return reply(error("unavailable")) }
      let grant = args["grantId"] as? String
      guard (call.method == "revoke") == (grant != nil) else { return reply(error("invalid")) }
      return runtime.permissions(revoke: grant) { [weak self] value in
        guard self?.scope == expected else { return reply(FlutterError(code:"account_changed", message:nil, details:nil)) }
        guard let value else { return reply(FlutterError(code:"unavailable", message:nil, details:nil)) }
        reply(value)
      }
    }
    if call.method == "snapshot" { return reply(runtime.snapshot()) }
    guard let id = args["entryId"] as? String else { return reply(error("invalid")) }
    if call.method == "openRecent" {
      guard ReviewedApp.isTable(id), let handle = args["handle"] as? String, handle.hasPrefix("game:"),
            let request = args["requestId"] as? String, let replays else { return reply(error("stale_entry")) }
      replays.request(["action": "resume", "id": String(handle.dropFirst(5))]) { [weak self] result in
        guard let self, self.scope == expected, let data = try? result.get(), data["entryId"] as? String == id,
              let selection = data["selection"] as? String else {
          return reply(FlutterError(code: "stale_entry", message: nil, details: nil))
        }
        self.launch(id: id, request: request, expected: expected, selection: selection, reply: reply)
      }
      return
    }
    if call.method == "open" {
      guard let request = args["requestId"] as? String else { return reply(error("invalid")) }
      launch(id: id, request: request, expected: expected, selection: nil, reply: reply)
      return
    }
    guard let session = args["sessionId"] as? String, let generation = args["generation"] as? Int else {
      return reply(error("invalid"))
    }
    do {
      switch call.method {
      case "focus": try runtime.focus(id: id, sessionId: session, generation: generation)
      case "close": try runtime.close(id: id, sessionId: session, generation: generation)
      default: return reply(FlutterMethodNotImplemented)
      }
      reply(true)
    } catch let failure as MacRuntimeError { reply(error(failure.code)) }
      catch { reply(self.error("failed")) }
  }

  func launch(id: String, request: String, expected: String, selection: String?, reply: @escaping FlutterResult) {
    let current = { [weak self] in self?.scope == expected }
    let launch: (Result<Any, BusinessError>) -> Void = { [weak self] result in
      guard let self = self, current() else {
        return reply(FlutterError(code: "account_changed", message: nil, details: nil))
      }
      do {
        let value = try result.get()
        let update = value as? MacMarket.Replacement
        guard value as? Bool == true || update != nil else { return reply(self.error("unavailable")) }
        let state = try self.runtime.open(id: id, requestId: request, storageKey: MacConversations.hash(self.account),
                                          resume: selection, approvedFile: update?.file, approvedHash: update?.fileHash)
        reply(state)
      } catch let failure as MacRuntimeError { reply(self.error(failure.code)) }
        catch let failure as BusinessError { reply(self.error(failure.code)) }
        catch { reply(self.error("failed")) }
    }
    market.handle("resolveLaunch", args: ["scope": expected, "id": id], account: account,
                  origin: nil, token: nil, isCurrent: current, completion: launch)
  }
}
