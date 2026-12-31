import AVFoundation
import AVKit
#if os(macOS)
  import AppKit
#else
  import UIKit

  /// A child AVPlayerViewController keeps the role switcher outside AVKit's gesture handling.
  private final class MediaScreen: UIViewController {
    var onDismiss: (() -> Void)?
    override func viewDidDisappear(_ animated: Bool) {
      super.viewDidDisappear(animated)
      if isBeingDismissed || presentingViewController == nil { onDismiss?() }
    }
  }
#endif

final class AppleMediaPlayer: NSObject {
  typealias Row = [String: Any]
  typealias Authorization = () -> (roles: [MacRole], endpoint: VideoEndpoint?)?
  private let authorize: Authorization
  private let player: AVPlayer
  private let notes: VideoNotes?
  private var search: RigSearch?
  private let timeline: MediaTimeline
  private var job: VideoPreparation?
  private var destination: String?
  private var persona: String?
  private var suspended = false
  private var next = 0
  private var watchPosition = -1
  private var requestedAt = 0
  private var hideAt = 0
  private var rate: Float = 1
  private var pendingSeek: UUID?
  private var seeking: Bool { pendingSeek != nil }
  private var wasPlaying = false
  private var ended = false
  private var timeObserver: Any?
  private var observations = [NSKeyValueObservation]()
  private var notifications = [NSObjectProtocol]()
  let log: MediaSession
  let key: String
  var didClose: (() -> Void)?
  #if os(macOS)
    private let label = NSTextField(wrappingLabelWithString: "")
    private let button = NSButton()
    private var panel: NSWindow?
  #else
    private let label = UILabel()
    private let button = UIButton(type: .system)
    private weak var screen: MediaScreen?
  #endif

  init(asset: AVAsset, owner: String, key: String, notes: VideoNotes?, timeline: MediaTimeline,
       authorize: @escaping Authorization) {
    self.player = AVPlayer(playerItem: AVPlayerItem(asset: asset))
    self.notes = notes
    self.timeline = timeline
    self.key = key
    self.authorize = authorize
    self.log = MediaSession(owner: owner, duration: timeline.duration)
    super.init()
    player.allowsExternalPlayback = false
  }

  private var position: Int {
    let ms = player.currentTime().seconds * 1000
    return ms.isFinite ? Int(min(Double(log.duration), max(0, ms))) : 0
  }
  private var playing: Bool { player.timeControlStatus == .playing && player.rate > 0 && !ended }
  private func emit(_ event: String, error: String? = nil, role: String? = nil) {
    log.emit(event, position: position, playing: playing, role: role, error: error)
  }
  private func cancel() {
    job?.cancel()
    job = nil
    search?.cancel()
    search = nil
    label.isHidden = true
  }
  private func invalidate(clear: Bool) {
    cancel()
    log.invalidate(clearHistory: clear)
    next = 0
    watchPosition = -1
  }

  func close(dismiss: Bool = true) {
    guard !log.closed else { return }
    invalidate(clear: true)
    persona = nil
    destination = nil
    observations.removeAll()
    notifications.forEach { NotificationCenter.default.removeObserver($0) }
    notifications.removeAll()
    if let timeObserver { player.removeTimeObserver(timeObserver) }
    timeObserver = nil
    player.pause()
    emit("closed")
    player.replaceCurrentItem(with: nil)
    #if os(macOS)
      if dismiss { panel?.close() }
      panel = nil
    #else
      if dismiss { screen?.dismiss(animated: false) }
      screen = nil
    #endif
    didClose?()
  }

  func revoke() {
    if log.roleID != nil {
      invalidate(clear: true)
      destination = nil
      persona = nil
      emit("watch")
      #if os(macOS)
        button.title = "选择陪看角色"
        panel?.title = "离线播放"
      #else
        button.setTitle("选择陪看角色", for: .normal)
      #endif
      caption("陪看授权已失效，请重新选择角色")
    }
  }

  func command(_ args: Row) throws {
    guard !log.closed else { throw BusinessError("stale_session") }
    let (op, value) = try log.transport(args)
    switch op {
    case "pause":
      invalidate(clear: false)
      wasPlaying = false
      player.pause()
      emit("paused")
    case "play":
      player.playImmediately(atRate: rate)
    case "volume":
      player.volume = Float(value)
    case "speed":
      rate = Float(value)
      if player.rate > 0 { player.rate = rate }
    case "seek":
      let ms = Int64(value)
      invalidate(clear: true)
      let token = UUID()
      pendingSeek = token
      ended = false
      emit("buffering")
      player.seek(to: CMTime(value: ms, timescale: 1000), toleranceBefore: .zero, toleranceAfter: .zero) { [weak self] finished in
        DispatchQueue.main.async {
          guard let self, !self.log.closed, self.pendingSeek == token else { return }
          self.pendingSeek = nil
          if finished { self.emit("seeked") }
          else { self.emit("error", error: "seek_failed") }
        }
      }
    default: throw BusinessError("invalid")
    }
  }

  func watch(roleID: String?, destination: String?, confirming: (generation: Int, persona: String)? = nil) throws {
    guard !log.closed else { throw BusinessError("stale_session") }
    let title: String
    let instructions: String?
    if let roleID, let destination {
      guard !suspended, let permissions = authorize() else { throw BusinessError("account_changed") }
      guard timeline.canWatch, permissions.endpoint?.videoDestination == destination,
            let role = permissions.roles.first(where: { $0.id == roleID }) else { throw BusinessError("invalid") }
      title = "陪看 · " + role.name
      instructions = role.instructions(firstTurn: false)
      if let confirming, confirming.generation != log.generation || confirming.persona != instructions {
        throw BusinessError("stale_session")
      }
    } else {
      guard roleID == nil && destination == nil else { throw BusinessError("invalid") }
      title = "选择陪看角色"
      instructions = nil
    }
    invalidate(clear: true)
    self.destination = destination
    persona = instructions
    emit("watch", role: roleID)
    #if os(macOS)
      button.title = title
      panel?.title = roleID == nil ? "离线播放" : title
    #else
      button.setTitle(title, for: .normal)
    #endif
  }

  // An installed role can be edited or reinstalled under the same ID. Bind
  // history to the exact instructions accepted by the viewer, not just the ID.
  private func authorizedWatch() -> (VideoEndpoint, String)? {
    guard !suspended, let id = log.roleID, let destination, let persona else { return nil }
    guard let permission = authorize(), let endpoint = permission.endpoint,
          endpoint.videoDestination == destination,
          permission.roles.first(where: { $0.id == id })?.instructions(firstTurn: false) == persona else {
      revoke()
      emit("error", error: "watch_revoked")
      return nil
    }
    return (endpoint, persona)
  }

  private func watchTick(_ ms: Int) {
    #if canImport(PHubSpeech)
      guard log.roleID != nil, !suspended, !seeking, playing,
            let clock = try? BundledRig.host("watchClock", ["ms":ms,"last":watchPosition,
              "requested":requestedAt,"duration":log.duration,"next":next]) else { return }
      if clock["reset"] as? Bool == true { invalidate(clear:true) }
      watchPosition = ms
      if job != nil && clock["fresh"] as? Bool != true { cancel() }
      guard job == nil, clock["due"] as? Bool == true, let deadline = clock["next"] as? Int else { return }
      let evidence = notes?.evidence(ms) ?? [:]
      let analysis = timeline.recent(ms)
      guard !analysis.isEmpty || evidence.values.contains(where: { !$0.isEmpty }) else { return }
      guard let (endpoint, persona) = authorizedWatch() else { return }
      next = deadline
      requestedAt = ms
      if search == nil { search = RigSearch(log.owner) }
      let worker = VideoPreparation("watch", endpoint: endpoint, search: search)
      job = worker
      let history = log.history, stamp = log.generation, title = notes?.title ?? ""
      DispatchQueue.global(qos: .userInitiated).async { [weak self] in
        let reply = try? worker.watch(evidence, at: ms, title: title, history: history, persona: persona, analysis: analysis)
        DispatchQueue.main.async {
          guard let self, self.job === worker else { return }
          self.job = nil
          guard self.log.generation == stamp, self.playing, !self.seeking,
                let state = try? BundledRig.host("watchClock", ["ms":self.position,"requested":ms,
                  "duration":self.log.duration,"next":self.next]),
                state["fresh"] as? Bool == true, self.authorizedWatch() != nil else { return }
          if let reply {
            guard !reply.isEmpty else { return }
            self.log.remember(reply, generation: stamp)
            self.caption(reply)
          } else {
            try? self.watch(roleID: nil, destination: nil)
            self.emit("error", error: "watch_failed")
            self.caption("陪看模型连接失败，视频继续播放")
          }
        }
      }
    #endif
  }

  private func caption(_ text: String) {
    hideAt = position + 5000
    label.isHidden = false
    #if os(macOS)
      label.stringValue = text
    #else
      label.text = text
    #endif
  }
  private func observe(_ name: Notification.Name, _ object: AnyObject?, _ callback: @escaping (AppleMediaPlayer) -> Void) {
    notifications.append(NotificationCenter.default.addObserver(forName: name, object: object, queue: .main) {
      [weak self] _ in
      guard let self, !self.log.closed else { return }
      callback(self)
    })
  }
  func observePlayer() {
    guard observations.isEmpty, !log.closed else { return }
    #if os(macOS)
      let inactive = NSApplication.willResignActiveNotification
      let active = NSApplication.didBecomeActiveNotification
    #else
      let inactive = UIApplication.willResignActiveNotification
      let active = UIApplication.didBecomeActiveNotification
    #endif
    observe(inactive, nil) { view in
      view.suspended = true
      guard let role = view.log.roleID else { return }
      view.invalidate(clear: true)
      view.emit("watch", role: role)
    }
    observe(active, nil) { view in
      view.suspended = false
      _ = view.authorizedWatch()
    }
    guard let item = player.currentItem else { return }
    observe(AVPlayerItem.timeJumpedNotification, item) { view in
      guard !view.seeking else { return }
      view.ended = false
      view.invalidate(clear: true)
      view.emit("seeked")
    }
    observe(AVPlayerItem.didPlayToEndTimeNotification, item) { view in
      view.ended = true
      view.invalidate(clear: true)
      view.emit("ended")
    }
    observe(AVPlayerItem.failedToPlayToEndTimeNotification, item) { view in
      view.invalidate(clear: true)
      view.emit("error", error: "playback_failed")
    }
    observations.append(item.observe(\.status, options: [.initial, .new]) { [weak self] item, _ in
      let status = item.status
      DispatchQueue.main.async {
        guard let self, !self.log.closed else { return }
        if status == .failed {
          self.invalidate(clear: true)
          self.emit("error", error: "playback_failed")
        } else if status == .readyToPlay {
          self.emit("ready")
        }
      }
    })
    observations.append(player.observe(\.timeControlStatus, options: [.new]) { [weak self] player, _ in
      let status = player.timeControlStatus
      DispatchQueue.main.async {
        guard let self, !self.log.closed, !self.ended else { return }
        switch status {
        case .playing:
          _ = self.authorizedWatch()
          self.wasPlaying = true
          self.emit("playing")
        case .paused:
          if self.wasPlaying { self.invalidate(clear: false) }
          self.wasPlaying = false
          self.emit("paused")
        default:
          self.cancel()
          self.emit("buffering")
        }
      }
    })
    timeObserver = player.addPeriodicTimeObserver(forInterval: CMTime(value: 1, timescale: 4), queue: .main) { [weak self] _ in
      guard let self, self.playing, !self.seeking else { return }
      self.emit("progress")
      let ms = self.position
      if ms >= self.hideAt { self.label.isHidden = true }
      self.watchTick(ms)
    }
  }
  @objc private func chooseRole() {
    guard let auth = authorize(), let destination = auth.endpoint?.videoDestination else {
      caption("请先配置陪看模型")
      return
    }
    #if os(macOS)
      let menu = NSMenu()
      if log.roleID != nil {
        let item = menu.addItem(withTitle: "关闭陪看", action: #selector(selectRole(_:)), keyEquivalent: "")
        item.target = self
      }
      for role in auth.roles {
        let item = menu.addItem(withTitle: role.name, action: #selector(selectRole(_:)), keyEquivalent: "")
        item.target = self
        item.representedObject = [role.id, destination]
      }
      menu.popUp(positioning: nil, at: .zero, in: button)
    #else
      guard let screen else { return }
      let menu = UIAlertController(title: "选择陪看角色", message: nil, preferredStyle: .actionSheet)
      if log.roleID != nil {
        menu.addAction(UIAlertAction(title: "关闭陪看", style: .default) { [weak self] _ in
          try? self?.watch(roleID: nil, destination: nil)
        })
      }
      for role in auth.roles {
        menu.addAction(UIAlertAction(title: role.name, style: .default) { [weak self] _ in
          self?.confirm(role.id, destination)
        })
      }
      menu.addAction(UIAlertAction(title: "取消", style: .cancel))
      menu.popoverPresentationController?.sourceView = button
      menu.popoverPresentationController?.sourceRect = button.bounds
      screen.present(menu, animated: true)
    #endif
  }
  #if os(macOS)
    @objc private func selectRole(_ sender: NSMenuItem) {
      if let selection = sender.representedObject as? [String], selection.count == 2 {
        confirm(selection[0], selection[1])
      } else {
        try? watch(roleID: nil, destination: nil)
      }
    }
  #endif

  private func confirm(_ id: String, _ destination: String) {
    guard let auth = authorize(), auth.endpoint?.videoDestination == destination,
          let role = auth.roles.first(where: { $0.id == id }) else {
      caption("角色或模型已变更，请重新选择")
      return
    }
    let title = "让\(role.name)陪看？"
    let message = "将角色设定、视频标题、近期字幕、分析结果和陪看记录发送至\(destination)。若已开启外部搜索，还会用片名向 SearXNG 查询背景。可能产生 API 费用。"
    let consent = (generation: log.generation, persona: role.instructions(firstTurn: false))
    let accept = { [weak self] in
      do { try self?.watch(roleID: id, destination: destination, confirming: consent) }
      catch { self?.caption("角色或模型已变更，请重新选择") }
    }
    #if os(macOS)
      guard let panel else { return }
      let alert = NSAlert()
      alert.messageText = title
      alert.informativeText = message
      alert.addButton(withTitle: "开启陪看")
      alert.addButton(withTitle: "取消")
      alert.beginSheetModal(for: panel) { if $0 == .alertFirstButtonReturn { accept() } }
    #else
      let alert = UIAlertController(title: title, message: message, preferredStyle: .alert)
      alert.addAction(UIAlertAction(title: "开启陪看", style: .default) { _ in accept() })
      alert.addAction(UIAlertAction(title: "取消", style: .cancel))
      screen?.present(alert, animated: true)
    #endif
  }
  @objc private func exitPlayer() { close() }
  func present(on presenter: AppleVideos.Presenter, roleID: String?, destination: String?) throws {
    #if os(macOS)
      let root = NSView(frame: NSRect(x: 0, y: 0, width: 800, height: 480))
      let view = AVPlayerView()
      view.player = player
      view.controlsStyle = .floating
      root.addSubview(view)
      let window = NSWindow(contentRect: root.frame, styleMask: [.titled, .closable, .resizable, .miniaturizable],
                            backing: .buffered, defer: false)
      panel = window
      window.title = "离线播放"
      window.isReleasedWhenClosed = false
      window.contentView = root
      window.contentMinSize = NSSize(width: 360, height: 240)
      button.target = self
      button.action = #selector(chooseRole)
      button.bezelStyle = .rounded
      button.title = "选择陪看角色"
      label.drawsBackground = true
      label.alignment = .center
      label.textColor = .white
      label.backgroundColor = NSColor.black.withAlphaComponent(0.72)
      label.font = NSFont.systemFont(ofSize: 18)
      let top = root.topAnchor
    #else
      guard presenter.presentedViewController == nil, presenter.viewIfLoaded?.window != nil else {
        throw BusinessError("busy")
      }
      let controller = MediaScreen()
      controller.modalPresentationStyle = .overFullScreen
      controller.onDismiss = { [weak self] in self?.close(dismiss: false) }
      screen = controller
      let root = controller.view!
      root.backgroundColor = .black
      let child = AVPlayerViewController()
      child.allowsPictureInPicturePlayback = false
      child.player = player
      controller.addChild(child)
      let view = child.view!
      root.addSubview(view)
      child.didMove(toParent: controller)
      let back = UIButton(type: .system)
      back.setTitle("完成", for: .normal)
      back.addTarget(self, action: #selector(exitPlayer), for: .touchUpInside)
      back.translatesAutoresizingMaskIntoConstraints = false
      root.addSubview(back)
      button.addTarget(self, action: #selector(chooseRole), for: .touchUpInside)
      button.setTitle("选择陪看角色", for: .normal)
      button.tintColor = .white
      back.tintColor = .white
      label.textAlignment = .center
      label.numberOfLines = 4
      label.textColor = .white
      label.backgroundColor = UIColor.black.withAlphaComponent(0.72)
      label.font = UIFont.preferredFont(forTextStyle: .body)
      let top = root.safeAreaLayoutGuide.topAnchor
      NSLayoutConstraint.activate([
        back.topAnchor.constraint(equalTo: top), back.leadingAnchor.constraint(equalTo: root.safeAreaLayoutGuide.leadingAnchor, constant: 12),
        back.heightAnchor.constraint(equalToConstant: 44), back.widthAnchor.constraint(equalToConstant: 52),
        button.leadingAnchor.constraint(greaterThanOrEqualTo: back.trailingAnchor, constant: 4)
      ])
    #endif
    root.addSubview(label)
    root.addSubview(button)
    view.translatesAutoresizingMaskIntoConstraints = false
    label.translatesAutoresizingMaskIntoConstraints = false
    button.translatesAutoresizingMaskIntoConstraints = false
    label.isHidden = true
    button.isHidden = !timeline.canWatch || !VideoPreparation.supported
    NSLayoutConstraint.activate([
      view.leadingAnchor.constraint(equalTo: root.leadingAnchor), view.trailingAnchor.constraint(equalTo: root.trailingAnchor),
      view.bottomAnchor.constraint(equalTo: root.bottomAnchor), view.topAnchor.constraint(equalTo: top, constant: 44),
      button.trailingAnchor.constraint(equalTo: root.safeAreaLayoutGuide.trailingAnchor, constant: -12),
      button.centerYAnchor.constraint(equalTo: top, constant: 22),
      label.widthAnchor.constraint(equalTo: view.widthAnchor, multiplier: 0.9),
      label.centerXAnchor.constraint(equalTo: view.centerXAnchor),
      label.bottomAnchor.constraint(equalTo: view.bottomAnchor, constant: -60)
    ])
    emit("buffering")
    if roleID != nil || destination != nil { try watch(roleID: roleID, destination: destination) }
    observePlayer()
    #if os(macOS)
      observe(NSWindow.willCloseNotification, window) { $0.close(dismiss: false) }
      observe(NSWindow.willMiniaturizeNotification, window) { $0.player.pause() }
      window.center()
      window.makeKeyAndOrderFront(nil)
    #else
      presenter.present(controller, animated: true)
    #endif
    player.play()
  }
}
