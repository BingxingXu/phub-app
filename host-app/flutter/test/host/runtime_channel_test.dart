import 'dart:async';
import 'dart:io';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/business.dart';
import 'package:phub_desktop/host/services/runtime_channel.dart';
import 'package:phub_desktop/host/services/session.dart';
import 'package:phub_desktop/ios_sessions.dart';
import 'package:phub_desktop/runner.dart';

void main() {
  setUpAll(() => MiniApp.load(Directory('test/fixtures')));
  test('media preview reads signed requirements and native versions', () async {
    final root = await Directory.systemTemp.createTemp('phub-media');
    addTearDown(() => root.delete(recursive: true));
    final files = await Directory('${root.path}/bililite').create();
    expect(await mediaPreview(root), isNull);
    await File('${files.path}/app.json').writeAsString(
      '{"hostCapabilities":{"required":["mediaHeaders"],"optional":["splitTracks","securePersistence"]}}',
    );
    final features = File('${files.path}/capabilities.json');
    final bundle = File('${files.path}/main.lynx.bundle');
    await features.writeAsString('{"mediaHeaders":1}');
    expect(await mediaPreview(root), isNull);
    await bundle.create();
    expect(await mediaPreview(root), isNull);
    await bundle.writeAsBytes([1]);
    for (final invalid in [
      '{',
      '[]',
      '{}',
      '{"mediaHeaders":true}',
      '{"mediaHeaders":2}',
    ]) {
      await features.writeAsString(invalid);
      expect(await mediaPreview(root), isNull);
    }
    await features.writeAsString('{"mediaHeaders":1,"splitTracks":1}');
    final preview = (await mediaPreview(root))!;
    final owner = Business();
    final channel = RuntimeChannel(owner, [preview]);
    addTearDown(() {
      channel.dispose();
      owner.dispose();
    });
    final caps = (await channel.catalog()).single.capabilities;
    expect(caps.versions['splitTracks'], 1);
    expect(caps.versions.containsKey('securePersistence'), isFalse);
    expect(caps.message(necessary: true), isNull);
    expect(caps.message(necessary: false), contains('安全保存登录状态'));
  });
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  const channel = MethodChannel('phub/ios-runtime/v1');
  const port = MethodChannel('phub/business/v1');
  const id = 'phaser-stars';
  late Business business;
  late List<Session> sessions;
  late RuntimeChannel host;
  late int opens;
  late bool fail;
  Map state(int seq, bool running) => {
    'id': id,
    'seq': seq,
    'running': running,
    'firstScreen': running,
  };
  Future<void> update(int seq, bool running) => messenger.handlePlatformMessage(
    channel.name,
    channel.codec.encodeMethodCall(MethodCall('state', state(seq, running))),
    null,
  );
  setUp(() async {
    fail = false;
    opens = 0;
    business = Business(channel: port)..scope = 'guest:1';
    messenger.setMockMethodCallHandler(
      port,
      (call) async => call.method == 'verifyLaunch',
    );
    messenger.setMockMethodCallHandler(channel, (call) async {
      switch (call.method) {
        case 'catalog':
          return [id, 'unknown'];
        case 'snapshot':
          return [state(1, true)];
        case 'focus':
          expect(call.arguments, {'id': id, 'seq': 1});
          if (fail) throw PlatformException(code: 'stale_session');
          return state(1, true);
        case 'open':
          opens++;
          if (fail) throw PlatformException(code: 'unavailable');
          return state(10 + opens, true);
        case 'close':
          await update((call.arguments['seq'] as int) + 1, false);
          return null;
        default:
          throw UnimplementedError(call.method);
      }
    });
    sessions = await iosSessions();
    host = RuntimeChannel(business, sessions);
  });
  tearDown(() async {
    await host.reset();
    host.dispose();
    business.dispose();
    channel.setMethodCallHandler(null);
    messenger.setMockMethodCallHandler(channel, null);
    messenger.setMockMethodCallHandler(port, null);
  });
  test(
    'Embedded media reports native capabilities and revokes the page handle',
    () async {
      host.dispose();
      messenger.setMockMethodCallHandler(channel, (call) async {
        switch (call.method) {
          case 'catalog':
            return ['bililite'];
          case 'mediaFeatures':
            expect(call.arguments, {'id': 'bililite'});
            return {
              'capabilities': {'splitTracks': 1},
              'optional': ['securePersistence'],
            };
          case 'snapshot':
            return [];
          case 'grants':
            return [
              {
                'appId': 'bililite',
                'appName': 'BiliLite',
                'grantId': 'page',
                'group': 'menu',
                'preview': true,
                'persist': false,
                'origins': ['https://example.org'],
              },
            ];
          case 'revoke':
            expect(call.arguments, {'grantId': 'page'});
            return true;
          default:
            throw StateError(call.method);
        }
      });
      sessions = await iosSessions();
      host = RuntimeChannel(business, sessions);
      expect((await host.catalog()).single.capabilities.versions, {
        'splitTracks': 1,
      });
      final grant = (await host.grants()).single;
      expect(grant.persist, isFalse);
      expect(await host.revoke(grant.id), isTrue);
    },
  );
  test(
    'Embedded games resume by scoped handle and become ready on first screen',
    () async {
      host.dispose();
      messenger.setMockMethodCallHandler(channel, (call) async {
        if (call.method == 'catalog') return ['silent-seven'];
        if (call.method == 'snapshot') return [];
        if (call.method == 'close') return null;
        throw UnimplementedError(call.method);
      });
      messenger.setMockMethodCallHandler(port, (call) async {
        if (call.method == 'state') {
          return {
            'scope': 'guest:1',
            'name': 'guest',
            'engine': 'local',
            'model': 'qwen',
            'roles': <Map>[],
            'capabilities': ['storedVisits', 'publicReplays'],
          };
        }
        expect(call.method, 'visits');
        expect(call.arguments, {
          'scope': 'guest:1',
          'action': 'resume',
          'handle': 'game:opaque',
        });
        return {};
      });
      await business.refresh();
      sessions = await iosSessions();
      host = RuntimeChannel(business, sessions);
      await expectLater(
        host.openRecent('opaque', 'a'),
        throwsA(isA<PlatformException>()),
      );
      await host.openRecent('game:opaque', 'b');
      await messenger.handlePlatformMessage(
        channel.name,
        channel.codec.encodeMethodCall(
          MethodCall('state', {...state(3, true), 'id': 'silent-seven'}),
        ),
        null,
      );
      expect((await host.snapshot()).single.state, SessionState.ready);
      await expectLater(
        host.openRecent('game:opaque', 'c'),
        throwsA(isA<PlatformException>()),
      );
    },
  );
  test(
    'Restored and independently reopened native windows survive stale events',
    () async {
      final first = (await host.snapshot()).single;
      expect(first.state, SessionState.ready);
      await host.close(first);
      expect((await host.snapshot()).single.state, SessionState.closed);
      await update(3, true);
      await update(2, false);
      final now = (await host.snapshot()).single;
      expect(now.generation, greaterThan(first.generation));
      expect(now.state, SessionState.ready);
      expect(() => host.close(first), throwsA(isA<PlatformException>()));
    },
  );
  test(
    'Focus uses the native sequence and never relaunches a stale task',
    () async {
      final first = (await host.snapshot()).single;
      await host.focus(first);
      expect((await host.snapshot()).single.state, SessionState.ready);
      fail = true;
      await expectLater(host.focus(first), throwsA(isA<PlatformException>()));
      expect(opens, 0);
      expect((await host.snapshot()).single.generation, first.generation);
    },
  );
  test('A failed native launch can retry', () async {
    await host.close((await host.snapshot()).single);
    fail = true;
    await expectLater(host.open(id, 'bad'), throwsA(isA<PlatformException>()));
    expect((await host.snapshot()).single.state, SessionState.failed);
    fail = false;
    await host.open(id, 'ok');
    expect((await host.snapshot()).single.state, SessionState.ready);
    expect(opens, 2);
  });
  test(
    'Switching account while a launch is pending blocks the old request',
    () async {
      await host.close((await host.snapshot()).single);
      final waiting = Completer<bool>();
      messenger.setMockMethodCallHandler(port, (call) => waiting.future);
      final request = host.open(id, 'old');
      business.scope = 'guest:2';
      waiting.complete(true);
      await expectLater(request, throwsA(isA<PlatformException>()));
      expect(opens, 0);
    },
  );
}
