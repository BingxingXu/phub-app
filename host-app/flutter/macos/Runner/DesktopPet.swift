import Cocoa

/// Owned by the desktop application, never by a runtime session.
final class DesktopPet: NSObject {
  private let defaults: UserDefaults
  private var panel: NSPanel?
  private var timer: Timer?
  private var status: NSStatusItem?
  private let key = "phub.desktopPet."
  private var observers: [NSObjectProtocol] = []
  var visible: Bool { panel?.isVisible == true }

  init(defaults: UserDefaults = .standard) {
    self.defaults = defaults
    super.init()
  }

  func install() {
    if defaults.bool(forKey: key + "enabled") { show() }
  }

  func makeMenu() -> NSMenu {
    let menu = NSMenu(title: "角色陪伴")
    for (title, action) in [("显示桌宠", #selector(show)), ("隐藏桌宠", #selector(hide)), ("重置桌宠位置", #selector(reset))] {
      menu.addItem(withTitle: title, action: action, keyEquivalent: "").target = self
    }
    return menu
  }

  func command(_ action: String) {
    switch action {
    case "show": show()
    case "hide": hide()
    case "reset": reset()
    default: break
    }
  }

  @objc func show() {
    if let panel { panel.orderFrontRegardless(); return }
    guard let image = NSImage(named: "desktop-pet"),
          let sheet = image.cgImage(forProposedRect: nil, context: nil, hints: nil),
          let screen = NSScreen.main else { return }
    let size = NSSize(width: 128, height: 256)
    let window = NSPanel(contentRect: NSRect(origin: .zero, size: size),
      styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: false)
    window.isOpaque = false
    window.hasShadow = false
    window.isReleasedWhenClosed = false
    window.hidesOnDeactivate = false
    window.isMovableByWindowBackground = false
    window.backgroundColor = .clear
    window.level = .floating
    window.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .ignoresCycle]
    let pet = PetCanvas(frame: NSRect(origin: .zero, size: size), sheet: sheet)
    pet.menu = makeMenu()
    window.contentView = pet
    window.ignoresMouseEvents = true
    panel = window
    if let saved = defaults.string(forKey: key + "origin") {
      window.setFrameOrigin(NSPointFromString(saved))
    }
    if defaults.string(forKey: key + "origin") == nil || !onScreen(window) { place(window, screen) }
    observers.append(NotificationCenter.default.addObserver(
      forName: NSApplication.didChangeScreenParametersNotification, object: nil, queue: .main
    ) { [weak self, weak window] _ in
      if let self, let window, !self.onScreen(window), let display = NSScreen.main { self.place(window, display) }
    })
    pet.moved = { [weak self, weak window] in
      if let self, let window {
        if !self.onScreen(window), let display = NSScreen.main { self.place(window, display) }
        self.defaults.set(NSStringFromPoint(window.frame.origin), forKey: self.key + "origin")
      }
    }
    let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
    item.button?.image = NSImage(systemSymbolName: "pawprint.fill", accessibilityDescription: "角色陪伴")
    item.menu = makeMenu()
    status = item
    window.orderFrontRegardless()
    defaults.set(true, forKey: key + "enabled")
    let clock = Timer(timeInterval: 1.0 / 30, repeats: true) { [weak pet] _ in pet?.updateFrame() }
    RunLoop.main.add(clock, forMode: .common)
    timer = clock
  }

  private func onScreen(_ window: NSPanel) -> Bool {
    NSScreen.screens.contains { $0.visibleFrame.contains(window.frame.insetBy(dx: 18, dy: 16)) }
  }

  private func place(_ window: NSPanel, _ screen: NSScreen) {
    let area = screen.visibleFrame
    window.setFrameOrigin(NSPoint(x: area.maxX - window.frame.width - 24, y: area.minY + 24))
  }

  @objc func reset() {
    defaults.removeObject(forKey: key + "origin")
    show()
    if let panel, let screen = NSScreen.main { place(panel, screen) }
  }

  @objc func hide() {
    defaults.set(false, forKey: key + "enabled")
    timer?.invalidate()
    timer = nil
    observers.forEach { NotificationCenter.default.removeObserver($0) }
    observers.removeAll()
    panel?.orderOut(nil)
    panel = nil
    if let status { NSStatusBar.system.removeStatusItem(status) }
    status = nil
  }
}

private final class PetCanvas: NSView {
  private let sheet: CGImage
  private let alpha: NSBitmapImageRep
  private var index = -1
  private var grab: NSPoint?
  var moved: (() -> Void)?
  init(frame: NSRect, sheet: CGImage) {
    self.sheet = sheet
    alpha = NSBitmapImageRep(cgImage: sheet)
    super.init(frame: frame)
    updateFrame()
  }
  required init?(coder: NSCoder) { nil }
  override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }
  override func mouseDown(with event: NSEvent) {
    grab = event.locationInWindow
  }
  override func mouseDragged(with event: NSEvent) {
    guard let window, let grab else { return }
    let cursor = window.convertPoint(toScreen: event.locationInWindow)
    window.setFrameOrigin(NSPoint(x: cursor.x - grab.x, y: cursor.y - grab.y))
  }
  override func mouseUp(with event: NSEvent) {
    grab = nil
    moved?()
  }
  func updateFrame() {
    let cycle = NSWorkspace.shared.accessibilityDisplayShouldReduceMotion ? 0 :
      Int(ProcessInfo.processInfo.systemUptime * 10) % 62
    let next = min(cycle, 62 - cycle)
    if index != next { index = next; needsDisplay = true }
    guard let window, grab == nil else { return }
    let point = convert(window.mouseLocationOutsideOfEventStream, from: nil)
    let x = index % 8 * 224 + min(223, max(0, Int(point.x / bounds.width * 224)))
    let y = index / 8 * 448 + min(447, max(0, Int((1 - point.y / bounds.height) * 448)))
    let pass = !bounds.contains(point) || (alpha.colorAt(x: x, y: y)?.alphaComponent ?? 0) < 0.12
    if window.ignoresMouseEvents != pass { window.ignoresMouseEvents = pass }
  }
  override func draw(_ dirtyRect: NSRect) {
    let region = CGRect(x: index % 8 * 224, y: index / 8 * 448, width: 224, height: 448)
    guard let frame = sheet.cropping(to: region), let context = NSGraphicsContext.current?.cgContext else { return }
    context.clear(bounds)
    context.draw(frame, in: bounds)
  }
}
