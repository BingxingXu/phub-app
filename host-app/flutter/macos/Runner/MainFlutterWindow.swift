import Cocoa
import FlutterMacOS

class MainFlutterWindow: NSWindow {
  private var business: MacBusiness?

  override func awakeFromNib() {
    isReleasedWhenClosed = false
    AppDelegate.home = self
    let controller = FlutterViewController()
    contentViewController = controller
    setContentSize(NSSize(width: 840, height: 572))
    contentMinSize = NSSize(width: 670, height: 490)
    center()
    RegisterGeneratedPlugins(registry: controller)
    business = MacBusiness(window: self, messenger: controller.engine.binaryMessenger)
    super.awakeFromNib()
  }
}
