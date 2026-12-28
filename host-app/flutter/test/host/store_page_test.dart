import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/pages/store_page.dart';
import 'package:phub_desktop/host/services/business.dart';

void main() {
  const port = MethodChannel('phub/store-test/v1');
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  late Business business;
  late List<String> capabilities;
  late List<MethodCall> calls;
  late String owner;
  String? verified;
  bool privateEntry = false;
  bool installed = false, active = false, remote = false;
  Completer<bool>? native;
  Completer<List<Map>>? firstQuery;
  setUp(() {
    verified = null;
    privateEntry = false;
    owner = 'A';
    capabilities = ['market', 'downloads', 'apps.market'];
    calls = [];
    active = false;
    remote = false;
    installed = false;
    firstQuery = null;
    native = null;
    business = Business(channel: port);
    messenger.setMockMethodCallHandler(port, (call) async {
      calls.add(call);
      if (call.method == 'state') {
        return {
          'scope': owner,
          'signedIn': privateEntry,
          'roles': [],
          'name': '访客',
          'engine': 'local',
          'model': '',
          'capabilities': capabilities,
        };
      }
      expect(call.arguments['scope'], owner);
      final item = {
        'id': 'app',
        if (privateEntry) 'private': true,
        if (remote) 'remote': true,
        if (remote) 'target': 'ice-x',
        'title': '接星星',
        'description': '原生小游戏',
        'available': true,
        'installed': installed,
        'bytes': 64000,
      };
      switch (call.method) {
        case 'privateMarket':
          return [
            {...item, 'remote': true, 'target': 'approved'},
          ];
        case 'market':
          if (capabilities.contains('privateMarket')) return [];
          if (call.arguments['query'] == 'first') return firstQuery!.future;
          return [item];
        case 'downloads':
          expect(call.arguments['query'], '');
          return installed ? [item] : [];
        case 'openPrivate':
          expect(call.arguments['id'], 'app');
          return verified ?? true;
        case 'download':
        case 'remove':
          expect(call.arguments['id'], 'app');
          installed = call.method == 'download';
          return true;
        case 'nativePage':
          expect(call.arguments['page'], 'apps.market');
          return native?.future ?? true;
        default:
          throw UnimplementedError(call.method);
      }
    });
  });
  tearDown(() {
    business.dispose();
    messenger.setMockMethodCallHandler(port, null);
  });

  Future<void> mount(
    WidgetTester tester, {
    bool downloads = false,
    Future<void> Function(String)? openBundled,
  }) async {
    await business.refresh();
    await tester.pumpWidget(
      MaterialApp(
        home: StorePage(
          business: business,
          scope: owner,
          downloads: downloads,
          active: (id) => active && (!remote || id == "ice-x"),
          openBundled: openBundled,
        ),
      ),
    );
    await tester.pumpAndSettle();
  }

  testWidgets('Native private release launches only the reverified target', (
    tester,
  ) async {
    privateEntry = true;
    capabilities = ['market', 'downloads', 'privateMarket'];
    final opened = <String>[];
    await mount(
      tester,
      openBundled: (id) async {
        opened.add(id);
      },
    );
    expect(find.text('私有'), findsOneWidget);
    verified = 'wrong';
    await tester.tap(find.text('打开'));
    await tester.pumpAndSettle();
    expect(opened, isEmpty);
    verified = 'approved';
    await tester.tap(find.text('打开'));
    await tester.pumpAndSettle();
    expect(opened, ['approved']);
    expect(calls.where((c) => c.method == 'download'), isEmpty);
  });

  testWidgets(
    'Owner releases are marked private and open online instead of downloading',
    (tester) async {
      privateEntry = true;
      installed = true;
      await mount(tester);
      expect(find.text('私有'), findsOneWidget);
      expect(find.text('已下载'), findsNothing);
      await tester.tap(find.text('打开'));
      await tester.pumpAndSettle();
      expect(calls.map((v) => v.method), ['state', 'market', 'openPrivate']);
      expect(find.text('下载完成'), findsNothing);
    },
  );

  testWidgets('Signed-in web market retains access to private releases', (
    tester,
  ) async {
    privateEntry = true;
    capabilities = ['market', 'downloads', 'webMarket'];
    await mount(tester, downloads: true);
    await tester.tap(find.text('私有应用'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('打开'));
    await tester.pumpAndSettle();
    expect(calls.map((v) => v.method), [
      'state',
      'downloads',
      'market',
      'openPrivate',
    ]);
  });

  testWidgets('Bundled catalog opens a native task without downloading', (
    tester,
  ) async {
    capabilities = ['market', 'bundledMarket'];
    installed = true;
    final opened = <String>[];
    await mount(
      tester,
      openBundled: (id) async {
        opened.add(id);
      },
    );
    expect(find.text('下载'), findsNothing);
    expect(find.byTooltip('下载管理'), findsNothing);
    await tester.tap(find.text('打开'));
    await tester.pumpAndSettle();
    expect(opened, ['app']);
    expect(calls.map((c) => c.method), ['state', 'market']);
  });

  testWidgets('remote offers on bundled hosts download by handle', (
    tester,
  ) async {
    remote = true;
    capabilities = ['market', 'bundledMarket', 'downloads'];
    await mount(
      tester,
      openBundled: (_) async => fail('Cannot launch an offer ID'),
    );
    await tester.tap(find.text('下载'));
    await tester.pumpAndSettle();
    expect(
      calls.singleWhere((c) => c.method == 'download').arguments['id'],
      'app',
    );
    expect(find.text('已下载'), findsOneWidget);
  });

  testWidgets('running target blocks a release with a different handle', (
    tester,
  ) async {
    remote = true;
    active = true;
    await mount(tester);
    expect(find.text('运行中'), findsOneWidget);
    expect(find.text('下载'), findsNothing);
  });

  testWidgets('Search, download, switch lists and confirm removal', (
    tester,
  ) async {
    await mount(tester);
    await tester.enterText(find.byType(TextField), ' 星星 ');
    await tester.tap(find.byTooltip('搜索'));
    await tester.pumpAndSettle();
    expect(calls.last.arguments['query'], '星星');
    await tester.tap(find.text('下载'));
    await tester.pumpAndSettle();
    expect(find.text('已下载'), findsOneWidget);
    await tester.tap(find.byTooltip('下载管理'));
    await tester.pumpAndSettle();
    expect(find.text('63 KB'), findsOneWidget);
    await tester.longPress(find.text('接星星'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect(installed, isTrue);
    await tester.longPress(find.text('接星星'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, '移除'));
    await tester.pumpAndSettle();
    expect(installed, isFalse);
    expect(find.text('还没有下载的应用'), findsOneWidget);
    await tester.tap(find.byTooltip('应用市场'));
    await tester.pumpAndSettle();
    expect(calls.last.arguments['query'], '星星');
  });

  testWidgets('Native market reopens once and refreshes when returning', (
    tester,
  ) async {
    native = Completer<bool>();
    await mount(tester);
    await tester.tap(find.text('浏览完整市场'));
    await tester.tap(find.text('浏览完整市场'));
    await tester.pump();
    expect(calls.where((c) => c.method == 'nativePage'), hasLength(1));
    installed = true;
    native!.complete(true);
    await tester.pumpAndSettle();
    expect(find.text('已下载'), findsOneWidget);
    expect(calls.where((c) => c.method == 'market'), hasLength(2));
  });

  testWidgets(
    'Downloads-only platform hides unavailable entries and protects running games',
    (tester) async {
      capabilities = ['downloads'];
      installed = active = true;
      await mount(tester, downloads: true);
      expect(find.text('运行中'), findsOneWidget);
      expect(find.text('移除'), findsNothing);
      expect(find.text('应用市场'), findsNothing);
      expect(find.text('浏览完整市场'), findsNothing);
      await tester.tap(find.byTooltip('刷新'));
      await tester.pumpAndSettle();
      expect(calls.where((c) => c.method == 'downloads'), hasLength(2));
    },
  );

  testWidgets('Late market responses cannot replace a more recent query', (
    tester,
  ) async {
    firstQuery = Completer<List<Map>>();
    await mount(tester);
    await tester.enterText(find.byType(TextField), 'first');
    await tester.tap(find.byTooltip('搜索'));
    await tester.pump();
    await tester.enterText(find.byType(TextField), 'second');
    await tester.tap(find.byTooltip('搜索'));
    await tester.pumpAndSettle();
    firstQuery!.complete([
      {'id': 'old', 'title': '过期结果'},
    ]);
    await tester.pumpAndSettle();
    expect(find.text('过期结果'), findsNothing);
    expect(find.text('接星星'), findsOneWidget);
  });

  testWidgets('Changing owner while confirmation is visible prevents removal', (
    tester,
  ) async {
    installed = true;
    await mount(tester, downloads: true);
    await tester.longPress(find.text('接星星'));
    await tester.pumpAndSettle();
    owner = 'B';
    await business.refresh();
    await tester.tap(find.widgetWithText(FilledButton, '移除'));
    await tester.pumpAndSettle();
    expect(calls.where((c) => c.method == 'remove'), isEmpty);
  });

  testWidgets(
    'Narrow screens keep market access with large text and keyboard',
    (tester) async {
      tester.view.devicePixelRatio = 1;
      tester.view.physicalSize = const Size(320, 600);
      tester.view.viewInsets = const FakeViewPadding(bottom: 280);
      tester.platformDispatcher.textScaleFactorTestValue = 2;
      addTearDown(tester.view.reset);
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      await mount(tester);
      await tester.scrollUntilVisible(
        find.text('接星星'),
        130,
        scrollable: find
            .descendant(
              of: find.byType(CustomScrollView),
              matching: find.byType(Scrollable),
            )
            .first,
      );
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
    },
  );
}
