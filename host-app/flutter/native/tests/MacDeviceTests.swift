// swiftc macos/Runner/MacDevices.swift native/tests/MacDeviceTests.swift -o build/MacDeviceTests
import Foundation
import CoreBluetooth

@main
private struct MacDeviceTests {
  static func main() {
    // Exercise the policy only. These tests intentionally create no manager or peripheral.
    var cases = 0
    var allowed = 0
    for foreground in [false, true] {
      for current in [false, true] {
        for permission: CBManagerAuthorization in [.notDetermined, .restricted, .denied, .allowedAlways] {
          for state: CBManagerState in [.unknown, .unsupported, .unauthorized, .resetting, .poweredOff, .poweredOn] {
            let result = MacDeviceAccess.permitted(foreground: foreground, current: current,
                                                  authorization: permission, state: state)
            if result {
              precondition(foreground && current && permission == .allowedAlways && state == .poweredOn)
              allowed += 1
            }
            precondition(!MacDeviceAccess.status(state).isEmpty)
            cases += 1
          }
        }
      }
    }
    precondition(allowed == 1 && cases == 96)
    precondition(MacDeviceAccess.displayName(nil, index: 2) == "未命名设备 2")
    precondition(MacDeviceAccess.displayName("蓝牙\n\u{202E}设备", index: 1) == "蓝牙设备")
    precondition(MacDeviceAccess.displayName(String(repeating: "a", count: 200), index: 1).count == 36)
    print("Mac BLE policy: \(cases) combinations, \(allowed) allowed; device names sanitized")
  }
}
