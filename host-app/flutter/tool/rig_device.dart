// Opt-in macOS smoke runner. Launch a development build on the real desktop.
// Supply one JSON line on stdin with email, password and base64 bundle.
import 'dart:convert';
import 'dart:async';
import 'dart:io';

import 'package:window_manager/window_manager.dart' as wm;
import 'package:crypto/crypto.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:phub_desktop/host/services/rig_bridge.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  if (!Platform.isMacOS) return;
  await installRigBridge(onTestStage: (stage) => debugPrint('Rig: $stage'));
  final start = Completer<void>();
  runApp(
    MaterialApp(
      home: Scaffold(
        body: Center(
          child: ElevatedButton(
            onPressed: () {
              if (!start.isCompleted) start.complete();
            },
            child: const Text('打开 Rig 验收小程序'),
          ),
        ),
      ),
    ),
  );
  const channel = MethodChannel('phub/business/v1');
  try {
    final data = jsonDecode(
      await stdin.transform(utf8.decoder).transform(const LineSplitter()).first,
    );
    final bytes = base64Decode(data['bundle']);
    await start.future;
    wm.WindowManager.instance.getCurrent()?.focus();
    await Future<void>.delayed(const Duration(milliseconds: 400));
    var state = await channel.invokeMapMethod('state');
    if (state?['signedIn'] != true) {
      await channel.invokeMethod('hostAccount', {
        'scope': state!['scope'],
        'page': 'login',
        'action': 'password',
        'email': data['email'],
        'password': data['password'],
      });
      state = await channel.invokeMapMethod('state');
    }
    if (state?['signedIn'] != true) throw StateError('login');
    await channel.invokeMethod('localApps.open', {
      'scope': state!['scope'],
      'bundle': bytes,
      'manifest': '{}',
      'id': 'local-${sha256.convert(bytes)}',
    });
    debugPrint('Rig: launched');
  } on PlatformException catch (e) {
    debugPrint('Rig: ${e.code}');
  } catch (e) {
    debugPrint('Rig: ${e.runtimeType}');
  }
}
