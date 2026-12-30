import Foundation

extension MacConversations {
  // Preserve the system-model default for existing accounts. A temporary
  // fallback must not overwrite a user's selection.
  func localModel(apple: Bool, qwen: Bool, installed: [String] = []) -> String? {
    if let id = preferences.localModel, installed.contains(id) { return id }
    if qwen && preferences.localModel == "qwen" { return "qwen" }
    if apple { return "apple" }
    return qwen ? "qwen" : installed.first
  }

  func selectLocalModel(_ id: String, apple: Bool, qwen: Bool, installed: [String] = []) throws {
    guard installed.contains(id) || (id == "qwen" && qwen) || (id == "apple" && apple) else { throw GuestInputError.unavailable }
    try update {
      $0.engine = "local"
      $0.localModel = id
    }
  }

  func applyGuestSettings(_ args: [String: Any], cloudReady: Bool = false, customReady: Bool = false) throws {
    guard args.keys.allSatisfy({ ["scope", "engine", "voice"].contains($0) }),
          args["voice"] != nil || args["engine"] != nil else { throw GuestInputError.invalid }
    if let engine = args["engine"] {
      guard let engine = engine as? String, ["local", "cloud", "custom"].contains(engine) else { throw GuestInputError.invalid }
      guard engine == "local" || (engine == "cloud" ? cloudReady : customReady) else { throw GuestInputError.unavailable }
    }
    if let voice = args["voice"] {
      guard let number = voice as? NSNumber, CFGetTypeID(number) == CFBooleanGetTypeID()
      else { throw GuestInputError.invalid }
    }
    try update {
      if let voice = args["voice"] as? Bool { $0.voice = voice }
      if let engine = args["engine"] as? String { $0.engine = engine }
    }
  }
}

#if os(iOS)
import CryptoKit
import AVFoundation
import Flutter
import UIKit
#if canImport(FoundationModels)
import FoundationModels
#endif

/// Scoped Apple account with local inference and signed, bundled packages.
@MainActor
final class DeviceBusiness {
  private(set) var scope = UUID().uuidString
  func runtimeAvatar(_ app: String) -> [String: Any]? {
    let selected = store.companionApps(ReviewedApp.companions).first { $0["entryId"] == app }?["roleId"]
    let id = selected ?? MacRole.xiaopi.id
    guard let data = try? store.avatar(["action": "read", "id": id]),
          let bytes = data["zip"] as? Data else { return nil }
    return ["zip": FlutterStandardTypedData(bytes: bytes), "motion": data["motion"] ?? 1.0, "scale": data["scale"] ?? 1.0]
  }

  private var store: MacConversations
  func rigChannel(_ messenger: FlutterBinaryMessenger) -> RigAgentChannel {
    RigAgentChannel(messenger,auth) { [weak self] in
      self.map { MacConversations.hash(Self.account($0.auth)) }
    }
  }
  private let auth: MacAccount?
  var delta: (([String: Any]) -> Void)?
  var stateChanged: (() -> Void)?
  private static func account(_ auth: MacAccount?) -> String {
    guard let id = auth?.session?.id else { return "guest" }
    return MacConversations.hash((auth?.release?.absoluteString ?? "") + "|" + id)
  }
  weak var presenter: UIViewController?
  private weak var importedPage: UIViewController?
  weak var runtime: RuntimeHost? {
    didSet {
      oldValue?.visited = nil
      oldValue?.progressChanged = nil
      oldValue?.configureCoach = nil
      oldValue?.gameBackground = nil
      oldValue?.gameWeight = nil
      oldValue?.companionEngine = nil
      oldValue?.startCompanion = nil
      runtime?.companionEngine = { [weak self] in
        guard let self else { return nil }
        return self.engine == "local" && self.selectedLocal == "apple" ? "apple" : self.engine
      }
      runtime?.startCompanion = { [weak self] request, reply in
        guard let self, self.foreground else { return nil }
        let turn = DeviceTurn()
        let identity = self.scope
        let selected = self.store.preferences.cloudModel
        func send(_ turn: DeviceTurn, _ url: URLRequest) {
          turn.cloud(prompt: request.prompt, image: nil, request: url, custom: request.engine == "custom",
            delta: { _ in }, done: { text, _ in
              reply(self.scope == identity && self.foreground && self.engine == request.engine ? text : nil)
            })
        }
        switch request.engine {
        case "apple" where self.engine == "local" && self.selectedLocal == "apple":
          turn.start(prompt: request.prompt, persona: request.persona, weight: nil, history: [], image: nil) {
            reply(self.scope == identity && self.foreground ? $0 : nil)
          }
        case "custom" where self.engine == "custom":
          guard let endpoint = HostCustomModel.read(Self.account(self.auth)),
                let url = try? endpoint.request(persona: request.persona, history: [], prompt: request.prompt, scene: "")
          else { return nil }
          send(turn, url)
        case "cloud" where self.engine == "cloud" && self.cloudReady:
          self.auth?.chatAccess(model: selected) { [weak turn] result in
            guard let turn, self.scope == identity, self.foreground, self.engine == "cloud",
                  self.store.preferences.cloudModel == selected, let access = try? result.get(),
                  let url = try? RigCloud.request(origin: access.base, token: access.key, model: access.model,
                    role: request.role, persona: request.persona, history: [], prompt: request.prompt, scene: "")
            else { return reply(nil) }
            send(turn, url)
          }
        default: return nil
        }
        return { turn.cancel() }
      }
      runtime?.gameWeight = { [weak self] in self?.gameWeight?.id }
      runtime?.gameBackground = RigSearch.game
      runtime?.configureCoach = { [weak self] entry, page in
        guard let self, let auth = self.auth, auth.configured else { return }
        let owner = self.scope
        let channel = MacCoachChannel(account: auth, identity: { [weak self, weak page] in
          guard let self, let page, self.scope == owner, self.runtime?.cards[entry] === page,
                self.runtime?.topViewController === page, page.viewIfLoaded?.window != nil,
                UIApplication.shared.applicationState == .active else { return nil }
          return owner
        }, deliver: { [weak page] _, frame in
          DispatchQueue.main.async { [weak page] in page?.receiveCoach(frame) }
        })
        channel.gameBackground = { [weak page] in page?.coachBackground }
        page.onCoach = { frame in
          channel.request(pid: getpid(), payload: frame)
        }
        page.stopCoach = { channel.stop() }
      }
      runtime?.changeOwner(Self.account(auth))
      runtime?.visited = { [weak self] id, instance, frame in
        guard let self else { return }
        HostVisits(owner: Self.account(self.auth)).record(id, instance: instance, frame: frame)
      }
      runtime?.progressChanged = { [weak self] id, instance, frame in
        guard let self else { return false }
        return HostVisits(owner: Self.account(self.auth)).update(id, instance: instance, frame: frame)
      }
    }
  }
  private let scanner = HostScanner()
  private let ownerMarket = OwnerMarket()
  private var photoPicker: AccountDocumentPicker?
  private var devices: MacDevices?
  private var installations: [MacServiceInstallation] {
    ReviewedCounter.all.map { MacServiceInstallation(owner: Self.account(auth), counter: $0) }
  }
  private var services: MacServiceSession?
  private var replays: MacReplays?
  private var scoreRead: MacScoreRead?
  var scoreChanged: (([String: Any]) -> Void)?
  func suspendService() { services?.revoke() }
  private let speaker = ChatVoice()
  private let videos = AppleVideos()
  private var foreground: Bool {
    guard UIApplication.shared.applicationState == .active, let presenter,
          presenter.viewIfLoaded?.window?.isHidden == false, !presenter.isBeingDismissed else { return false }
    return runtime == nil || runtime?.topViewController === presenter
  }
  private var pending: (id: String, role: String, thread: String?, turn: DeviceTurn, reply: FlutterResult)?

  init(store: MacConversations? = nil) {
    let account = store == nil ? MacAccount() : nil
    self.auth = account
    self.store = store ?? MacConversations(account: Self.account(account))
    account?.changed = { [weak self] in
      guard let self else { return }
      self.cancel()
      self.videos.close()
      self.replays?.revoke()
      self.replays = nil
      self.services?.close()
      self.services = nil
      self.devices?.close()
      self.devices = nil
      self.installingRelease = nil
      self.catalogVersion = UUID()
      self.scanner.accountChanged(self.auth?.session?.id)
      self.importedPage?.dismiss(animated: false)
      self.runtime?.rigAgent?.reset()
      self.scope = UUID().uuidString
      let owner = Self.account(self.auth)
      self.store = MacConversations(account: owner)
      self.runtime?.closeExample()
      self.runtime?.changeOwner(owner)
      self.stateChanged?()
    }
    speaker.stopOn([UIApplication.willResignActiveNotification, UIApplication.didEnterBackgroundNotification,
                    UIApplication.willTerminateNotification, UIScene.willDeactivateNotification,
                    AVAudioSession.interruptionNotification])
  }

  private var installing = false
  private let benchmark = ModelBenchmark()
  static var supportsQwen: Bool { PHHasVision() }
  private var qwenReady: Bool { Self.supportsQwen && HostWeight.model.file != nil }
  private var gameWeight: HostWeight? {
    Self.supportsQwen ? HostWeight.selected(store.preferences.localModel) : nil
  }
  private var localWeights: [String] {
    Self.supportsQwen ? HostWeight.models.filter { $0.file != nil }.map { $0.id } : []
  }
  private var weight: HostWeight? {
    guard Self.supportsQwen else { return nil }
    return selectedLocal == "apple" ? (qwenReady ? .model : nil) : HostWeight.find(selectedLocal)
  }
  private var visionReady: Bool { weight?.vision?.file != nil }
  static var supportsRemote: Bool { PHHasRig() }
  private var cloudReady: Bool { PHHasRig() && auth?.configured == true && auth?.session != nil }
  private var engine: String { store.preferences.engine ?? "local" }
  private var selectedLocal: String? { store.localModel(apple: appleReady, qwen: qwenReady, installed: localWeights) }
  private var localReady: Bool { selectedLocal != nil }
  private var appleReady: Bool {
    #if canImport(FoundationModels)
    if #available(iOS 26.0, *) { return PHHasRig() && SystemLanguageModel.default.isAvailable }
    #endif
    return false
  }

  func cancel() {
    benchmark.cancel()
    videos.stopAnalysis()
    speaker.stop()
    guard let job = pending else { return }
    pending = nil
    job.turn.cancel()
    if let grant = scoreRead { services?.release(grant); scoreRead = nil }
    job.reply(FlutterError(code: "cancelled", message: nil, details: nil))
  }

  private var chooseImage: MacAccount.PickPhoto { chooseDocument(imageOnly: true) }

  private func chooseDocument(imageOnly: Bool) -> MacAccount.PickPhoto {
    { [weak self] done in
      guard let self, let presenter = self.presenter, presenter.presentedViewController == nil else { return done(nil) }
      let picker = AccountDocumentPicker { [weak self] url in
        self?.photoPicker = nil
        done(url)
      }
      self.photoPicker = picker
      picker.show(presenter, imageOnly: imageOnly)
    }
  }

  private let directoryQueue = DispatchQueue(label: "phub.ios.directory", qos: .utility)
  private lazy var directory = PublicMarket(io: directoryQueue, allowUpdates: true)
  private var catalogVersion = UUID()
  private var installingRelease: UUID?

  private func marketCall(_ method: String, args: [String: Any], catalog: [String], reply: @escaping FlutterResult) {
    func fail(_ code: String) { reply(FlutterError(code: code, message: nil, details: nil)) }
    guard let runtime else { return fail("unavailable") }
    let expected = scope
    let store = runtime.market
    let current = { [weak self, weak runtime] in
      guard let self, let runtime else { return false }
      return self.scope == expected && self.runtime === runtime && runtime.market === store
    }
    let active = { [weak runtime] (id: String) in runtime?.cards[id] != nil }
    let finish: (Result<Any, DeviceMarket.Failure>) -> Void = { result in
      switch result {
      case .success(let value): reply(value)
      case .failure(let error): fail(error.rawValue)
      }
    }
    let origin = auth?.release
    let online = directory
    let queue = directoryQueue
    if method == "installedIcons" {
      store.handle("downloads", args: ["scope": expected], catalog: catalog, current: current, active: active) { result in
        guard case .success(let value) = result, let rows = value as? [DeviceMarket.Row] else { return finish(result) }
        queue.async {
          online.installedIcons(rows, refresh: args["refresh"] as? Bool == true, origin: origin, scope: expected,
            source: { try store.lynxEntry($0) }, current: { DispatchQueue.main.sync(execute: current) }) { icons in
              DispatchQueue.main.async {
                guard current() else { return fail("account_changed") }
                switch icons {
                case .success(let map): reply(map)
                case .failure(let error): fail(error.code)
                }
              }
            }
        }
      }
      return
    }
    let query = (args["query"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    let id = args["id"] as? String ?? ""
    let remote = method == "download" && id.hasPrefix("market-")
    let mutation = method == "download" || method == "remove"
    if mutation && (remote || DeviceMarket.publicTemplates.contains(id)) && installingRelease != nil { return fail("busy") }
    if method == "market" { catalogVersion = UUID() }
    let version = catalogVersion
    let valid = { DispatchQueue.main.sync { current() && self.catalogVersion == version } }
    if remote {
      guard args.keys.allSatisfy({ ["scope", "id"].contains($0) }) else { return fail("invalid") }
      let available = DeviceMarket.publicTemplates.filter { catalog.contains($0) && !active($0) }
      let ticket = UUID()
      installingRelease = ticket
      let complete: (Result<(String, Data?), BusinessError>) -> Void = { result in
        DispatchQueue.main.async {
          guard self.installingRelease == ticket else { return fail("cancelled") }
          @MainActor func release() {
            if self.installingRelease == ticket { self.installingRelease = nil }
          }
          guard current() else { release(); return fail("account_changed") }
          guard self.catalogVersion == version else { release(); return fail("cancelled") }
          switch result {
          case .failure(let error):
            release()
            fail(error.code)
          case .success(let (target, update)):
            // Keep downloaded bytes off the Flutter channel. The account store
            // revalidates them before the atomic replacement.
            store.handle("download", args: ["scope": expected, "id": target], catalog: catalog,
                         replacement: update, current: current, active: active) { outcome in
              release()
              finish(outcome)
            }
          }
        }
      }
      queue.async {
        guard let target = online.target(id, scope: expected), available.contains(target), valid(),
              let pinned = try? store.lynxEntry(target) else { return complete(.failure(BusinessError("invalid"))) }
        online.obtain(id, scope: expected, pinned: pinned, current: valid) { result in
          complete(result.map { (target, $0 == pinned ? nil : $0) })
        }
      }
      return
    }
    guard method == "market", let origin else {
      return store.handle(method, args: args, catalog: catalog, current: current, active: active, reply: finish)
    }
    guard query.count <= 256, args["query"] == nil || args["query"] is String,
          args.keys.allSatisfy({ ["scope", "query"].contains($0) }) else { return fail("invalid") }
    store.handle("market", args: ["scope": expected], catalog: catalog, forDirectory: true, current: current, active: active) { result in
      guard case .success(let value) = result, let rows = value as? [DeviceMarket.Row] else { return finish(result) }
      guard self.catalogVersion == version else { return fail("cancelled") }
      queue.async {
        online.browse(local: rows, query: query, origin: origin, scope: expected, source: { id in
          guard catalog.contains(id) else { throw BusinessError("unavailable") }
          return try store.lynxEntry(id)
        }, current: valid) { result in
          DispatchQueue.main.async {
            guard current() else { return fail("account_changed") }
            guard self.catalogVersion == version else { return fail("cancelled") }
            switch result {
            case .success(let rows): reply(rows)
            case .failure(let error): fail(error.code)
            }
          }
        }
      }
    }
  }

  // Keep private seat state in the game runtime. Flutter receives public steps
  // and content-bound handles, never file names or an active save image.
  private func gameRecords(_ args: [String: Any], visits: Bool, reply: @escaping FlutterResult) throws {
    func fail(_ code: String) { reply(FlutterError(code: code, message: nil, details: nil)) }
    guard let runtime, runtime.catalog.contains(where: ReviewedApp.isTable),
          let action = args["action"] as? String else { return fail("unavailable") }
    let identity = scope
    let store = replays ?? MacReplays(owner: runtime.gameOwner, tables:ReviewedApp.tables.filter { runtime.catalog.contains($0.rawValue) })
    replays = store
    var request = args
    var apps = [[String: Any]]()
    if visits {
      if action == "list" {
        let result = try HostVisits(owner: Self.account(auth)).handle(args)
        apps = result["items"] as? [[String: Any]] ?? []
        request = ["action": "recent"]
      } else {
        guard let handle = args["handle"] as? String, handle.hasPrefix("game:"),
              ["resume", "hide", "replay"].contains(action) else { return fail("invalid") }
        request = ["action": action, "id": String(handle.dropFirst(5))]
      }
    } else if !["list", "read", "saveMemory", "delete"].contains(action) { return fail("invalid") }
    if action == "saveMemory" && !foreground { return fail("foreground_required") }
    store.request(request) { [weak self, weak runtime, apps] result in
      guard let self, let runtime, self.scope == identity, self.runtime === runtime,
            self.replays === store else { return fail("account_changed") }
      if visits && action == "list" {
        let games = try? result.get()
        let played = Set(games?["gameEntries"] as? [String] ?? [])
        let rows = apps.filter { !played.contains($0["entryId"] as? String ?? "") }
          + (games?["items"] as? [[String: Any]] ?? [])
        return reply(["items": rows.sorted { ($0["time"] as? Int64 ?? 0) > ($1["time"] as? Int64 ?? 0) }])
      }
      switch result {
      case .success(let data):
        if action == "resume" {
          guard self.foreground, self.gameWeight != nil, let selection = data["selection"] as? String,
                let entry = data["entryId"] as? String, runtime.catalog.contains(entry),
                args["entryId"] == nil || args["entryId"] as? String == entry,
                runtime.open(entry, resume: selection) != nil else { return fail("unavailable") }
          return reply([String: Any]())
        }
        if visits { return reply(data) }
        do { reply(try self.store.replayResult(data,args:args)) }
        catch { fail("invalid") }
      case .failure(MacReplays.Failure.busy): fail("busy")
      case .failure: fail("unavailable")
      }
    }
  }

  func handle(_ call: FlutterMethodCall, catalog: [String], reply: @escaping FlutterResult) {
    func fail(_ code: String) { reply(FlutterError(code: code, message: nil, details: nil)) }
    let args = call.arguments as? [String: Any] ?? [:]
    if call.method == "state" {
      var capabilities = presenter == nil ? ["voice"] : ["voice", "profile.voice", "profile.lexicon", "roles", "localRoles", "rolePhotoEdit", "roleVoice", "rolePortrait", "role.create", "role.edit", "shareText", "devices", "sharedBle", "bleSession", "bleProbe", "deviceList"]
      capabilities += ["conversations", "allConversations", "chatScene", "threads", "newThread", "replayVoice"]
      if runtime != nil { capabilities += ["market", "downloads", "installedIcons", "entryIcons", "apps.home", "storedVisits"] }
      if runtime != nil && catalog.contains(where: DeviceMarket.isMedia) {
        capabilities += ["permissions", "profile.videos"]
        if VideoPreparation.supported { capabilities.append("videoPreparation") }
      }
      if runtime != nil && ReviewedApp.companions.contains(where: { catalog.contains($0.rawValue) }) { capabilities.append("gameCompanion") }
      if runtime != nil && catalog.contains(where: ReviewedApp.isTable) { capabilities += ["apps.replays", "publicReplays", "seatRoles"] }
      if runtime != nil && PHLynxController.hasServiceDemo() { capabilities.append("serviceDemo") }
      capabilities += ["services", "serviceList", "builtInServices"]
      if installations.contains(where: { $0.available }) { capabilities.append("scoreSession") }
      if auth?.configured == true { capabilities.append("serviceCatalog") }
      if runtime != nil, auth?.configured == true, auth?.session != nil,
         ReviewedApp.templates.contains(where: { !$0.marketId.isEmpty && catalog.contains($0.rawValue) }) {
        capabilities.append("privateMarket")
      }
      capabilities += auth?.pages ?? []
      if auth?.release != nil && presenter != nil && DeviceMarket.publicTemplates.contains(where: catalog.contains) {
        capabilities += ["apps.scan", "scanFrames"]
        if scanner.canResume(auth?.session?.id) { capabilities.append("scanResume") }
      }
      if presenter != nil && Self.supportsQwen {
        if !qwenReady { capabilities.append("qwenInstall") }
        if weight?.vision != nil && !visionReady { capabilities.append("visionInstall") }
      }
      if presenter != nil && (Self.supportsQwen || Self.supportsRemote) { capabilities.append("pickChatImage") }
      if cloudReady || Self.supportsQwen || appleReady { capabilities.append("profile.model") }
      let custom = PHHasRig() ? HostCustomModel.read(Self.account(auth)) : nil
      if Self.supportsRemote { capabilities.append("profile.api") }
      let available = localReady
      let localName = available ? (selectedLocal == "apple" ? "Apple · Rig" : weight?.displayName ?? "本地模型") : "本设备暂无可用模型"
      reply(["scope": scope, "storageKey": MacConversations.hash(Self.account(auth)),
             "name": auth?.session?.name ?? "访客", "signedIn": auth?.session != nil, "roles": store.roleSummaries,
             "customReady": custom != nil,
             "model": engine == "custom" ? (custom?.model ?? "自定义 API") : engine == "cloud" ? (store.preferences.cloudModel ?? "PHub 云端") : localName,
             "engine": engine, "localReady": available, "cloudReady": cloudReady,
             "voice": store.preferences.voice, "appearance": HostPreferences.value("profile.appearance"),
             "language": HostPreferences.value("profile.language"),
             "appVersion": Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "",
             "capabilities": capabilities + HostPreferences.capabilities])
      return
    }
    guard args["scope"] as? String == scope else { return fail("account_changed") }
    do {
      switch call.method {
      case "localApps.open":
        guard let data = (args["bundle"] as? FlutterStandardTypedData)?.data,
          (12...(128 << 20)).contains(data.count),
          args["id"] as? String == "local-" + SHA256.hash(data: data).map({ String(format: "%02x", $0) }).joined() else { return fail("invalid") }
        guard foreground, let presenter, presenter.presentedViewController == nil,
              let declaration = args["manifest"] as? String,
              let page = PHLynxController.local(bundle: data, declaration: declaration,
                owner: MacConversations.hash(Self.account(auth)), project: args["project"] as? String ?? "") else { return fail("unavailable") }
        runtime?.configureStudio(page)
        page.title = args["title"] as? String
        page.navigationItem.rightBarButtonItem = UIBarButtonItem(systemItem: .done,
          primaryAction: UIAction { [weak page] _ in page?.dismiss(animated: true) })
        let navigation = UINavigationController(rootViewController: page)
        importedPage = navigation
        presenter.present(navigation, animated: true)
        reply(true)
      case "serviceDemo":
        let binding = (args["binding"] as? FlutterStandardTypedData)?.data
        if args["binding"] != nil {
          guard auth?.session != nil, let binding, (1...2098176).contains(binding.count) else {
            return fail("invalid")
          }
        }
        guard foreground, runtime?.showServiceDemo(binding: binding) == true else { throw GuestInputError.unavailable }
        reply(true)
      case "visits":
        guard runtime != nil else { throw GuestInputError.unavailable }
        if catalog.contains(where: ReviewedApp.isTable) && (args["action"] as? String == "list" ||
            (args["handle"] as? String)?.hasPrefix("game:") == true) {
          return try gameRecords(args, visits: true, reply: reply)
        }
        reply(try HostVisits(owner: Self.account(auth)).handle(args))
      case "hostAvatar":
        if args["action"] as? String == "pick" {
          guard foreground, pending == nil else { throw GuestInputError.unavailable }
          let identity = scope
          let pick = chooseDocument(imageOnly: false)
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
          guard let runtime, catalog.contains(where: DeviceMarket.isMedia), foreground else { return fail("unavailable") }
          let identity = scope
          return videos.handle(args, owner: runtime.gameOwner, presenter: presenter,
            authorize: { [weak self] in
              guard let self, self.scope == identity, self.foreground else { return nil }
              guard VideoPreparation.supported else { return (self.store.roles, nil) }
              if self.engine == "cloud" {
                guard self.cloudReady else { return (self.store.roles, nil) }
                let model = self.store.preferences.cloudModel
                return (self.store.roles, .cloud(model) { [weak self] in
                  guard let self, self.scope == identity, self.foreground, self.cloudReady,
                        self.engine == "cloud", self.store.preferences.cloudModel == model else { return nil }
                  return self.auth
                })
              }
              return (self.store.roles, HostCustomModel.read(Self.account(self.auth)).map(VideoEndpoint.custom))
            }, pick: chooseDocument(imageOnly:false), current: { [weak self] in
            self?.scope == identity && self?.foreground == true
          }, command: runtime.video) { result in
            switch result {
            case .success(let value): reply(value)
            case .failure(let failure): fail(failure.code)
            }
          }
        }
        if args["page"] as? String == "profile.voice" {
          #if canImport(PHubSpeech)
          if args["action"] as? String == "import" {
            guard foreground else { throw ChatVoiceError.foregroundRequired }
            guard pending == nil else { throw ChatVoiceError.busy }
            let identity = scope
            return try speaker.importVoice(args, store: store, pick: chooseDocument(imageOnly: false),
              current: { [weak self] in self?.scope == identity && self?.foreground == true }) { result in
                switch result {
                case .success(let value): reply(value)
                case .failure(let error): reply(FlutterError(code: error.rawValue, message: nil, details: nil))
                }
              }
          }
          #endif
          return reply(try speaker.settings(args, store: store, foreground: foreground, busy: pending != nil))
        }
        if args["page"] as? String == "profile.network" {
          let identity = scope
          return try HostProxy.settings(args, origin: auth?.release) { [weak self] value in
            guard self?.scope == identity else { return reply(FlutterError(code: "account_changed", message: nil, details: nil)) }
            reply(value)
          }
        }
        if args["page"] as? String == "profile.model" {
          var modelArgs = args
          var local: [String: Any] = [:]
          #if canImport(PHubSpeech)
          if Self.supportsQwen {
            local = try ModelDownload.settings(args, vision: true, canStart: foreground && pending == nil && !installing && !benchmark.busy, protected: engine == "local" ? selectedLocal : nil)
            if let action = args["action"] as? String, ["download", "cancel", "refresh", "delete"].contains(action) {
              modelArgs["action"] = "read"
            }
          }
          #endif
          if Self.supportsQwen {
            try benchmark.settings(args, canStart: foreground && pending == nil && !installing, local: &local)
            if args["action"] as? String == "benchmark" { modelArgs["action"] = "read" }
          }
          if args["action"] as? String == "select" {
            guard foreground, pending == nil, !installing, local["working"] as? Bool != true else {
              throw BusinessError("busy")
            }
            guard let id = args["id"] as? String else { throw GuestInputError.invalid }
            try store.selectLocalModel(id, apple: appleReady, qwen: qwenReady, installed: localWeights)
            runtime?.refreshGameWeight()
            services?.revokeReader()
            services?.refresh()
            speaker.stop()
            modelArgs["action"] = "read"
          }
          var choices = [[String: String]]()
          if appleReady { choices.append(["id": "apple", "label": "Apple 系统模型"]) }
          if qwenReady && local["modelCatalog"] as? Bool != true { choices.append(["id": "qwen", "label": "Qwen3.5 0.8B Q4_K_M"]) }
          local["localChoices"] = choices
          if args["action"] as? String == "delete" { runtime?.refreshGameWeight() }
          if engine == "local" && args["action"] as? String != "cloud" { local["local"] = selectedLocal }
          guard cloudReady, let auth else {
            guard Self.supportsQwen || appleReady, modelArgs["action"] as? String == "read" else { throw BusinessError("unauthorized") }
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
            runtime?.refreshGameWeight()
          }) { [weak self] result in
            guard self?.scope == identity else { return reply(FlutterError(code: "account_changed", message: nil, details: nil)) }
            switch result {
            case .success(let value): reply(value.merging(transfer) { _, new in new })
            case .failure(let error): reply(FlutterError(code: error.code, message: nil, details: nil))
            }
          }
        }
        if args["page"] as? String == "profile.api" {
          guard PHHasRig() else { throw GuestInputError.unavailable }
          if args["action"] as? String != "read" { videos.stopPreparation() }
          defer { if args["action"] as? String == "search" { runtime?.refreshGameSearch() } }
          let search = RigSearch(MacConversations.hash(Self.account(auth)))
          return reply(try search.settings(args) {
            var modelArgs = args
            if args["action"] as? String == "search" { modelArgs["action"] = "read" }
            return try HostCustomModel.settings(modelArgs, owner: Self.account(auth), engine: engine) { selected in
              services?.revokeReader()
              cancel()
              try store.update { $0.engine = selected }
              runtime?.refreshGameWeight()
            }
          })
        }
        if args["page"] as? String == "profile.lexicon" {
          let apps = runtime == nil ? [] : ReviewedApp.companions.filter { catalog.contains($0.rawValue) }
          if args["action"] as? String == "selectCompanion" { return reply(try store.selectCompanion(args, apps: apps)) }
          guard let action = args["action"] as? String else { throw GuestInputError.invalid }
          let identity = scope
          let owner = Self.account(auth)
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
            return chooseDocument(imageOnly: false)(run)
          }
          return run(nil)
        }
        if args["page"] as? String == "profile.storage" {
          guard let auth else { throw GuestInputError.unavailable }
          reply(try auth.storage(args))
        } else { reply(try HostPreferences.handle(args)) }
      case "hostAccount":
        guard let auth else { return fail("unavailable") }
        scanner.login(args)
        auth.accountPage(args, foreground: foreground, pick: chooseImage) { result in
          switch result {
          case var .success(value):
            if let image = value["preview"] as? Data { value["preview"] = FlutterStandardTypedData(bytes: image) }
            reply(value)
          case let .failure(error): fail(error.code)
          }
        }
      case "logout":
        guard let auth, auth.session != nil else { return fail("unauthorized") }
        guard auth.logout() else { return fail("failed") }
        reply(true)
      case "privateMarket", "openPrivate":
        guard let auth, let runtime else { return fail("unavailable") }
        let expected = scope
        ownerMarket.handle(call.method, args: args, auth: auth, available: catalog, current: { [weak self, weak runtime] in
          guard let self, let runtime else { return false }
          return self.scope == expected && self.runtime === runtime && self.foreground
        }, match: { [market = runtime.market] project, entry, done in
          market.scannedTarget(project: project, digest: entry.sha256, matches: entry.matches, catalog: catalog, done: done)
        }) { result in
          switch result {
          case .success(let value): reply(value)
          case .failure(let error): fail(error.code)
          }
        }
      case "hostScanner":
        guard let auth, let runtime else { return fail("unavailable") }
        let expected = scope
        scanner.handle(args, auth: auth, pick: chooseImage, current: { [weak self, weak runtime] in
          guard let self, let runtime else { return false }
          return self.scope == expected && self.runtime === runtime && self.foreground
        }, match: { [market = runtime.market] project, entry, done in
          market.scannedTarget(project: project, digest: entry.sha256, matches: entry.matches, catalog: catalog, done: done)
        }) { result in
          switch result {
          case .failure(let error): fail(error.code)
          case .success(var value):
            if let data = value["bytes"] as? Data { value["bytes"] = FlutterStandardTypedData(bytes: data) }
            reply(value)
          }
        }
      case "installedIcons", "market", "downloads", "download", "remove", "verifyLaunch":
        if call.method == "verifyLaunch", ReviewedApp.isTable(args["id"] as? String ?? ""), gameWeight == nil {
          return fail("model_missing")
        }
        marketCall(call.method, args: args, catalog: catalog, reply: reply)
      case "cancel":
        guard let request = args["requestId"] as? String else { return fail("invalid") }
        if pending?.id == request { cancel() }
        reply(true)
      case "stopVoice": speaker.stop(); reply(true)
      case "replayVoice":
        try speaker.replay(args, store: store, foreground: foreground, busy: pending != nil || presenter?.presentedViewController != nil) {
          switch $0 {
          case let .success(finished): reply(finished)
          case let .failure(error): fail(error.rawValue)
          }
        }
      case "settings":
        let previous = engine
        if args["engine"] as? String == "cloud" && !cloudReady { return fail("unauthorized") }
        try store.applyGuestSettings(args, cloudReady: cloudReady,
          customReady: PHHasRig() && HostCustomModel.read(Self.account(auth)) != nil)
        if previous != engine {
          runtime?.refreshGameWeight()
          services?.revokeReader()
          cancel()
          services?.refresh()
        }
        if !store.preferences.voice { speaker.stop() }
        reply(true)
      case "devices":
        reply(try SavedDevices(owner: Self.account(auth)).snapshot())
      case "serviceTransfer":
        guard let auth else { return fail("unavailable") }
        let identity = scope
        guard foreground || args["action"] as? String == "read" else { return reply(FlutterError(code:"foreground_required",message:nil,details:nil)) }
        if args["action"] as? String == "save" { runtime?.closeExample() }
        auth.serviceTransfer(args,owner:Self.account(auth)) { result in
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
          return try gameRecords(args, visits: false, reply: reply)
        }
        if args["page"] as? String == "services" {
          guard let action = args["action"] as? String else { return fail("invalid") }
          if action == "open" {
            guard let counter = ReviewedCounter.select(args["serviceId"]),
                  let installation = installations.first(where: { $0.counter.id == counter.id }), installation.available else { return fail("unavailable") }
            guard foreground, presenter?.presentedViewController == nil else { return fail("foreground_required") }
            if let session = services, session.visible {
              guard session.counter.id == counter.id else { return fail("busy") }
              return reply(session.snapshot)
            }
            let expected = scope
            let session = MacServiceSession(install: installation, current: { [weak self] in
              guard let self else { return false }
              return self.scope == expected && self.foreground && self.presenter?.presentedViewController == nil
            }, role: MacRole.xiaopi.id, localReady: { [weak self] in self?.engine == "local" && self?.localReady == true })
            services = session
            session.open { [weak self, weak session] in
              DispatchQueue.main.async {
                guard let self, let session, self.scope == expected, self.services === session else { return }
                self.scoreChanged?(["scope": expected, "value": session.snapshot])
              }
            }
            return reply(session.snapshot)
          }
          guard let session = services, args["session"] as? String == session.id else { return fail("invalid") }
          if action == "close" {
            services = nil
            session.close()
            return reply([String: Any]())
          }
          guard let sequence = args["sequence"] as? Int else { return fail("invalid") }
          do { try session.perform(action, sequence: sequence) }
          catch MacServiceInstallation.Failure.invalid { return fail("busy") }
          catch MacServiceInstallation.Failure.denied { return fail("foreground_required") }
          return reply(session.snapshot)
        }
        guard args["page"] as? String == "devices" else { return fail("invalid") }
        if args["action"] as? String == "close" {
          devices?.close()
          devices = nil
          return reply([String: Any]())
        }
        if devices == nil {
          devices = MacDevices(owner: Self.account(auth)) { [weak self] in self?.foreground == true }
        }
        guard let snapshot = try devices?.handle(args) else { return fail("invalid") }
        reply(snapshot)
      case "hostRoles", "shareText":
        if call.method == "hostRoles", args["action"] as? String == "stop" {
          speaker.stop()
          return reply([String: Any]())
        }
        guard foreground, let presenter, let view = presenter.viewIfLoaded else { return fail("foreground_required") }
        if call.method == "hostRoles", args["action"] as? String == "portrait" {
          guard let auth else { return reply([String: Any]()) }
          let role = store.roles.first(where: { $0.id == args["id"] as? String })
          if let data = role?.photo { return reply(["photo": FlutterStandardTypedData(bytes: data)]) }
          let hash = role?.portraitHash
          return auth.portrait(args, installedHash: hash) { data in
            guard let data else { return reply([String: Any]()) }
            reply(["photo": FlutterStandardTypedData(bytes: data)])
          }
        }
        guard pending == nil, presenter.presentedViewController == nil else { return fail("busy") }
        if call.method == "hostRoles" {
          speaker.stop()
          if args["action"] as? String == "speak" {
            return try speaker.audition(args, store: store) { result in
              switch result {
              case .success(let ok): reply(ok)
              case .failure(let error): reply(FlutterError(code: error.rawValue, message: nil, details: nil))
              }
            }
          }
          if let action = args["action"] as? String, action == "recording" || action == "sample" {
            guard let auth else { return fail("unavailable") }
            let hash = store.roles.first(where: { $0.id == args["id"] as? String })?.voiceHash
            return speaker.preview(fetch: { receive in
              auth.recording(args, installedHash: hash, completion: receive)
            }) { result in
              switch result {
              case .success: reply([String: Any]())
              case let .failure(error): fail(error.rawValue)
              }
            }
          }
          if args["page"] as? String == "role.directory" {
            guard let auth else { return fail("unavailable") }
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
              case let .failure(error): fail(error.code)
              }
            }
          }
          if args["action"] as? String == "pickPhoto",
             let page = args["page"] as? String, ["role.create", "role.edit"].contains(page) {
            let expected = scope
            return chooseImage { url in
              MacAccount.rolePhoto(url) { image in
                guard expected == self.scope else { return fail("account_changed") }
                guard let image else { return fail(url == nil ? "cancelled" : "invalid_image") }
                let key = self.store.selectRolePhoto(image, role: args["id"] as? String)
                reply(["photo": FlutterStandardTypedData(bytes: image), "selection": key])
              }
            }
          }
          var value = try store.localRoles(args, tables:ReviewedApp.tables.filter { catalog.contains($0.rawValue) })
          if let action = args["action"] as? String, ["save", "remove"].contains(action) {
            videos.roleChanged(args["id"] as? String)
          }
          if let image = value["photo"] as? Data { value["photo"] = FlutterStandardTypedData(bytes: image) }
          reply(value)
          return
        }
        guard let author = args["author"] as? String else { return fail("invalid") }
        let text = try store.storedMessage(args, author: author)
        let sheet = UIActivityViewController(activityItems: [text], applicationActivities: nil)
        sheet.popoverPresentationController?.sourceView = view
        sheet.popoverPresentationController?.sourceRect = CGRect(x: view.bounds.midX, y: view.bounds.midY, width: 1, height: 1)
        presenter.present(sheet, animated: true) { reply(true) }
      case "allConversations":
        reply(store.allConversations())
      case "restoreConversation", "discardConversation":
        guard pending == nil else { return fail("busy") }
        speaker.stop()
        reply(try store.changeArchive(args, restore: call.method == "restoreConversation"))
      case "conversations":
        let expected = scope
        let read = store.summaryReader(store.roles)
        DispatchQueue.global(qos: .userInitiated).async {
          let rows = read()
          DispatchQueue.main.async {
            guard self.scope == expected else { return fail("account_changed") }
            reply(rows)
          }
        }
      case "installModel", "installVision":
        guard !benchmark.busy else { throw BusinessError("busy") }
        #if canImport(PHubSpeech)
        guard !ModelDownload.busy else { throw BusinessError("busy") }
        #endif
        guard foreground, PHHasVision(), pending == nil, !installing else { return fail("unavailable") }
        let weight = try HostWeight.importTarget(args["id"], vision: call.method == "installVision", fallback: self.weight)
        let identity = scope
        installing = true
        let pick = chooseDocument(imageOnly: false)
        return pick { [self] url in
          guard let url, identity == scope else { installing = false; return reply(false) }
          DispatchQueue.global(qos: .userInitiated).async {
            let result = weight.install(url)
            DispatchQueue.main.async { [self] in
              installing = false
              guard identity == scope else { return fail("account_changed") }
              switch result {
              case .success(let ok): self.runtime?.refreshGameWeight(); self.services?.refresh(); reply(ok)
              case .failure(let error): fail(error.code)
              }
            }
          }
        }
      case "discardChatImage":
        guard let token = args["token"] as? String else { throw GuestInputError.invalid }
        store.discardChatImage(token)
        return reply(true)
      case "newThread", "history", "clear", "send", "pickChatImage", "chatImage":
        guard let role = store.roles.first(where: { $0.id == args["role"] as? String }) else { return fail("invalid") }
        if call.method == "newThread" {
          guard args["thread"] == nil else { return fail("invalid") }
          guard pending == nil else { return fail("busy") }
          speaker.stop()
          return reply(try store.newThread(role.id))
        }
        let thread = try store.resolveThread(role.id, args["thread"])
        if call.method == "chatImage" {
          return reply(FlutterStandardTypedData(bytes: try store.storedChatImage(args, role: role.id, thread: thread)))
        }
        if call.method == "pickChatImage" {
          let source = engine
          guard foreground, pending == nil && !installing else { throw GuestInputError.unavailable }
          let identity = scope
          return chooseImage { [self] url in
            guard url != nil else { return reply([:]) }
            MacAccount.rolePhoto(url, chat: true) { [self] data in
              guard self.scope == identity, pending == nil && !installing, engine == source, let data,
                    let token = try? store.selectChatImage(role.id, thread: thread, jpeg: data)
                else { return reply(FlutterError(code: "invalid", message: nil, details: nil)) }
              reply(["token": token, "bytes": FlutterStandardTypedData(bytes: data)])
            }
          }
        }
        if call.method == "history" {
          return reply(try store.history(role.id, thread: thread, limit: args["limit"] as? Int ?? 50))
        }
        if call.method == "clear" {
          speaker.stop()
          if pending?.role == role.id && pending?.thread == thread { cancel() }
          try store.clear(role.id, thread: thread)
          return reply(true)
        }
        guard pending == nil else { return fail("busy") }
        speaker.stop()
        let autoVoice = foreground && store.preferences.voice && args["externalSpeech"] as? Bool != true ? speaker.generation : nil
        let hosted = engine == "cloud"
        let custom = engine == "custom" ? HostCustomModel.read(Self.account(auth)) : nil
        let remote = engine != "local"
        if hosted {
          guard cloudReady, !role.id.hasPrefix("local:") else { return fail("unauthorized") }
        } else if remote {
          guard PHHasRig(), custom != nil else { return fail("unavailable") }
        } else if !localReady { return fail("model_missing") }
        guard let id = args["requestId"] as? String, (1...128).contains(id.utf8.count),
              let text = (args["text"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
              (1...2000).contains(text.unicodeScalars.count) else { return fail("invalid") }
        guard !installing, !benchmark.busy else { return fail("busy") }
        let image = try store.attachment(args, role: role.id, thread: thread)
        let privateCommand = ReviewedCounter.isPrivate(text)
        if image != nil && privateCommand { return fail("invalid") }
        if image != nil && !remote && !visionReady { return fail("vision_missing") }
        if privateCommand {
          guard let counter = ReviewedCounter.all.first(where: { $0.command == text }) else { return fail("unavailable") }
          guard !remote, role.id == MacRole.xiaopi.id else { return fail("score_local_only") }
          let turn = DeviceTurn()
          guard services?.counter.command == text, let grant = services?.claim(role: role.id, local: true, onRevoke: { [weak self, weak turn] in
            if let self, let turn, self.pending?.turn === turn { self.cancel() }
          }) else { return fail("score_grant_required") }
          scoreRead = grant
          pending = (id, role.id, thread, turn, reply)
          turn.score(command: text, file: selectedLocal == "apple" ? nil : weight?.file?.path, grant: grant) { [weak self] answer in
            guard let self, self.pending?.turn === turn else { return }
            self.pending = nil
            self.scoreRead = nil
            defer { self.services?.release(grant) }
            guard grant.valid, let value = grant.value, answer == String(value) else { return fail("failed") }
            reply(["text": counter.reply.replacingOccurrences(of: "{0}", with: String(value)), "temporary": true])
          }
          return
        }
        let history = try store.history(role.id, thread: thread, limit: remote ? 12 : 8).map {
          ["role": $0["role"] ?? "", "text": $0["text"] ?? ""]
        }
        let context = history.map {
          "\($0["role"] ?? ""): \($0["text"] ?? "")"
        }.joined(separator: "\n").suffix(1800)
        let scene: String
        if remote && auth?.session == nil { scene = try MacConversations.scene(args) }
        else { scene = try store.chatScene(args, role:role.id) }
        let persona = role.instructions(firstTurn: context.isEmpty)
        let instructions = scene.isEmpty ? persona : persona + "\n当前场景：" + scene
        let turn = DeviceTurn()
        pending = (id, role.id, thread, turn, reply)
        let identity = scope
        let complete: @MainActor (String?, String?) -> Void = { [weak self] answer, error in
          guard let self, self.scope == identity, self.pending?.turn === turn else { return }
          self.pending = nil
          if hosted && error == "model_auth" { self.auth?.invalidateModelCredentials() }
          guard let answer, answer.utf8.count <= 65536,
                !answer.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return fail(error ?? "failed") }
          do { try self.store.append(role.id, thread: thread, question: text, answer: answer, image: image) }
          catch { return fail("failed") }
          if let token = args["attachment"] as? String { self.store.discardChatImage(token) }
          if let autoVoice {
            self.speaker.automatic(answer, since: autoVoice, enabled: self.store.preferences.voice, foreground: self.foreground, identifier: role.narration ?? self.store.preferences.systemVoice, store: self.store)
          }
          reply(["text": answer])
        }
        let search = RigSearch(MacConversations.hash(Self.account(auth)))
        turn.search = search
        search.chat(text) { [weak self] text in
          guard let self, self.scope == identity, self.pending?.turn === turn else { return }
          func start(_ request: URLRequest) {
            turn.cloud(prompt: text, image: image, request: request, custom: custom != nil, delta: { [weak self, weak turn] piece in
              guard let self, let turn, self.scope == identity, self.pending?.turn === turn else { return }
              self.delta?(["scope": identity, "requestId": id, "text": piece])
            }, done: complete)
          }
          if let custom {
            do { start(try custom.request(persona: persona, history: history, prompt: text, scene: scene, image: image)) }
            catch { complete(nil, "invalid") }
            return
          }
          if hosted {
            guard let auth = self.auth else { return complete(nil, "unauthorized") }
            auth.chatAccess(model: self.store.preferences.cloudModel) { [weak self] result in
              guard let self, self.scope == identity, self.pending?.turn === turn else { return }
              switch result {
              case .failure(let error): complete(nil, error.code)
              case .success(let access):
                do {
                  let request = try RigCloud.request(origin: access.base, token: access.key, model: access.model, role: role.id,
                    persona: persona, history: history, prompt: text, scene: scene, image: image)
                  start(request)
                } catch let error as BusinessError { complete(nil, error.code) }
                catch { complete(nil, "invalid") }
              }
            }
            return
          }
          let weight = image != nil || self.selectedLocal != "apple" ? self.weight : nil
          turn.start(prompt: weight != nil ? text : "\(context)\nuser: \(text)", persona: instructions,
                     weight: weight, history: history, image: image) { complete($0, nil) }
        }
      default: fail("unavailable")
      }
    } catch let error as BusinessError { fail(error.code) }
    catch let error as GuestInputError { fail(error.rawValue) }
    catch let error as ChatVoiceError { fail(error.rawValue) }
    catch is MacConversations.InvalidThread { fail("invalid") }
    catch { fail("failed") }
  }
}

@MainActor
private final class AccountDocumentPicker: NSObject, UIDocumentPickerDelegate {
  private var completion: ((URL?) -> Void)?
  init(_ completion: @escaping (URL?) -> Void) { self.completion = completion }
  func show(_ presenter: UIViewController, imageOnly: Bool) {
    let picker = UIDocumentPickerViewController(documentTypes: imageOnly ? ["public.image"] : ["public.data"], in: .open)
    picker.delegate = self
    picker.allowsMultipleSelection = false
    picker.isModalInPresentation = true
    presenter.present(picker, animated: true)
  }
  private func finish(_ url: URL?) {
    let done = completion
    completion = nil
    done?(url)
  }
  func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { finish(nil) }
  func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
    finish(urls.first)
  }
}

/// The synchronous native model callback blocks only the dedicated worker.
/// Cancellation releases the wait even if device generation has not stopped.
private final class DeviceTurn: @unchecked Sendable {
  var search: RigSearch?
  private let lock = NSLock()
  private var task: Task<Void, Never>?
  private let ready = DispatchSemaphore(value: 0)
  private var stopped = false
  private var answer: String?
  private var network: URLSession?
  private var failure: String?

  func cancel() {
    lock.lock()
    stopped = true
    let job = task
    let session = network
    network = nil
    lock.unlock()
    search?.cancel()
    session?.invalidateAndCancel()
    job?.cancel()
    ready.signal()
  }

  // Rig invokes the model synchronously on a worker. Only authenticated,
  // complete responses are returned to Rig. Deltas remain provisional.
  func cloud(prompt: String, image: Data?, request: URLRequest, custom: Bool, delta: @escaping @MainActor (String) -> Void,
             done: @escaping @MainActor (String?, String?) -> Void) {
    DispatchQueue.global(qos: .userInitiated).async { [self] in
      let output = PHRunHosted(prompt, image) { [self] value in
        guard value == prompt else { return nil }
        DispatchQueue.main.async { [self] in beginCloud(request, custom: custom, delta: delta) }
        guard ready.wait(timeout: .now() + 95) == .success else { cancel(); return nil }
        lock.lock()
        defer { lock.unlock() }
        return stopped ? nil : answer
      }
      DispatchQueue.main.async { [self] in
        lock.lock()
        let error = failure
        let valid = !stopped && output == answer
        lock.unlock()
        done(valid ? output : nil, error)
      }
    }
  }

  @MainActor private func beginCloud(_ request: URLRequest, custom: Bool, delta: @escaping @MainActor (String) -> Void) {
    var text = ""
    let delegate = RigCloud(custom: custom) { [weak self] frame in
      guard let self else { return }
      switch frame {
      case .failure(let error): self.endCloud(nil, error.code)
      case .success(let row):
        if let piece = row["text"] as? String {
          guard text.utf8.count + piece.utf8.count <= 65536 else { return self.endCloud(nil, "failed") }
          text += piece
          delta(piece)
        } else if row["end"] as? Bool == true {
          self.endCloud(text, nil)
        } else { self.endCloud(nil, "failed") }
      }
    }
    lock.lock()
    guard !stopped && network == nil else { lock.unlock(); return }
    let session = delegate.session()
    network = session
    lock.unlock()
    session.dataTask(with: request).resume()
  }

  private func endCloud(_ text: String?, _ error: String?) {
    lock.lock()
    guard let session = network else { lock.unlock(); return }
    network = nil
    failure = error
    answer = text
    lock.unlock()
    session.invalidateAndCancel()
    ready.signal()
  }

  func start(prompt: String, persona: String, weight: HostWeight?, history: [[String: String]], image: Data?, done: @escaping @MainActor (String?) -> Void) {
    DispatchQueue.global(qos: .userInitiated).async { [self] in
      let output = PHRunLocal(prompt) { [self] request in
        if let weight {
          guard let file = weight.file else { return nil }
          return PHQwen(file.path, weight.vision?.file?.path, image, persona, history, request) { [self] in
            lock.lock()
            defer { lock.unlock() }
            return stopped
          }
        }
        return apple(persona, request)
      }
      DispatchQueue.main.async { done(output) }
    }
  }

  private func apple(_ persona: String, _ request: String) -> String? {
    #if canImport(FoundationModels)
    if #available(iOS 26.0, *) {
      lock.lock()
      if stopped { lock.unlock(); return nil }
      task = Task.detached { [weak self] in
        let session = LanguageModelSession(instructions: persona)
        let content = try? await session.respond(to: request).content
        self?.finish(content)
      }
      lock.unlock()
      guard ready.wait(timeout: .now() + 90) == .success else { cancel(); return nil }
      lock.lock()
      defer { lock.unlock() }
      return stopped ? nil : answer
    }
    #endif
    return nil
  }

  func score(command: String, file: String?, grant: MacScoreRead, done: @escaping @MainActor (String?) -> Void) {
    DispatchQueue.global(qos: .userInitiated).async { [self] in
      let output = PHRunScore(file, command, { [self] in apple($0, $1) }, {
        DispatchQueue.main.sync {
          // The pinned iOS worker completes getState synchronously on the main queue.
          var receipt: [String: NSNumber]?
          grant.read { receipt = $0?.mapValues { NSNumber(value: $0) } }
          return receipt
        }
      }, { [self] in
        lock.lock()
        defer { lock.unlock() }
        return stopped
      })
      DispatchQueue.main.async { done(output) }
    }
  }

  private func finish(_ content: String?) {
    lock.lock()
    answer = content
    lock.unlock()
    ready.signal()
  }
}
#endif
