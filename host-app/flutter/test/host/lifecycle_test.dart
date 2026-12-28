import 'dart:io';
import 'dart:convert';
import 'dart:async';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/business.dart';
import 'package:phub_desktop/host/services/mac_runtime.dart';
import 'package:phub_desktop/host/services/session.dart';
import 'package:phub_desktop/runner.dart';

void main() {
  setUpAll(() => MiniApp.load(Directory('test/fixtures')));
  final m =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  const port = MethodChannel('phub/macos-runtime/v1');
  const id = 'ice-x';
  const ready = {
    'entryId': id,
    'sessionId': 'a',
    'generation': 1,
    'state': 'ready',
    'seq': 3,
  };
  late Business owner;
  late MacRuntime host;
  late List<MethodCall> log;
  late List<Map> snapshot;
  Completer<List<Map>>? pending;
  MacRuntime attach() => MacRuntime(owner, [
    Session(MiniApp.values.singleWhere((a) => a.id == 'ice-x')),
  ]);
  setUp(() {
    owner = Business()..scope = 'guest';
    log = [];
    snapshot = [];
    pending = null;
    m.setMockMethodCallHandler(port, (call) async {
      log.add(call);
      if (call.method == 'grants') {
        return [
          {
            'appId': 'bililite',
            'appName': 'BiliLite',
            'group': '本页全部网络授权',
            'preview': true,
            'persist': false,
            'grantId': 'opaque',
            'origins': ['https://example.org'],
          },
        ];
      }
      if (call.method == 'snapshot') return pending?.future ?? snapshot;
      if (call.method == 'openRecent') {
        return {
          ...ready,
          'entryId': call.arguments['entryId'],
          'seq': 1,
          'state': 'opening',
        };
      }
      if (call.method == 'open') {
        return {...ready, 'seq': 1, 'state': 'opening'};
      }
      return true;
    });
    host = attach();
  });
  tearDown(() {
    host.dispose();
    owner.dispose();
    m.setMockMethodCallHandler(port, null);
  });
  test(
    'Mac grants and revocation stay on the scoped runtime channel',
    () async {
      final grant = (await host.grants()).single;
      expect(grant.origins, ['https://example.org']);
      expect(await host.revoke(grant.id), isTrue);
      expect(log.last.method, 'revoke');
      expect(log.last.arguments, {'scope': 'guest', 'grantId': 'opaque'});
    },
  );

  Future<void> event(Map data, [String scope = 'guest']) async {
    final payload = port.codec.encodeMethodCall(
      MethodCall('state', {...data, 'scope': scope}),
    );
    await m.handlePlatformMessage(port.name, payload, (_) {});
    await Future<void>.delayed(Duration.zero);
  }

  test('Recent games cannot implicitly pick the first table', () async {
    final root = await Directory.systemTemp.createTemp('tables');
    addTearDown(() async {
      await MiniApp.load(Directory('test/fixtures'));
      await root.delete(recursive: true);
    });
    final sample =
        (jsonDecode(
                      await File(
                        'test/fixtures/preview-catalog.json',
                      ).readAsString(),
                    )
                    as List)
                .firstWhere((row) => row['mode'] == 'replay')
            as Map;
    await File('${root.path}/preview-catalog.json').writeAsString(
      jsonEncode([
        for (final name in ['alpha', 'beta']) {...sample, 'id': name},
      ]),
    );
    await MiniApp.load(root);
    host.dispose();
    host = MacRuntime(
      owner,
      MiniApp.values.map((app) => Session(app)).toList(),
    );
    await expectLater(
      host.openRecent('game:record', 'open'),
      throwsA(isA<PlatformException>()),
    );
    expect(log.where((call) => call.method == 'openRecent'), isEmpty);
    await host.openRecent('game:record', 'open', entryId: 'beta');
    expect(log.last.arguments['entryId'], 'beta');
  });

  test(
    'Mac resumes an opaque game selection only through the signed runner',
    () async {
      await expectLater(
        host.openRecent('game:archive', 'open'),
        throwsA(isA<PlatformException>()),
      );
      host.dispose();
      host = MacRuntime(owner, [
        Session(MiniApp.values.singleWhere((a) => a.id == 'silent-seven')),
      ]);
      await host.openRecent('game:archive', 'open');
      expect(log.last.method, 'openRecent');
      expect(log.last.arguments, {
        'entryId': 'silent-seven',
        'requestId': 'open',
        'handle': 'game:archive',
        'scope': 'guest',
      });
      expect(host.running('silent-seven'), isTrue);
    },
  );

  test(
    'Flutter detach leaves the helper alive and snapshot recovers its identity',
    () async {
      await host.open(id, 'a');
      expect(host.running(id), isTrue);
      expect(log.single.arguments, {
        'entryId': id,
        'requestId': 'a',
        'scope': 'guest',
      });
      host.dispose();
      expect(log.map((c) => c.method), ['open']);
      host = attach();
      snapshot = [ready];
      final task = (await host.snapshot()).single;
      expect(task.state, SessionState.ready);
      await host.focus(task);
      await host.close(task);
      expect(log.map((c) => c.method), ['open', 'snapshot', 'focus', 'close']);
      expect(log.last.arguments, {
        'scope': 'guest',
        'entryId': id,
        'sessionId': 'a',
        'generation': 1,
      });
    },
  );
  test(
    'stale snapshots, stale account events and late exits cannot replace an active helper',
    () async {
      pending = Completer();
      final read = host.snapshot();
      final events = <HostSession>[];
      final sub = host.events.listen(events.add);
      await event({...ready, 'state': 'closed', 'seq': 5});
      await event({...ready, 'generation': 2, 'sessionId': 'b', 'seq': 6});
      await event({...ready, 'state': 'failed', 'seq': 8});
      await event({
        ...ready,
        'generation': 3,
        'sessionId': 'c',
        'seq': 9,
      }, 'other');
      pending!.complete([ready]);
      expect((await read).single.sessionId, 'b');
      expect(events.map((e) => e.seq), [5, 6]);
      expect(host.running(id), isTrue);
      await sub.cancel();
      pending = Completer();
      final obsolete = host.snapshot();
      owner.scope = 'new';
      host.reset();
      pending!.complete([ready]);
      await expectLater(obsolete, throwsA(isA<PlatformException>()));
      expect(host.running(id), isFalse);
    },
  );
}
