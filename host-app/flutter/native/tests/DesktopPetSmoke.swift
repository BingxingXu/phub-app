import Cocoa

// Run as a standalone AppKit application on a logged-in Mac with desktop-pet.png bundled.
@main
struct DesktopPetSmoke {
  static func main() throws {
    let app = NSApplication.shared
    app.setActivationPolicy(.accessory)
    app.mainMenu = NSMenu()
    app.mainMenu?.addItem(NSMenuItem())
    app.finishLaunching()
    let name = "phub-pet-test-" + UUID().uuidString
    let defaults = UserDefaults(suiteName: name)!
    defer { defaults.removePersistentDomain(forName: name) }
    let pet = DesktopPet(defaults: defaults)
    pet.install()
    precondition(!pet.visible)
    let menu = pet.makeMenu()
    menu.performActionForItem(at: 0)
    func wait() { RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.45)) }
    wait()
    func panel() -> NSPanel {
      app.windows.compactMap { $0 as? NSPanel }.first { $0.isVisible && $0.level == .floating }!
    }
    let first = panel()
    let origin = first.frame.origin
    let canvas = first.contentView!
    precondition(pet.visible && first.isOnActiveSpace && !first.isOpaque && !first.canBecomeKey)
    menu.performActionForItem(at: 0)
    precondition(panel() === first)
    func capture() -> Data {
      let bitmap = canvas.bitmapImageRepForCachingDisplay(in: canvas.bounds)!
      canvas.cacheDisplay(in: canvas.bounds, to: bitmap)
      precondition(bitmap.colorAt(x: 0, y: 0)!.alphaComponent == 0)
      precondition(bitmap.colorAt(x: bitmap.pixelsWide/2, y: bitmap.pixelsHigh/3)!.alphaComponent > 0.5)
      return bitmap.representation(using: .png, properties: [:])!
    }
    let initial = capture()
    func mouse(_ type: NSEvent.EventType, _ x: CGFloat, _ y: CGFloat) -> NSEvent {
      NSEvent.mouseEvent(with: type, location: NSPoint(x:x,y:y), modifierFlags: [],
        timestamp: ProcessInfo.processInfo.systemUptime, windowNumber: first.windowNumber,
        context: nil, eventNumber: 1, clickCount: 1, pressure: 1)!
    }
    canvas.mouseDown(with: mouse(.leftMouseDown,64,150))
    canvas.mouseDragged(with: mouse(.leftMouseDragged,16,198))
    canvas.mouseUp(with: mouse(.leftMouseUp,64,150))
    let moved = first.frame.origin
    precondition(moved != origin)
    wait()
    let next = capture()
    if !NSWorkspace.shared.accessibilityDisplayShouldReduceMotion { precondition(initial != next) }
    if let output = CommandLine.arguments.dropFirst().first { try next.write(to: URL(fileURLWithPath:output)) }
    menu.performActionForItem(at: 1)
    precondition(!pet.visible)
    pet.command("show")
    wait()
    precondition(panel().frame.origin == moved)
    pet.command("reset")
    precondition(panel().frame.origin == origin)
    pet.command("hide")
    precondition(!pet.visible)
    print("PASS menu, single floating panel, transparency, animation, drag, restore, reset, hide")
  }
}
