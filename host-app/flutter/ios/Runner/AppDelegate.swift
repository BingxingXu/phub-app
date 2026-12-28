import Flutter
import UIKit

@main
@objc class AppDelegate: FlutterAppDelegate {
  private var runtimeChannel: FlutterMethodChannel?
  private var businessChannel: FlutterMethodChannel?
  private let nativeRoot = RuntimeHost()
  private let business = DeviceBusiness()

  override func application(
    _ application: UIApplication,
    didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
  ) -> Bool {
    GeneratedPluginRegistrant.register(with: self)
    let launched = super.application(application, didFinishLaunchingWithOptions: launchOptions)
    if let host = window?.rootViewController as? FlutterViewController {
      let runtime = FlutterMethodChannel(name: "phub/ios-runtime/v1", binaryMessenger: host.binaryMessenger)
      let account = FlutterMethodChannel(name: "phub/business/v1", binaryMessenger: host.binaryMessenger)
      runtimeChannel = runtime
      businessChannel = account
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
        Self.handleRuntime(call, root: self.nativeRoot, result: result)
      }
      account.setMethodCallHandler { [weak self] call, result in
        guard let self else { return result(FlutterError(code: "unavailable", message: nil, details: nil)) }
        self.business.handle(call, catalog: self.nativeRoot.catalog, reply: result)
      }
      window?.rootViewController = nativeRoot
      nativeRoot.attachHome(host)
    }
    return launched
  }

  override func applicationDidEnterBackground(_ application: UIApplication) {
    business.cancel()
    super.applicationDidEnterBackground(application)
  }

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
