import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/pages/store_page.dart';
import 'package:phub_desktop/host/widgets/host_glass.dart';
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
  final otherItems = <Map>[];
  bool installed = false, active = false, remote = false;
  Completer<bool>? native;
  Completer<List<Map>>? firstQuery;
  setUp(() {
    verified = null;
    privateEntry = false;
    otherItems.clear();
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
          return [if (installed) item, ...otherItems];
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
    expect(find.text('下载管理'), findsNothing);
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
    const host = MethodChannel('phub/host/v1');
    final opened = <String>[];
    messenger.setMockMethodCallHandler(host, (call) async {
      if (call.method == 'catalog') {
        return [
          {
            'entryId': 'ice-x',
            'runtime': 'lynx',
            'title': '接星星',
            'iconKey': 'lynx',
            'available': true,
            'description': '',
          },
        ];
      }
      if (call.method == 'open') opened.add(call.arguments['entryId']);
      return {'sessionId': 's', 'generation': 1, 'reused': false};
    });
    addTearDown(() => messenger.setMockMethodCallHandler(host, null));
    await mount(tester);
    await tester.tap(find.text('下载'));
    await tester.pumpAndSettle();
    expect(
      calls.singleWhere((c) => c.method == 'download').arguments['id'],
      'app',
    );
    await tester.tap(find.text('打开'));
    await tester.pumpAndSettle();
    expect(opened, ['ice-x']);
    expect(calls.where((c) => c.method == 'download'), hasLength(1));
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

  testWidgets('one downloads panel and only one exposed delete action', (
    t,
  ) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(375, 800);
    addTearDown(t.view.reset);
    installed = true;
    otherItems.add({'id': 'second', 'title': '第二个', 'bytes': 1024});
    await mount(t, downloads: true);
    final panel = find.ancestor(
      of: find.text('接星星'),
      matching: find.byType(HostPanel),
    );
    expect(
      find.descendant(of: panel, matching: find.text('第二个')),
      findsOneWidget,
    );
    expect(
      find.descendant(of: panel, matching: find.byType(Divider)),
      findsOneWidget,
    );
    for (final id in ['app', 'second']) {
      final row = find.byKey(ValueKey(id));
      await t.drag(row, const Offset(-145, 0));
      await t.pumpAndSettle();
      final exposed = find.text('删除').hitTestable();
      expect(exposed, findsOneWidget);
      expect(find.descendant(of: row, matching: exposed), findsOneWidget);
    }
    await t.tap(find.text('删除').hitTestable());
    await t.pumpAndSettle();
    expect(find.text('移除「第二个」的下载？'), findsOneWidget);
    expect(calls.where((call) => call.method == 'remove'), isEmpty);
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
    expect(find.text('安装完成'), findsOneWidget);
    await tester.tap(find.text('完成'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('下载管理'));
    await tester.pumpAndSettle();
    expect(find.text('63 KB'), findsOneWidget);
    await tester.drag(find.text('接星星'), const Offset(-240, 0));
    await tester.pumpAndSettle();
    await tester.tap(find.text('删除'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect(installed, isTrue);
    await tester.drag(find.text('接星星'), const Offset(-240, 0));
    await tester.pumpAndSettle();
    await tester.tap(find.text('删除'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, '移除'));
    await tester.pumpAndSettle();
    expect(installed, isFalse);
    expect(find.text('还没有下载的应用'), findsOneWidget);
    await tester.tap(find.text('应用市场'));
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
    expect(find.text('打开'), findsOneWidget);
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
    await tester.enterText(find.byType(TextField), '星星');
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
    await tester.drag(find.text('接星星'), const Offset(-240, 0));
    await tester.pumpAndSettle();
    await tester.tap(find.text('删除'));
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
