// Appended only in check-runtime-shell.sh. The production bundle has no test channel.
extension MainFlutterWindow {
  func attachRuntimeTest(_ messenger: FlutterBinaryMessenger) {
    precondition(Bundle.main.bundleIdentifier == "com.mydeepdesign.phub.test.runtimeshell")
    let driver = FlutterMethodChannel(name: "phub/test/lifecycle", binaryMessenger: messenger)
    driver.setMethodCallHandler { [weak self] call, reply in
      guard let home = self else { return reply(FlutterMethodNotImplemented) }
      switch call.method {
      case "closeHome":
        home.performClose(nil)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) {
          reply(!home.isVisible && AppDelegate.runtimes.hasActive)
        }
      case "reopen":
        guard let delegate = NSApp.delegate as? AppDelegate else { return reply(false) }
        _ = delegate.applicationShouldHandleReopen(NSApp, hasVisibleWindows: false)
        NSApp.activate(ignoringOtherApps: true)
        reply(home.isVisible)
      case "quit":
        reply(true)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { NSApp.terminate(nil) }
      default: reply(FlutterMethodNotImplemented)
      }
    }
    DispatchQueue.global().asyncAfter(deadline: .now() + 110) { exit(2) }
  }
}
