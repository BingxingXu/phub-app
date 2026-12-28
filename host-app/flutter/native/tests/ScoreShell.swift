// Appended only to the disposable test build's MainFlutterWindow.swift.
// The normal business channel, foreground checks and Rig helper stay intact.
extension MainFlutterWindow {
  static let testHistory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)

  func attachScoreTest(_ messenger: FlutterBinaryMessenger) {
    precondition(Bundle.main.bundleIdentifier == "com.mydeepdesign.phub.test.scoreshell")
    let driver = FlutterMethodChannel(name: "phub/test/score", binaryMessenger: messenger)
    var watchedMenu: NSObjectProtocol?
    var watchedPopover: NSObjectProtocol?
    var cancelled = false
    driver.setMethodCallHandler { call, reply in
      switch call.method {
      case "watchShare":
        watchedPopover = NotificationCenter.default.addObserver(forName: NSPopover.didShowNotification,
                                                                 object: nil, queue: .main) { note in
          guard let popover = note.object as? NSPopover else { return }
          popover.close()
          cancelled = true
        }
        watchedMenu = NotificationCenter.default.addObserver(forName: NSMenu.didBeginTrackingNotification,
                                                              object: nil, queue: .main) { note in
          guard let menu = note.object as? NSMenu else { return }
          menu.cancelTracking()
          cancelled = true
        }
        reply(nil)
      case "didShareMenu":
        if let token = watchedMenu { NotificationCenter.default.removeObserver(token) }
        if let token = watchedPopover { NotificationCenter.default.removeObserver(token) }
        if !cancelled { print("Visible test window classes", NSApp.windows.filter { $0.isVisible }.map { String(describing: type(of: $0)) }) }
        reply(cancelled)
      default: reply(FlutterMethodNotImplemented)
      }
    }
    DispatchQueue.main.async {
      self.makeKeyAndOrderFront(nil)
      NSApp.activate(ignoringOtherApps: true)
    }
    DispatchQueue.main.asyncAfter(deadline: .now() + 100) { exit(2) }
  }
}
