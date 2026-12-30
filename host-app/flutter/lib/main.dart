import 'dart:io';

import 'host/services/rig_image.dart';
import 'host/services/rig_bridge.dart';

import 'package:flutter/services.dart';

import 'host/pages/image_studio.dart';

import 'package:material_ui/material_ui.dart';
import 'package:window_manager/window_manager.dart' as wm;

import 'host/widgets/runtime_overlay.dart';
import 'desktop.dart';
import 'host/bootstrap.dart';
import 'host/services/distribution.dart';
import 'runner.dart';
import 'ios_sessions.dart';

export 'desktop.dart';

@pragma('vm:entry-point')
void runtimeOverlayMain() => runApp(
  HostThemes(
    builder: (light, dark, mode) => MaterialApp(
      debugShowCheckedModeBanner: false,
      theme: light,
      darkTheme: dark,
      themeMode: mode,
      home: const RuntimeOverlay(),
    ),
  ),
);

@pragma('vm:entry-point')
Future<void> rigServiceMain() async {
  WidgetsFlutterBinding.ensureInitialized();
  const bridge = MethodChannel('phub/rig/v1');
  final path = await bridge.invokeMethod<String>('root');
  await installRigBridge(directory: path!);
  await bridge.invokeMethod<void>('ready');
}

@pragma('vm:entry-point')
Future<void> imageStudioMain() async {
  WidgetsFlutterBinding.ensureInitialized();
  const channel = StudioTransport.channel;
  final data = await channel.invokeMapMethod<String, dynamic>('request');
  if (data == null) return;
  runApp(
    MaterialApp(
      debugShowCheckedModeBanner: false,
      theme: ThemeData(colorSchemeSeed: const Color(0xff864432)),
      home: ImageStudio(
        request: StudioRequest.parse(data['request']),
        source: data['source'],
        cloud: data['cloud'] == true,
        onClose: (done) => channel.invokeMethod('close', done),
      ),
    ),
  );
}

wm.Window? _hostWindow() {
  if (!Platform.isMacOS && !Platform.isWindows && !Platform.isLinux) {
    return null;
  }
  final window = wm.WindowManager.instance.getCurrent();
  window?.titleBarStyle = wm.TitleBarStyle.hidden;
  // Hiding the title bar also hides the native traffic lights.
  if (Platform.isMacOS) window?.isWindowControlButtonsVisible = true;
  return window;
}

Future<void> main() async {
  await initializeHost();
  if (Platform.isAndroid) {
    runApp(const HostApp());
    return;
  }
  await installRigBridge();
  installStudioHandler();
  if (Platform.isIOS || Platform.isMacOS) {
    final resources = Platform.isIOS
        ? Directory('${File(Platform.resolvedExecutable).parent.path}/PHubApps')
        : Directory(
            '${File(helperPath(RunnerKind.lynx)).parent.parent.path}/Resources',
          );
    await MiniApp.load(resources);
    await ServicePresentation.load(resources);
  } else if (Platform.isWindows) {
    await ServicePresentation.load(
      Directory('${File(Platform.resolvedExecutable).parent.path}/data'),
    );
  }
  if (Platform.isIOS || Platform.isWindows) {
    runApp(
      HostApp(
        sessions: Platform.isIOS ? await iosSessions() : null,
        window: _hostWindow(),
      ),
    );
    return;
  }
  const games = bool.fromEnvironment('PHUB_GAMES');
  final sessions = createSessions(includeGames: games);
  if (games) {
    for (final app in MiniApp.values.where(
      (app) => app.mode == PreviewMode.external,
    )) {
      if (await File(helperPath(app.kind)).exists()) sessions.add(Session(app));
    }
  }
  for (final app in MiniApp.values) {
    final executable = File(helperPath(app.kind));
    if (app.replay && await hasReplayResources(executable, app)) {
      sessions.add(Session(app));
    }
    if (app.media) {
      final preview = await mediaPreview(
        Directory('${executable.parent.parent.path}/Resources'),
        app,
      );
      if (preview != null) sessions.add(preview);
    }
  }
  final mode = Platform.environment['PHUB_SMOKE'];
  if (mode == null) {
    runApp(
      HostApp(
        sessions: sessions,
        nativeMac: Platform.isMacOS,
        window: _hostWindow(),
      ),
    );
    return;
  }
  runApp(Desktop(sessions));
  if (mode == '1' || mode == 'games') {
    WidgetsBinding.instance.addPostFrameCallback(
      (_) => smoke(sessions, includeGames: mode == 'games'),
    );
  }
}

Future<void> smoke(List<Session> sessions, {required bool includeGames}) async {
  var passed = false;
  final selected = sessions
      .where((s) => includeGames || s.app.kind != RunnerKind.phaser)
      .toList();
  try {
    final expected = MiniApp.values.where(
      (app) =>
          app.mode != PreviewMode.external &&
          (includeGames || app.kind != RunnerKind.phaser),
    );
    if (expected.isEmpty ||
        selected.length < expected.length ||
        !expected.every((e) => selected.any((s) => s.app == e))) {
      throw StateError('Missing helper. Run ./demo.sh build-games first.');
    }
    await Future.wait(
      selected.map((s) async {
        if (s.app.replay) {
          // CI uses the smoke desktop without an authenticated Business.
          s.storageKey = '7' * 64;
        }
        await s.open();
        stdout.writeln('START ${s.app.id} pid=${s.pid} ${s.error ?? ""}');
        await s.ready;
      }),
    ).timeout(const Duration(seconds: 12));
    await Future<void>.delayed(const Duration(seconds: 2));
    final profile = Platform.environment['PHUB_PROFILE_GAMES'] == '1';
    if (includeGames &&
        !profile &&
        Platform.environment['PHUB_VERIFY_ROUNDS'] == '1') {
      final game = selected.singleWhere((s) => s.app.kind == RunnerKind.phaser);
      final others = {
        for (final s in selected)
          if (s != game) s: s.pid,
      };
      // The verification helper exits normally only after its two rounds.
      Future<void> untilExit() async {
        while (game.running) {
          await Future<void>.delayed(const Duration(milliseconds: 100));
        }
      }

      await untilExit().timeout(const Duration(seconds: 45));
      if (!game.verified || game.error != null) {
        throw StateError(game.error ?? 'Verification incomplete');
      }
      await game.open();
      await game.ready.timeout(const Duration(seconds: 12));
      final pid = game.pid!;
      if (!Process.killPid(pid, ProcessSignal.sigkill)) {
        throw StateError('kill failed');
      }
      await untilExit().timeout(const Duration(seconds: 4));
      stdout.writeln('RESTART killed=$pid error=${game.error}');
      await game.open();
      await game.ready.timeout(const Duration(seconds: 12));
      stdout.writeln(
        'RESTART new=${game.pid} others=${others.values.join(",")}',
      );
      if (game.pid == pid ||
          !others.entries.every((e) => e.key.pid == e.value)) {
        throw StateError('Unexpected PID after restart');
      }
    }
    if (includeGames && profile) {
      final game = selected.singleWhere((s) => s.app.kind == RunnerKind.phaser);
      // The first 19 closings exercise teardown during live frames. Keep the
      // twentieth process running for five minutes before the final close.
      for (var cycle = 1; cycle < 20; cycle++) {
        final pid = game.pid;
        await game.close();
        if (game.error != null || pid == null) {
          throw StateError('Cycle $cycle failed');
        }
        stdout.writeln('CYCLE $cycle closed=$pid');
        await game.open();
        await game.ready.timeout(const Duration(seconds: 12));
        await Future<void>.delayed(const Duration(milliseconds: 250));
      }
      stdout.writeln('PROFILE 300s pid=${game.pid}');
      await Future<void>.delayed(const Duration(minutes: 5));
    }
    passed =
        selected.every((s) => s.running && s.error == null) &&
        selected.where((s) => s.app.storageProbe).every((s) => s.storageRead) &&
        selected.map((s) => s.pid).toSet().length == selected.length;
  } catch (e) {
    stderr.writeln('Native startup failed: $e');
  } finally {
    for (final s in selected) {
      stdout.writeln(
        '${s.app.id} firstScreen=${s.firstScreen} bridge=${s.bridged} storageRead=${s.storageRead} error=${s.error}',
      );
      await s.close();
      stdout.writeln(
        'CLOSED ${s.app.id} running=${s.running} error=${s.error}',
      );
      if (s.error != null) passed = false;
    }
    await stdout.flush();
    await stderr.flush();
    exit(passed ? 0 : 1);
  }
}
