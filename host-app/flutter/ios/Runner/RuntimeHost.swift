import CryptoKit
import UIKit
import WebKit

// The standalone native smoke host has no account or task service.
protocol RuntimeRigService: AnyObject {
  func request(_ raw: String, app: String, instance: String, reply: @escaping (String) -> Void)
  func close(_ instance: String)
  func reset()
}

/// The navigation stack owns the visible page. The task table retains paused
/// controllers independently of the home page or any Flutter method channel.
@MainActor
final class RuntimeHost: UINavigationController, UINavigationControllerDelegate {
  private(set) var cards = [String: UIViewController]()
  private var closing = Set<String>()
  private var rendered = Set<String>()
  private var failures = Set<String>()
  private var nextSequence: Int64 = 0
  private var states = [String: [String: Any]]()
  var event: (([String: Any]) -> Void)?
  // Optional business integration. The standalone task host has no model service.
  var companionEngine: (() -> String?)?
  var godotEngine: (() -> String?)?
  var startCompanion: CompanionChannel.Start?
  private func sendModel(_ page: PHLynxController) {
    page.receiveCompanionEngine(companionEngine?() ?? "local")
    page.receiveWeight(gameWeight?() ?? "qwen")
  }
  var gameWeight: (() -> String?)?
  func refreshCompanionAccess() {
    for (id,page) in cards where !revoked.contains(id) && !closing.contains(id) {
      if #available(iOS 15.0, *), let game = page as? PHOrbitController {
        game.refreshCompanionAccess()
      } else if !ReviewedApp.isTable(id) {
        (page as? PHLynxController)?.refreshCompanionAccess()
      }
    }
  }
  func refreshGameWeight() {
    for case let page as PHLynxController in cards.values { sendModel(page) }
    if #available(iOS 15.0, *) {
      for case let game as PHOrbitController in cards.values {
        game.receiveEngine(godotEngine?() ?? "local", weight: gameWeight?() ?? "")
      }
    }
  }
  var gameBackground: ((String, String, @escaping (String) -> Void) -> Void)?

  func refreshGameSearch() {
    for (id, page) in cards {
      if let lynx = page as? PHLynxController { loadBackground(id, lynx) }
    }
  }

  private func loadBackground(_ id: String, _ page: PHLynxController) {
    let owner = gameOwner
    sendModel(page)
    gameBackground?(owner, id) { [weak self, weak page] text in
      guard let self, let page, self.gameOwner == owner, self.cards[id] === page,
            !self.closing.contains(id), !self.revoked.contains(id), text.utf8.count <= 1024 else { return }
      page.receiveBackground(text)
    }
  }
  var openStudio: ((String, @escaping (Bool) -> Void) -> Void)?
  var rigAgent: RuntimeRigService?
  func configureStudio(_ page: PHLynxController) {
    if let service = rigAgent {
      let instance = UUID().uuidString
      let owner = gameOwner
      page.onRig = { [weak self, weak service] app, raw, reply in
        guard let self, let service, self.rigAgent === service, self.gameOwner == owner
        else { return reply(#"{"ok":false,"error":"closed"}"#) }
        service.request(raw,app:app,instance:instance,reply:reply)
      }
      page.onRigClose = { [weak service] in service?.close(instance) }
    }
    page.onStudio = { [weak self, weak page] raw, answer in
      guard let self, let page, let open = self.openStudio, let home = self.home,
            page.viewIfLoaded?.window != nil, page.presentedViewController == nil else { return answer(false) }
      if self.topViewController === page, let id = self.cards.first(where: { $0.value === page })?.key {
        self.showHome()
        open(raw) { [weak self, weak page] done in
          guard let self, let page, self.cards[id] === page, self.topViewController === home else { return }
          self.showCard(page)
          answer(done)
        }
      } else if let navigation = page.navigationController, navigation.presentingViewController === home {
        navigation.dismiss(animated: false) {
          open(raw) { [weak home] done in
            guard let home, home.presentedViewController == nil else { return }
            home.present(navigation, animated: false) { answer(done) }
          }
        }
      } else { answer(false) }
    }
  }
  var configureCoach: ((String, PHLynxController) -> Void)?
  var visited: ((String, String, String?) -> Void)?
  var progressChanged: ((String, String, String) -> Bool)?
  private var instances = [String:String]()
  private var progress = [String:String]()
  private func visit(_ id: String) {
    guard let instance = instances[id], !revoked.contains(id) else { return }
    visited?(id, instance, progress[id])
  }
  var tasksRequested: (() -> Void)?
  // Standalone UIKit builds retain their navigation bar without linking Flutter.
  var attachOverlay: ((UIViewController, String, String, [[String: Any]], @escaping (String) -> Void) -> (() -> Void)?)?
  private var detachOverlay: (() -> Void)?
  private var home: UIViewController?
  private weak var example: PHLynxController?

  func showServiceDemo(binding: Data?) -> Bool {
    guard topViewController === home, presentedViewController == nil,
          let page = PHLynxController.serviceDemo(binding: binding) else { return false }
    example = page
    page.title = binding == nil ? "MiniService · 本地示例" : "MiniService · 已安装服务"
    page.navigationItem.rightBarButtonItem = UIBarButtonItem(barButtonSystemItem: .close,
        target: self, action: #selector(closeExample))
    present(UINavigationController(rootViewController: page), animated: true)
    return true
  }

  @objc func closeExample() {
    example?.revoke()
    example?.navigationController?.dismiss(animated: true)
    example = nil
  }

  private var owner = "guest"
  private(set) var market = DeviceMarket()
  private var revoked = Set<String>()

  func changeOwner(_ next: String) {
    guard next != owner else { return }
    preferredMedia = nil
    owner = next
    market = DeviceMarket(owner: next)
    // Retire old handles before dropping the table, including tasks whose
    // native teardown will finish asynchronously after the account switch.
    for id in cards.keys where !revoked.contains(id) {
      nextSequence += 1
      event?(["id": id, "seq": nextSequence, "running": false, "firstScreen": false, "failed": false])
    }
    states.removeAll()
    revoked.formUnion(cards.keys)
    for id in Array(cards.keys) { end(id) }
  }
  var gameOwner: String {
    SHA256.hash(data: Data(owner.utf8)).map { String(format: "%02x", $0) }.joined()
  }

  func mediaFeatures(_ id: String) -> [String:Any]? {
    guard PHLynxController.hasLynx(),
          Bundle.main.url(forResource: "public_suffix", withExtension: "txt") != nil,
          let versions = PHLynxController.mediaFeatures() as? [String:Int] else { return nil }
    return market.mediaFeatures(id, versions: versions)
  }

  var catalog: [String] {
    market.catalog(hasLynx: PHLynxController.hasLynx()).filter {
      if DeviceMarket.isMedia($0) { return mediaFeatures($0) != nil }
      return !ReviewedApp.isTable($0) || PHHasVision()
    }
  }

  private let playerFocus = MediaRoute.Focus()
  private weak var preferredMedia: UIViewController? {
    didSet { if preferredMedia !== oldValue { playerFocus.invalidate() } }
  }
  private var mediaPages: [(String, PHLynxController)] {
    cards.keys.sorted().compactMap { id in
      guard DeviceMarket.isMedia(id), !closing.contains(id), !revoked.contains(id),
            let page = cards[id] as? PHLynxController else { return nil }
      return (id,page)
    }
  }

  func video(_ action: String, key: String, reply: @escaping ([String:Any]?) -> Void) {
    let routes = mediaPages.sorted { $0.1 === preferredMedia && $1.1 !== preferredMedia }.map { id, page in
      MediaRoute(current: { [weak self, weak page] in
        guard let self, let page else { return false }
        return self.cards[id] === page && !self.closing.contains(id) && !self.revoked.contains(id)
      }, video: { op, handle, done in
        done(page.videoAction(op,key:handle) as? [String:Any])
      }, permissions: { _, done in done(nil) })
    }
    let focused = mediaPages.contains { $0.1 === preferredMedia }
    MediaRoute.video(routes, action, key, focus: focused ? playerFocus : nil, reply: reply)
  }

  func grants() -> [[String: Any]] {
    mediaPages.compactMap { id, page in
      let grant = page.networkGrant()
      guard let handle = grant["grantId"] as? String,
            let origins = grant["origins"] as? [String], !origins.isEmpty else { return nil }
      return ["grantId": handle, "appId": id, "appName": market.title(id) ?? id,
              "group": "本页全部网络授权", "preview": true, "persist": false, "origins": origins]
    }
  }

  func revokeGrant(_ id: String) -> Bool {
    guard UUID(uuidString: id)?.uuidString == id else { return false }
    let matches = mediaPages.filter { $0.1.networkGrant()["grantId"] as? String == id }
    return matches.count == 1 && matches[0].1.revokeNetwork(id)
  }

  func attachHome(_ controller: UIViewController?) {
    home = controller
    delegate = self
    navigationBar.isTranslucent = false
    interactivePopGestureRecognizer?.isEnabled = false
    if let visible = topViewController, cards.values.contains(visible) { return }
    showHome()
  }

  var snapshot: [[String: Any]] { Array(states.values) }

  private func progressHandler(_ id: String, _ page: UIViewController) -> (String) -> Bool {
    { [weak self, weak page] frame in
      guard let self, let page, self.cards[id] === page, let instance = self.instances[id],
            !self.closing.contains(id), !self.revoked.contains(id),
            VisitProgressFrame.parse(frame) != nil else { return false }
      if self.rendered.contains(id), self.progressChanged?(id, instance, frame) != true { return false }
      self.progress[id] = frame
      return true
    }
  }

  private func renderedFrame(_ id: String, _ page: UIViewController?) {
    guard let page, cards[id] === page, !closing.contains(id), rendered.insert(id).inserted else { return }
    visit(id)
    _ = record(id)
  }

  private func record(_ id: String, failed: Bool = false) -> [String: Any] {
    nextSequence += 1
    let state: [String: Any] = ["id": id, "seq": nextSequence, "running": cards[id] != nil,
                               "firstScreen": rendered.contains(id), "failed": failed]
    states[id] = state
    event?(state)
    return state
  }

  func open(_ id: String, resume: String? = nil) -> [String: Any]? {
    let supported = catalog
    guard supported.contains(id), !closing.contains(id), presentedViewController == nil else { return nil }
    if resume != nil && (!ReviewedApp.isTable(id) || cards[id] != nil) { return nil }
    if let existing = cards[id] {
      showCard(existing)
      if rendered.contains(id) { visit(id) }
      return states[id]
    }
    // Validate every fresh launch even if Flutter already checked the package.
    guard let product = ReviewedApp.lookup(id) else { return nil }
    if product.engine != .Lynx, (try? market.verifyLaunch(id, catalog: supported)) != true { return nil }
    let controller: UIViewController
    switch product.engine {
    case .Phaser:
      guard let game = PHGameViewController(appID: id) else { return nil }
      game.managedByRuntime = true
      game.onProgress = progressHandler(id, game)
      game.onFirstFrame = { [weak self, weak game] in self?.renderedFrame(id, game) }
      game.onExit = { [weak self, weak game] message in
        guard let self, let game, self.cards[id] === game else { return }
        self.finished(id, failed: message != nil)
      }
      controller = game
    case .Godot:
      let pack = market.packages.appendingPathComponent(id).appendingPathComponent(product.files[0])
      guard #available(iOS 15.0, *),
            let game = PHOrbitController(engine: market.orbitEngine, package: pack) else { return nil }
      if let service = rigAgent {
        let instance = UUID().uuidString
        let owner = gameOwner
        game.onRig = { [weak self, weak service, weak game] raw, reply in
          guard let self, let game, let service, self.rigAgent === service, self.gameOwner == owner,
                self.cards[id] === game, !self.closing.contains(id), !self.revoked.contains(id)
          else { return reply(#"{"ok":false,"error":"closed"}"#) }
          service.request(raw,app:id,instance:instance,reply:reply)
        }
        game.onRigClose = { [weak service] in service?.close(instance) }
      }
      game.configureOwner(gameOwner, appID: id)
      game.receiveEngine(godotEngine?() ?? "local", weight: gameWeight?() ?? "")
      let channel = CompanionChannel()
      game.onCompanion = { [weak self, weak game] frame in
        guard let self, let game, self.cards[id] === game, let start = self.startCompanion else { return }
        channel.receive(frame, start: { request, reply in
          guard self.topViewController === game, UIApplication.shared.applicationState == .active else { return nil }
          return start(request, reply)
        }, send: { [weak game] reply in game?.receiveCompanion(reply) })
      }
      game.onProgress = progressHandler(id, game)
      game.onFirstFrame = { [weak self, weak game] in self?.renderedFrame(id, game) }
      game.onFailure = { [weak self, weak game] in
        guard let self, let game, self.cards[id] === game else { return }
        self.end(id, failed: true)
      }
      controller = game
    case .Web:
      let folder = market.packages.appendingPathComponent(id)
      let file = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("PHub/Web/\(owner)/\(id).json")
      let web = WebCard()
      web.session = PHWebSession(resources: folder, storage: file) { [weak self, weak web] line in
        guard let self, let web, self.cards[id] === web else { return }
        if line == "firstScreen" { self.renderedFrame(id, web) }
        if line.hasPrefix("error ") {
          self.failures.insert(id)
          DispatchQueue.main.async { [weak self, weak web] in
            guard let self, let web, self.cards[id] === web else { return }
            self.end(id, failed: true)
          }
        }
      }
      web.session.onProgress = progressHandler(id, web)
      do {
        if let file = try market.webUpdate(id, catalog: supported),
           !web.session.acceptApprovedDocument(file) { return nil }
      } catch { return nil }
      controller = web
    case .Lynx:
      let folder = market.packages.appendingPathComponent(id)
      guard let data = try? market.launchTemplate(id, catalog: supported),
            let raw = try? Data(contentsOf: folder.appendingPathComponent("app.json")),
            let manifest = try? JSONSerialization.jsonObject(with: raw) as? [String: Any],
            let lynx = PHLynxController(template: data, manifest: manifest, account: gameOwner,
                                        appID: id, hosts: product.role == .media ?
                                          Set(manifest["networkHosts"] as? [String] ?? []) : [], preview: true) else { return nil }
      if product.role == .companion {
        let channel = CompanionChannel()
        lynx.onCompanion = { [weak self, weak lynx] frame in
          guard let self, let lynx, self.cards[id] === lynx, let start = self.startCompanion else { return }
          channel.receive(frame, start: { request, reply in
            guard self.topViewController === lynx, UIApplication.shared.applicationState == .active else { return nil }
            return start(request, reply)
          }, send: { [weak lynx] reply in lynx?.receiveCompanion(reply) })
        }
      }
      if ReviewedApp.isTable(id) { configureCoach?(id,lynx) }
      if let resume, !lynx.selectResume(resume) { return nil }
      configureStudio(lynx)
      lynx.onProgress = progressHandler(id, lynx)
      lynx.onFirstFrame = { [weak self, weak lynx] in self?.renderedFrame(id, lynx) }
      controller = lynx
    }
    instances[id] = UUID().uuidString
    cards[id] = controller
    if let lynx = controller as? PHLynxController { loadBackground(id, lynx) }
    controller.title = market.title(id)
    controller.navigationItem.leftBarButtonItem = UIBarButtonItem(title: "主页", style: .plain, target: self, action: #selector(showHome))
    controller.navigationItem.rightBarButtonItems = [
      UIBarButtonItem(barButtonSystemItem: .close, target: self, action: #selector(closeCurrent)),
      UIBarButtonItem(title: "任务", style: .plain, target: self, action: #selector(showTasks))
    ]
    if let lynx = controller as? PHLynxController, DeviceMarket.storageIDs.contains(id) || PHHasVision() || (PHHasRig() && ReviewedApp.lookup(id)?.role == .companion) {
      controller.navigationItem.rightBarButtonItems?.append(
        UIBarButtonItem(title: "撤权", style: .plain, target: lynx, action: #selector(PHLynxController.pauseAgent)))
    }
    if #available(iOS 15.0, *), let game = controller as? PHOrbitController {
      controller.navigationItem.rightBarButtonItems?.append(UIBarButtonItem(title:"本局助手",style:.plain,
          target:game,action:#selector(PHOrbitController.showGameControls)))
    }
    showCard(controller)
    DispatchQueue.main.asyncAfter(deadline: .now() + 30) { [weak self, weak controller] in
      guard let self, let controller, self.cards[id] === controller,
            self.topViewController === controller, !self.rendered.contains(id),
            UIApplication.shared.applicationState == .active else { return }
      self.end(id, failed: true)
    }
    return record(id)
  }

  func focus(_ id: String, sequence: Int64) -> [String: Any]? {
    guard let state = states[id], state["seq"] as? Int64 == sequence,
          let page = cards[id], !closing.contains(id), presentedViewController == nil else { return nil }
    showCard(page)
    if rendered.contains(id) { visit(id) }
    return state
  }

  func close(_ id: String, sequence: Int64) -> Bool {
    guard states[id]?["seq"] as? Int64 == sequence, cards[id] != nil, !closing.contains(id) else { return false }
    end(id)
    return true
  }

  private func end(_ id: String, failed: Bool = false) {
    guard let page = cards[id], closing.insert(id).inserted else { return }
    if failed { failures.insert(id) }
    if topViewController === page { showHome() }
    if let game = page as? PHGameViewController {
      game.closeGame()
    } else if let web = page as? WebCard {
      web.session.close { [weak self] in
        DispatchQueue.main.async { self?.finished(id, failed: failed) }
      }
    } else {
      if #available(iOS 15.0, *) { (page as? PHOrbitController)?.closeGame() }
      (page as? PHLynxController)?.revoke()
      finished(id, failed: failed)
    }
  }

  private func finished(_ id: String, failed: Bool) {
    if topViewController === cards[id] { showHome() }
    instances[id] = nil
    progress[id] = nil
    rendered.remove(id)
    cards[id] = nil
    closing.remove(id)
    let didFail = failures.remove(id) != nil
    if revoked.remove(id) == nil { _ = record(id, failed: failed || didFail) }
  }

  private func showCard(_ page: UIViewController) {
    if mediaPages.contains(where: { $0.1 === page }) { preferredMedia = page }
    if topViewController === page && detachOverlay != nil { return }
    detachOverlay?()
    detachOverlay = nil
    setNavigationBarHidden(false, animated: false)
    setViewControllers([page], animated: false)
    guard let id = cards.first(where: { $0.value === page })?.key,
          let session = instances[id] else { return }
    var actions: [[String: Any]] = [
      ["id": "home", "label": "主页", "group": 1],
      ["id": "tasks", "label": "任务", "group": 1],
    ]
    let mayRevoke = page is PHLynxController && (DeviceMarket.storageIDs.contains(id) || PHHasVision() || (PHHasRig() && ReviewedApp.lookup(id)?.role == .companion))
    if mayRevoke { actions.append(["id": "revoke", "label": "撤权", "group": 1]) }
    if #available(iOS 15.0, *), page is PHOrbitController {
      actions.append(["id":"gameControls","label":"本局助手","group":1])
    }
    detachOverlay = attachOverlay?(page, id, session, actions) { [weak self, weak page] action in
      guard let self, let page, self.topViewController === page, self.instances[id] == session else { return }
      switch action {
      case "home": self.showHome()
      case "tasks": self.showTasks()
      case "close": self.closeCurrent()
      case "gameControls":
        if #available(iOS 15.0, *) { (page as? PHOrbitController)?.showGameControls() }
      case "revoke" where mayRevoke: (page as? PHLynxController)?.pauseAgent()
      default: break
      }
    }
    if detachOverlay != nil { setNavigationBarHidden(true, animated: false) }
  }

  @objc private func showHome() {
    detachOverlay?()
    detachOverlay = nil
    if let home {
      setNavigationBarHidden(true, animated: false)
      setViewControllers([home], animated: false)
    } else {
      let fallback = UIViewController()
      fallback.view.backgroundColor = .systemBackground
      fallback.title = "PHub"
      showCard(fallback)
    }
  }

  @objc private func closeCurrent() {
    if let id = cards.first(where: { $0.value === topViewController })?.key { end(id) }
  }

  @objc func showTasks() {
    guard home != nil, let tasksRequested else { return }
    showHome()
    tasksRequested()
  }
}

private final class WebCard: UIViewController {
  var session: PHWebSession!
  override func loadView() { view = session.view }
  override func viewDidLoad() {
    super.viewDidLoad()
    let center = NotificationCenter.default
    center.addObserver(self, selector: #selector(pause), name: UIApplication.willResignActiveNotification, object: nil)
    center.addObserver(self, selector: #selector(resume), name: UIApplication.didBecomeActiveNotification, object: nil)
  }
  private var mounted = false
  override func viewDidAppear(_ animated: Bool) {
    super.viewDidAppear(animated)
    if !mounted { mounted = true; session.mount() }
    resume()
  }
  override func viewWillDisappear(_ animated: Bool) { super.viewWillDisappear(animated); pause() }
  @objc private func pause() { session.visibility(false) }
  @objc private func resume() {
    if viewIfLoaded?.window != nil && UIApplication.shared.applicationState == .active { session.visibility(true) }
  }
}
