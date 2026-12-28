import UIKit

// Linked only by check-link.sh. No Flutter engine, AppDelegate or Dart channel.
@main
final class NativeSmoke: UIResponder, UIApplicationDelegate {
  var window: UIWindow?
  func application(_ application: UIApplication,
                   didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
    let window = UIWindow(frame: UIScreen.main.bounds)
    self.window = window
    let root = RuntimeHost()
    window.rootViewController = root
    root.attachHome(nil)
    window.makeKeyAndVisible()
    return root.open("phaser-stars") != nil
  }
}
