import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/business.dart';
import 'package:phub_desktop/host/services/runtime_channel.dart';
import 'package:phub_desktop/runner.dart';

class _Child extends Fake implements Process {
  _Child(this.pid);
  @override
  final int pid;
  final events = StreamController<List<int>>();
  final exit = Completer<int>();
  final commands = <String>[];
  @override
  late final stdin = IOSink(
    StreamController<List<int>>()
      ..stream.listen((bytes) => commands.add(utf8.decode(bytes))),
  );
  @override
  Stream<List<int>> get stdout => events.stream;
  @override
  Stream<List<int>> get stderr => const Stream.empty();
  @override
  Future<int> get exitCode => exit.future;
  void send(String line) => events.add(utf8.encode('PHUB $line\n'));
  void finish(int code) {
    events.close();
    exit.complete(code);
  }
}

void main() {
  setUpAll(() => MiniApp.load(Directory('test/fixtures')));
  TestWidgetsFlutterBinding.ensureInitialized();
  group('Silent Seven coach', _coachTests);
  test(
    'Lynx windows are scoped to the active owner and revoked on reset',
    () async {
      final owner = 'a' * 64;
      for (final app in [
        MiniApp.values.singleWhere((a) => a.id == 'libretv'),
        MiniApp.values.singleWhere((a) => a.id == 'ice-x'),
        MiniApp.values.singleWhere((a) => a.id == 'bililite'),
      ]) {
        final child = _Child(105);
        final session = Session(
          app,
          start: (path, args) async {
            expect(path, helperPath(RunnerKind.lynx));
            expect(args, [app.id, owner]);
            return child;
          },
        )..storageKey = owner;
        await session.open();
        session.revoke();
        await pumpEventQueue();
        expect(child.commands.join(), 'revoke\n');
        child.finish(0);
        await session.close();
      }
    },
  );

  test('The game is opt-in, with a separate pinned helper', () {
    expect(createSessions(includeGames: false).map((s) => s.app.id), [
      'ice-x',
      'libretv',
    ]);
    expect(createSessions(includeGames: true).map((s) => s.app.id), [
      'ice-x',
      'libretv',
      'phaser-stars',
    ]);
    expect(
      helperPath(RunnerKind.phaser),
      endsWith('PHub Phaser.app/Contents/MacOS/PHubPhaser'),
    );
    expect(
      helperPath(RunnerKind.lynx),
      endsWith('PHub Lynx.app/Contents/MacOS/PHubLynx'),
    );
  });

  test(
    'Readiness requires both events from this runtime, in either order',
    () async {
      final game = Session(
        MiniApp.values.singleWhere((a) => a.id == 'phaser-stars'),
      );
      final tv = Session(MiniApp.values.singleWhere((a) => a.id == 'libretv'));
      game.onLine('PHUB firstScreen');
      game.onLine('PHUB bridge gameIntro');
      game.onLine('PHUB bridge storageGet');
      tv.onLine('PHUB bridge setNavigationBarColor');
      expect(game.bridged, isFalse);
      expect(game.storageRead, isFalse);
      expect(tv.firstScreen, isFalse);
      expect(tv.storageRead, isFalse);
      game.onLine('PHUB bridge snapshot');
      tv.onLine('PHUB firstScreen');
      await Future.wait([game.ready, tv.ready]);
    },
  );

  test('Startup and protocol errors fail readiness immediately', () async {
    final game = Session(
      MiniApp.values.singleWhere((a) => a.id == 'phaser-stars'),
      start: (_, _) async => throw const ProcessException('missing', [], '', 2),
    );
    await game.open();
    await expectLater(game.ready, throwsStateError);
    expect(game.error, contains('Phaser'));
    final bad = Session(
      MiniApp.values.singleWhere((a) => a.id == 'phaser-stars'),
    )..onLine('PHUB error invalid-package');
    bad.onLine('PHUB bridge snapshot');
    bad.onLine('PHUB firstScreen');
    await expectLater(bad.ready, throwsStateError);
    expect(bad.firstScreen, isFalse);
  });

  test(
    'Focus reuses the PID; late output and exit cannot affect a replacement',
    () async {
      final old = _Child(101);
      final next = _Child(102);
      final queue = [old, next];
      final game = Session(
        MiniApp.values.singleWhere((a) => a.id == 'phaser-stars'),
        start: (path, args) async {
          expect(path, helperPath(RunnerKind.phaser));
          expect(args, ['phaser-stars']);
          return queue.removeAt(0);
        },
      );
      await game.open();
      await game.open();
      await pumpEventQueue();
      expect(old.commands.join(), 'focus\n');
      final closing = game.close();
      await game.open();
      old.send('error previous');
      old.send('firstScreen');
      old.finish(5);
      await closing;
      expect(game.pid, 102);
      expect(game.error, isNull);
      expect(game.firstScreen, isFalse);
      next.send('bridge snapshot');
      next.send('firstScreen');
      await game.ready;
      next.finish(7);
      await pumpEventQueue();
      expect(game.running, isFalse);
      expect(game.error, contains('7'));
    },
  );

  test(
    'Close during startup waits for and retires the delayed process',
    () async {
      final launch = Completer<Process>();
      final child = _Child(201);
      final game = Session(
        MiniApp.values.singleWhere((a) => a.id == 'phaser-stars'),
        start: (_, _) => launch.future,
      );
      final opening = game.open();
      final closing = game.close();
      expect(game.starting, isFalse);
      launch.complete(child);
      child.finish(0);
      await Future.wait([opening, closing]);
      expect(game.running, isFalse);
      expect(game.error, isNull);
    },
  );

  testWidgets('A process without a valid bridge times out and closes', (
    tester,
  ) async {
    final child = _Child(202);
    final game = Session(
      MiniApp.values.singleWhere((a) => a.id == 'phaser-stars'),
      start: (_, _) async => child,
    );
    await game.open();
    child.send('firstScreen');
    await tester.pump();
    expect(game.firstScreen, isTrue);
    await tester.pump(const Duration(seconds: 12));
    expect(game.running, isFalse);
    expect(game.error, contains('超时'));
    child.finish(0);
    await tester.pump();
  });
}

void _coachTests() {
  const coach = MethodChannel('phub/coach/v1');
  final bus = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  final owner = 'a' * 64;
  final request = base64Encode(utf8.encode('{"action":"status"}'));
  final reply = base64Encode(utf8.encode('{"ready":true}'));
  final update = base64Encode(utf8.encode('{"event":"stopped"}'));
  late Business business;
  late List<MethodCall> calls;
  RuntimeChannel? host;
  Completer<String>? delayed;

  setUp(() {
    business = Business()
      ..scope = 'guest:1'
      ..storageKey = owner;
    delayed = null;
    calls = [];
    bus.setMockMethodCallHandler(coach, (call) async {
      calls.add(call);
      if (call.method == 'request') return delayed?.future ?? reply;
      return null;
    });
  });
  tearDown(() async {
    await host?.reset();
    host?.dispose();
    host = null;
    business.dispose();
    bus.setMockMethodCallHandler(coach, null);
  });

  Future<void> event(int pid, String payload, {String? scope}) async {
    await bus.handlePlatformMessage(
      coach.name,
      coach.codec.encodeMethodCall(
        MethodCall('event', {'pid': pid, 'payload': payload, 'scope': ?scope}),
      ),
      null,
    );
  }

  test('resource gate rejects incomplete or linked bundles', () async {
    final root = await Directory.systemTemp.createTemp('phub-seven');
    addTearDown(() => root.delete(recursive: true));
    final helper = File('${root.path}/Contents/MacOS/PHubLynx');
    await helper.parent.create(recursive: true);
    await helper.writeAsString('helper');
    final app = await Directory(
      '${root.path}/Contents/Resources/silent-seven',
    ).create(recursive: true);
    final bundle = File('${app.path}/main.lynx.bundle');
    final manifest = File('${app.path}/app.json');
    await bundle.writeAsString('fixture');
    expect(
      await hasReplayResources(
        helper,
        MiniApp.values.singleWhere((a) => a.replay),
      ),
      isFalse,
    );
    await manifest.writeAsString('{"privileges":true}');
    expect(
      await hasReplayResources(
        helper,
        MiniApp.values.singleWhere((a) => a.replay),
      ),
      isFalse,
    );
    await manifest.writeAsString('{}');
    expect(
      await hasReplayResources(
        helper,
        MiniApp.values.singleWhere((a) => a.replay),
      ),
      isTrue,
    );
    await bundle.writeAsString('');
    expect(
      await hasReplayResources(
        helper,
        MiniApp.values.singleWhere((a) => a.replay),
      ),
      isFalse,
    );
    if (!Platform.isWindows) {
      await bundle.delete();
      await Link(bundle.path).create(manifest.path);
      expect(
        await hasReplayResources(
          helper,
          MiniApp.values.singleWhere((a) => a.replay),
        ),
        isFalse,
      );
    }
  });

  test(
    'real child pipe routes a request, event and clean exit',
    () async {
      late Process child;
      final session = Session(
        MiniApp.values.singleWhere((a) => a.id == 'silent-seven'),
        start: (path, args) async {
          expect(path, helperPath(RunnerKind.lynx));
          expect(args, ['silent-seven', owner]);
          // A real subprocess exercises both pipes without starting a GUI or
          // obtaining microphone permission. Protocol data is fixed test input.
          child = await Process.start('/bin/sh', [
            '-c',
            r'''
        printf 'PHUB firstScreen\nPHUB coach %s\n' "$1"
        IFS= read -r line && [ "$line" = "coach $2" ] || exit 34
        printf 'PHUB bridge ready\n'
        IFS= read -r line && [ "$line" = "coach $3" ] || exit 35
      ''',
            'seven',
            request,
            reply,
            update,
          ]);
          return child;
        },
      );
      host = RuntimeChannel(business, [session]);
      expect((await host!.catalog()).single.title, '静音七秒');
      await host!.open('silent-seven', 'request');
      await session.ready.timeout(const Duration(seconds: 5));
      expect(calls.single.method, 'request');
      expect(calls.single.arguments, {
        'scope': business.scope,
        'pid': child.pid,
        'payload': request,
      });
      await event(child.pid, update);
      expect(await child.exitCode.timeout(const Duration(seconds: 5)), 0);
      await pumpEventQueue();
      expect(calls.last.method, 'detach');
      expect(calls.last.arguments, {'scope': business.scope, 'pid': child.pid});
      expect(session.running, isFalse);
    },
    skip: Platform.isWindows,
  );

  test('owner lost before launch completes cannot attach a coach', () async {
    final start = Completer<Process>();
    final child = _Child(319);
    final session = Session(
      MiniApp.values.singleWhere((a) => a.id == 'silent-seven'),
      start: (_, _) => start.future,
    );
    host = RuntimeChannel(business, [session]);
    final launch = host!.open('silent-seven', 'pending');
    business.scope = 'guest:2';
    start.complete(child);
    child.finish(0);
    await expectLater(launch, throwsA(isA<PlatformException>()));
    expect(session.running, isFalse);
    expect(calls, isEmpty);
  });

  test('unrelated Lynx game cannot send coach commands', () async {
    final child = _Child(385);
    final session = Session(
      MiniApp.values.singleWhere((a) => a.id == 'ice-x'),
      start: (_, _) async => child,
    );
    await session.open();
    child.send('coach $request');
    await pumpEventQueue();
    expect(calls, isEmpty);
    child.finish(0);
    await session.close();
  });

  test('invalid owner blocks startup', () async {
    var starts = 0;
    final session = Session(
      MiniApp.values.singleWhere((a) => a.id == 'silent-seven'),
      start: (_, _) async {
        starts++;
        throw const ProcessException('', []);
      },
    );
    for (final key in ['', 'a' * 63, 'A' * 64, '0' * 65]) {
      session.storageKey = key;
      await session.open();
      await expectLater(session.ready, throwsStateError);
    }
    expect(starts, 0);
    expect(calls, isEmpty);
  });

  test(
    'only current, bounded canonical object frames reach the bridge',
    () async {
      final child = _Child(108);
      final session = Session(
        MiniApp.values.singleWhere((a) => a.id == 'silent-seven'),
        start: (_, _) async => child,
      );
      host = RuntimeChannel(business, [session]);
      await host!.open('silent-seven', 'request');
      final large = base64Encode(utf8.encode(jsonEncode({'text': 'x' * 8000})));
      for (final data in [large, 'e30=\r', 'bad%', 'YWJj', 'W10=']) {
        child.send('coach $data');
        await event(child.pid, data);
      }
      await event(999, update);
      await event(child.pid, update, scope: 'other');
      child.events.add(utf8.encode('PHUB coa'));
      child.events.add(utf8.encode('ch $request\n'));
      await pumpEventQueue();
      expect(calls.single.method, 'request');
      expect(child.commands.join(), 'coach $reply\n');
      business.scope = 'new-owner';
      await event(child.pid, update);
      child.send('coach $request');
      await pumpEventQueue();
      expect(calls, hasLength(1));
      expect(child.commands.join(), 'coach $reply\n');
      session.revoke();
      child.finish(0);
      await session.close();
      expect(calls.where((c) => c.method == 'detach'), hasLength(1));
      expect(calls.last.arguments, {'scope': 'guest:1', 'pid': child.pid});
    },
  );

  test('late reply after close cannot cross a reused PID', () async {
    final old = _Child(111);
    final next = _Child(111);
    final children = [old, next];
    final session = Session(
      MiniApp.values.singleWhere((a) => a.id == 'silent-seven'),
      start: (_, _) async => children.removeAt(0),
    );
    host = RuntimeChannel(business, [session]);
    await host!.open('silent-seven', 'first');
    delayed = Completer<String>();
    old.send('coach $request');
    await pumpEventQueue();
    expect(calls.single.method, 'request');
    final closing = session.close();
    await host!.open('silent-seven', 'second');
    old.send('coach $request');
    old.finish(0);
    await closing;
    delayed!.complete(reply);
    await pumpEventQueue();
    expect(old.commands, isEmpty);
    expect(next.commands, isEmpty);
    expect(calls.map((e) => e.method), ['request', 'detach']);
    await event(next.pid, update);
    await pumpEventQueue();
    expect(next.commands.join(), 'coach $update\n');
    next.finish(0);
    await session.close();
  });
}
