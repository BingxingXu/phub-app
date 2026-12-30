import Cocoa
import FlutterMacOS

class MainFlutterWindow: NSWindow {
  private var business: MacBusiness?
  private var theme: FlutterMethodChannel?

  @objc private func accentChanged(_ notification: Notification) {
    theme?.invokeMethod("changed", arguments: nil)
  }

  override func awakeFromNib() {
    isReleasedWhenClosed = false
    AppDelegate.home = self
    let controller = FlutterViewController()
    contentViewController = controller
    setContentSize(NSSize(width: 840, height: 572))
    contentMinSize = NSSize(width: 670, height: 490)
    center()
    RegisterGeneratedPlugins(registry: controller)
    let studio = FlutterMethodChannel(name: "phub/image-studio/v1", binaryMessenger: controller.engine.binaryMessenger)
    AppDelegate.runtimes.onStudio = { [weak self] raw in
      guard let self else { return }
      self.makeKeyAndOrderFront(nil)
      NSApp.activate(ignoringOtherApps: true)
      studio.invokeMethod("open", arguments: raw)
    }
    theme = FlutterMethodChannel(name: "phub/theme", binaryMessenger: controller.engine.binaryMessenger)
    theme?.setMethodCallHandler { call, result in
      guard call.method == "read" else { return result(FlutterMethodNotImplemented) }
      guard let color = NSColor.controlAccentColor.usingColorSpace(.sRGB) else { return result(nil) }
      let rgb = (Int((color.redComponent * 255).rounded()) << 16)
        | (Int((color.greenComponent * 255).rounded()) << 8)
        | Int((color.blueComponent * 255).rounded())
      result(["light": 0xff000000 | rgb, "dark": 0xff000000 | rgb])
    }
    NotificationCenter.default.addObserver(self, selector: #selector(accentChanged(_:)),
      name: NSColor.systemColorsDidChangeNotification, object: nil)
    business = MacBusiness(window: self, messenger: controller.engine.binaryMessenger)
    super.awakeFromNib()
  }
}
