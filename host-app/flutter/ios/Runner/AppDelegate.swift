import Flutter
import UIKit

@MainActor
private func installTheme(_ messenger: FlutterBinaryMessenger, view: UIView) {
  let channel = FlutterMethodChannel(name: "phub/theme", binaryMessenger: messenger)
  channel.setMethodCallHandler { [weak view] call, result in
    guard call.method == "read" else { return result(FlutterMethodNotImplemented) }
    let tint = view?.tintColor ?? UIColor.systemBlue
    func argb(_ style: UIUserInterfaceStyle) -> Int {
      let color = tint.resolvedColor(with: UITraitCollection(userInterfaceStyle: style))
      var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
      guard color.getRed(&r, green: &g, blue: &b, alpha: &a) else { return 0xff007aff }
      return 0xff000000 | (Int((r * 255).rounded()) << 16)
        | (Int((g * 255).rounded()) << 8) | Int((b * 255).rounded())
    }
    result(["light": argb(.light), "dark": argb(.dark),
            "appearance": HostPreferences.value("profile.appearance")] as [String: Any])
  }
}

@main
@objc class AppDelegate: FlutterAppDelegate, FlutterImplicitEngineDelegate {
  func didInitializeImplicitFlutterEngine(_ engineBridge: FlutterImplicitEngineBridge) {
    GeneratedPluginRegistrant.register(with: engineBridge.pluginRegistry)
  }
}

class SceneDelegate: FlutterSceneDelegate {
  private var runtimeChannel: FlutterMethodChannel?
  private var businessChannel: FlutterMethodChannel?
  private let nativeRoot = RuntimeHost()
  private let business = DeviceBusiness()

  override func scene(
    _ scene: UIScene,
    willConnectTo session: UISceneSession,
    options connectionOptions: UIScene.ConnectionOptions
  ) {
    // Let Flutter register the storyboard engine before RuntimeHost replaces the root.
    super.scene(scene, willConnectTo: session, options: connectionOptions)
    if let host = window?.rootViewController as? FlutterViewController {
      installTheme(host.binaryMessenger, view: host.view)
      let runtime = FlutterMethodChannel(name: "phub/ios-runtime/v1", binaryMessenger: host.binaryMessenger)
      let account = FlutterMethodChannel(name: "phub/business/v1", binaryMessenger: host.binaryMessenger)
      runtimeChannel = runtime
      businessChannel = account
      let studio = FlutterMethodChannel(name: "phub/image-studio/v1", binaryMessenger: host.binaryMessenger)
      nativeRoot.openStudio = { raw, answer in
        studio.invokeMethod("open", arguments: raw) { answer($0 as? Bool ?? false) }
      }
      nativeRoot.attachOverlay = { [weak self] page, id, session, actions, command in
        guard let overlay = PageOverlay(page, session: session, actions: actions, avatar: {
          self?.business.runtimeAvatar(id)
        }, command: command) else { return nil }
        return { overlay.detach() }
      }
      nativeRoot.rigAgent = business.rigChannel(host.binaryMessenger)
      business.presenter = host
      business.runtime = nativeRoot
      business.stateChanged = { [weak account] in account?.invokeMethod("stateChanged", arguments: nil) }
      nativeRoot.tasksRequested = { [weak self, weak account] in
        guard let self else { return }
        account?.invokeMethod("showTasks", arguments: ["scope": self.business.scope])
      }
      business.delta = { [weak account] in account?.invokeMethod("delta", arguments: $0) }
      business.scoreChanged = { [weak account] in account?.invokeMethod("scoreChanged", arguments: $0) }
      nativeRoot.event = { [weak runtime, weak self] state in
        if state["running"] as? Bool == true { self?.business.suspendService() }
        runtime?.invokeMethod("state", arguments: state)
      }
      runtime.setMethodCallHandler { [weak self] call, result in
        guard let self else { return result(FlutterError(code: "unavailable", message: nil, details: nil)) }
        AppDelegate.handleRuntime(call, root: self.nativeRoot, result: result)
      }
      account.setMethodCallHandler { [weak self] call, result in
        guard let self else { return result(FlutterError(code: "unavailable", message: nil, details: nil)) }
        self.business.handle(call, catalog: self.nativeRoot.catalog, reply: result)
      }
      window?.rootViewController = nativeRoot
      nativeRoot.attachHome(host)
    }
  }

  override func sceneDidEnterBackground(_ scene: UIScene) {
    business.cancel()
    super.sceneDidEnterBackground(scene)
  }
}

extension AppDelegate {
  static func handleRuntime(_ call: FlutterMethodCall, root: RuntimeHost, result: @escaping FlutterResult) {
    if call.method == "catalog" { return result(root.catalog) }
    if call.method == "mediaFeatures" {
      if let args = call.arguments as? [String:Any], let id = args["id"] as? String {
        return result(root.mediaFeatures(id))
      }
      // Old Flutter clients only support a single media package.
      let ids = root.catalog.filter(DeviceMarket.isMedia)
      return result(call.arguments == nil && ids.count == 1 ? root.mediaFeatures(ids[0]) : nil)
    }
    if call.method == "grants" { return result(root.grants()) }
    if call.method == "revoke" {
      guard let args = call.arguments as? [String: Any], args.count == 1, let id = args["grantId"] as? String
      else { return result(FlutterError(code: "invalid", message: nil, details: nil)) }
      return result(root.revokeGrant(id))
    }
    if call.method == "snapshot" { return result(root.snapshot) }
    guard let args = call.arguments as? [String: Any], let id = args["id"] as? String,
          args.count == (call.method == "close" || call.method == "focus" ? 2 : 1) else {
      return result(FlutterError(code: "invalid", message: nil, details: nil))
    }
    switch call.method {
    case "open":
      guard let state = root.open(id) else {
        return result(FlutterError(code: "unavailable", message: nil, details: nil))
      }
      result(state)
    case "focus":
      guard let seq = args["seq"] as? Int64, let state = root.focus(id, sequence: seq) else {
        return result(FlutterError(code: "stale_session", message: nil, details: nil))
      }
      result(state)
    case "close":
      guard let seq = args["seq"] as? Int64, root.close(id, sequence: seq) else {
        return result(FlutterError(code: "stale_session", message: nil, details: nil))
      }
      result(nil)
    default: result(FlutterMethodNotImplemented)
    }
  }
}

/// Restrict UIKit hit testing to the controls and the visible pixels of the character.
/// UIKit keeps the selected responder for the rest of each touch.
@MainActor
private final class OverlayHitView: UIView {
  var boxes = [CGFloat]()
  var maskBytes = Data()
  var modal = false
  var hasAvatar = false

  override func point(inside point: CGPoint, with event: UIEvent?) -> Bool {
    if modal { return true }
    guard boxes.count.isMultiple(of: 4) else { return false }
    for i in stride(from: 0, to: boxes.count, by: 4) {
      let rect = CGRect(x: boxes[i], y: boxes[i+1], width: boxes[i+2], height: boxes[i+3])
      guard rect.contains(point), rect.width > 0, rect.height > 0 else { continue }
      if !hasAvatar || i != boxes.count - 4 { return true }
      let rows = maskBytes.count / 64
      let col = Int((point.x - rect.minX) * 64 / rect.width)
      let row = Int((point.y - rect.minY) * CGFloat(rows) / rect.height)
      return row < rows && col < 64 && maskBytes[row * 64 + col] > 24
    }
    return false
  }
}

@MainActor
private final class PageOverlay {
  private let engine = FlutterEngine(name: "phub-runtime-overlay")
  private let gate = OverlayHitView()
  private var controller: FlutterViewController?
  private var channel: FlutterMethodChannel?

  init?(_ page: UIViewController, session: String, actions: [[String: Any]],
        avatar: @escaping () -> [String: Any]?, command: @escaping (String) -> Void) {
    guard engine.run(withEntrypoint: "runtimeOverlayMain") else { return nil }
    installTheme(engine.binaryMessenger, view: page.view)
    let channel = FlutterMethodChannel(name: "phub/runtime-overlay", binaryMessenger: engine.binaryMessenger)
    self.channel = channel
    channel.setMethodCallHandler { [weak self, weak page] call, result in
      guard let self, let page, self.channel != nil else { return result(nil) }
      switch call.method {
      case "ready":
        self.channel?.invokeMethod("state", arguments: [
          "title": page.title ?? "PHub", "session": session, "actions": actions
        ])
      case "layout":
        guard let data = call.arguments as? [String: Any], let values = data["boxes"] as? [Double],
              values.count <= 12, values.allSatisfy({ $0.isFinite }) else { return result(nil) }
        self.gate.boxes = values.map { CGFloat($0) }
        self.gate.modal = data["modal"] as? Bool == true
        self.gate.hasAvatar = data["avatar"] as? Bool == true
        if !self.gate.hasAvatar { self.gate.maskBytes.removeAll() }
      case "mask":
        if self.gate.hasAvatar, let data = call.arguments as? FlutterStandardTypedData {
          self.gate.maskBytes = data.data
        }
      case "avatar":
        if call.arguments as? Bool == true { return result(avatar()) }
        guard let url = Bundle.main.url(forResource: "desktop-pet", withExtension: "png"),
              let bytes = try? Data(contentsOf: url, options: .mappedIfSafe) else { return result(nil) }
        return result(["idle": FlutterStandardTypedData(bytes: bytes)])
      case "home", "tasks", "revoke", "close":
        result(nil)
        DispatchQueue.main.async { command(call.method) }
        return
      default: return result(FlutterMethodNotImplemented)
      }
      result(nil)
    }
    let flutter = FlutterViewController(engine: engine, nibName: nil, bundle: nil)
    controller = flutter
    flutter.isViewOpaque = false
    page.addChild(flutter)
    gate.frame = page.view.bounds
    gate.autoresizingMask = [.flexibleWidth, .flexibleHeight]
    gate.backgroundColor = .clear
    page.view.addSubview(gate)
    flutter.view.frame = gate.bounds
    flutter.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
    flutter.view.backgroundColor = .clear
    gate.addSubview(flutter.view)
    flutter.didMove(toParent: page)
  }

  func detach() {
    channel?.setMethodCallHandler(nil)
    channel = nil
    controller?.willMove(toParent: nil)
    controller?.view.removeFromSuperview()
    controller?.removeFromParent()
    controller = nil
    gate.removeFromSuperview()
    engine.destroyContext()
  }
}
