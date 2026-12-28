import Cocoa
import FlutterMacOS

@main
class AppDelegate: FlutterAppDelegate {
  static let runtimes = RuntimeManager(contents: Bundle.main.bundleURL.appendingPathComponent("Contents"))
  static var home: MainFlutterWindow?
  private var quitting = false
  private let desktopPet = DesktopPet()

  override func applicationDidFinishLaunching(_ notification: Notification) {
    super.applicationDidFinishLaunching(notification)
    Self.runtimes.onPet = { [weak self] action in self?.desktopPet.command(action) }
    desktopPet.install()
  }

  @IBAction func showDesktopPet(_ sender: Any?) { desktopPet.show() }
  @IBAction func hideDesktopPet(_ sender: Any?) { desktopPet.hide() }
  @IBAction func resetDesktopPet(_ sender: Any?) { desktopPet.reset() }

  override init() {
    super.init()
    signal(SIGPIPE, SIG_IGN)
  }

  override func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
    !Self.runtimes.hasActive && !desktopPet.visible
  }

  override func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
    guard !quitting, let home = Self.home else { return false }
    if home.isMiniaturized { home.deminiaturize(nil) }
    home.makeKeyAndOrderFront(nil)
    return false
  }

  override func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
    if quitting { return .terminateLater }
    quitting = true
    Self.runtimes.shutdown()
    guard !Self.runtimes.allReaped else { return .terminateNow }
    // AppKit can enter a nested modal run loop here, including when quit
    // originated on the main dispatch queue. The timer must run in that mode.
    let deadline = ProcessInfo.processInfo.systemUptime + 6
    let poll = Timer(timeInterval: 0.05, repeats: true) { timer in
      if Self.runtimes.allReaped || ProcessInfo.processInfo.systemUptime >= deadline {
        timer.invalidate()
        sender.reply(toApplicationShouldTerminate: true)
      }
    }
    RunLoop.main.add(poll, forMode: .modalPanel)
    RunLoop.main.add(poll, forMode: .common)
    return .terminateLater
  }

  override func applicationSupportsSecureRestorableState(_ app: NSApplication) -> Bool {
    true
  }
}
