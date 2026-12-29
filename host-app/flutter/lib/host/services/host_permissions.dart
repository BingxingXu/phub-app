import 'dart:io';
import 'package:flutter/services.dart';
import 'package:permission_handler/permission_handler.dart';

class HostPermissions {
  static List<Permission> androidBluetooth(int sdk) => sdk >= 31
      ? [Permission.bluetoothScan, Permission.bluetoothConnect]
      : [Permission.locationWhenInUse];

  static Future<void> bluetooth(Future<int> Function() androidSdk) async {
    if (Platform.isWindows) {
      // Windows supports service status only. The central checks adapter access.
      if (await Permission.bluetooth.serviceStatus == ServiceStatus.disabled) {
        throw PlatformException(code: 'bluetooth_off');
      }
      return;
    }
    // CoreBluetooth handles macOS authorization on first central access.
    if (!Platform.isAndroid && !Platform.isIOS) return;
    final required = Platform.isIOS
        ? [Permission.bluetooth]
        : androidBluetooth(await androidSdk());
    final missing = <Permission>[];
    for (final permission in required) {
      if (!await permission.isGranted) missing.add(permission);
    }
    if (missing.isEmpty) return;
    final result = await missing.request();
    if (missing.any((p) => result[p] != PermissionStatus.granted)) {
      throw PlatformException(code: 'permission_denied');
    }
  }
}
