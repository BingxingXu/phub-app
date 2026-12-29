import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/pages/apps_page.dart';
import 'package:phub_desktop/host/services/channel.dart';
import 'package:phub_desktop/host/pages/grants_page.dart';
import 'package:phub_desktop/host/services/business.dart';

Map<String, Object> grant(String name) => {
  'grantId': 'opaque-1',
  'appId': 'my-app',
  'appName': name,
  'group': '播放',
  'origins': ['https://media.example.com'],
  'preview': true,
  'persist': false,
};

void main() {
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  const commands = MethodChannel('phub/host/v1');
  const events = MethodChannel('phub/host/events/v1');
  late List<MethodCall> calls;
  late List<Map<String, Object>> grants;
  late bool reject;
  Completer<List<Map<String, Object>>>? reading;
  Completer<bool>? revoking;
  setUp(() {
    calls = [];
    grants = [grant('影音')];
    reject = false;
    reading = null;
    revoking = null;
    messenger.setMockMethodCallHandler(events, (_) async => null);
    messenger.setMockMethodCallHandler(commands, (call) async {
      calls.add(call);
      switch (call.method) {
        case 'open':
          return {'sessionId': 'native', 'generation': 1, 'reused': false};
        case 'snapshot':
        case 'recent':
          return [];
        case 'catalog':
          return [
            {
              'entryId': 'sample-media',
              'title': '测试视频',
              'runtime': 'lynx',
              'description': '',
              'iconKey': 'video',
              'available': true,
              'mediaConsent': true,
              'origins': ['https://example.org'],
              'mediaDomains': ['*.example.org'],
            },
          ];
        case 'grants':
          if (reading != null) return reading!.future;
          return grants;
        case 'revoke':
          if (revoking != null) return revoking!.future;
          if (reject) {
            throw PlatformException(
              code: 'account_changed',
              message: 'secret cookie',
            );
          }
          grants.clear();
          return true;
        default:
          throw UnimplementedError(call.method);
      }
    });
  });
  test(
    'Only declared media grants prompt, cancellation sends no launch',
    () async {
      var asked = 0;
      final host = HostChannel(
        confirmMedia: (entry) async {
          expect(entry.origins, ['https://example.org', '*.example.org']);
          if (++asked == 1) throw PlatformException(code: 'cancelled');
          return 'account-scope';
        },
      );
      await host.open('bililite', '1');
      expect(asked, 0);
      expect(calls.last.arguments, {'entryId': 'bililite', 'requestId': '1'});
      await expectLater(
        host.open('sample-media', '2'),
        throwsA(isA<PlatformException>()),
      );
      expect(calls.where((c) => c.method == 'open'), hasLength(1));
      await host.open('sample-media', '3');
      expect(calls.last.arguments, {
        'entryId': 'sample-media',
        'requestId': '3',
        'mediaScope': 'account-scope',
      });
    },
  );

  tearDown(() {
    messenger.setMockMethodCallHandler(events, null);
    messenger.setMockMethodCallHandler(commands, null);
  });

  Future<void> launch(WidgetTester tester) async {
    await tester.pumpWidget(
      const MaterialApp(home: GrantsPage(host: HostChannel())),
    );
    await tester.pump();
  }

  testWidgets(
    'Embedded apps offers revocation only while the account has grants',
    (tester) async {
      const port = MethodChannel('phub/grant-test/v1');
      final business = Business(channel: port);
      messenger.setMockMethodCallHandler(
        port,
        (_) async => {
          'scope': 'account',
          'name': 'test',
          'engine': 'local',
          'model': '',
          'roles': [],
          'capabilities': ['permissions', 'apps.home'],
        },
      );
      addTearDown(() {
        business.dispose();
        messenger.setMockMethodCallHandler(port, null);
      });
      await business.refresh();
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(body: AppsPage(business: business, embedded: true)),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.byTooltip('网络授权'), findsNothing);
      await tester.tap(find.text('已授权的网络访问'));
      await tester.pumpAndSettle();
      expect(find.text('影音'), findsOneWidget);
      await tester.tap(find.text('撤销授权'));
      await tester.pumpAndSettle();
      await tester.tap(find.byTooltip('返回应用'));
      await tester.pumpAndSettle();
      expect(find.text('已授权的网络访问'), findsNothing);
    },
  );

  testWidgets(
    'Empty app page always offers grants, passes only the opaque handle, then re-reads',
    (tester) async {
      await tester.pumpWidget(const MaterialApp(home: AppsPage()));
      await tester.pumpAndSettle();
      await tester.tap(find.byTooltip('网络授权'));
      await tester.pumpAndSettle();
      expect(find.text('影音'), findsOneWidget);
      expect(find.text('播放 · 预览版 · 临时授权'), findsOneWidget);
      expect(find.text('https://media.example.com'), findsOneWidget);
      await tester.tap(find.text('撤销授权'));
      await tester.pumpAndSettle();
      expect(calls.singleWhere((c) => c.method == 'revoke').arguments, {
        'grantId': 'opaque-1',
      });
      expect(calls.where((c) => c.method == 'grants'), hasLength(2));
      expect(find.text('已撤销网络授权'), findsOneWidget);
      expect(find.text('暂无网络授权'), findsOneWidget);
      await tester.tap(find.byTooltip('返回应用'));
      await tester.pumpAndSettle();
      expect(find.text('应用'), findsOneWidget);
    },
  );

  testWidgets(
    'Revoke error retains the real native grant and hides native exception details',
    (tester) async {
      reject = true;
      await launch(tester);
      await tester.tap(find.text('撤销授权'));
      await tester.pumpAndSettle();
      expect(find.text('影音'), findsOneWidget);
      expect(find.textContaining('未能撤销'), findsOneWidget);
      expect(find.textContaining('secret'), findsNothing);
    },
  );

  testWidgets('Previous account cannot overwrite newer grants on resume', (
    tester,
  ) async {
    final slow = reading = Completer<List<Map<String, Object>>>();
    await launch(tester);
    reading = null;
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();
    slow.complete([grant('旧账号')]);
    await tester.pumpAndSettle();
    expect(find.text('影音'), findsOneWidget);
    expect(find.text('旧账号'), findsNothing);
  });

  testWidgets(
    'Late revocation and double taps are isolated across lifecycle changes',
    (tester) async {
      revoking = Completer<bool>();
      await launch(tester);
      await tester.tap(find.text('撤销授权'));
      await tester.tap(find.text('撤销授权'));
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
      grants = [grant('新账号')];
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();
      revoking!.complete(true);
      await tester.pumpAndSettle();
      expect(find.text('新账号'), findsOneWidget);
      expect(find.text('已撤销网络授权'), findsNothing);
      expect(calls.where((c) => c.method == 'revoke'), hasLength(1));
    },
  );

  testWidgets('Legacy hosts and invalid origins are safe to display', (
    tester,
  ) async {
    grants.first['origins'] = ['https://example.com/secret?credential=secret'];
    await launch(tester);
    expect(find.textContaining('secret'), findsNothing);
    expect(find.textContaining('无法读取'), findsOneWidget);
    messenger.setMockMethodCallHandler(
      commands,
      (_) async => throw MissingPluginException(),
    );
    await tester.tap(find.text('重试'));
    await tester.pumpAndSettle();
    expect(find.textContaining('不支持管理网络授权'), findsOneWidget);
  });
}
