import 'dart:async';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/business.dart';
import 'package:phub_desktop/host/widgets/host_glass.dart';
import 'package:phub_desktop/host/pages/devices_page.dart';

void main() {
  const channel = MethodChannel('phub/devices-test/v1');
  const plugin = MethodChannel('phub/device/v1');
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  late Business business;
  late List<String> capabilities;
  late List<MethodCall> calls;
  late String scope;
  Completer<List<Map>>? pending;
  late List<Map> devices, services;
  String? listError;

  setUp(() {
    pending = null;
    listError = null;
    devices = [
      {'id': 'one', 'title': '耳机', 'description': '上次记录', 'connected': true},
    ];
    services = [
      {
        'id': 'two',
        'title': '计分板',
        'description': 'v1.0.0',
        'connected': false,
      },
    ];
    scope = 'owner';
    capabilities = [];
    calls = [];
    Future<dynamic> handle(MethodCall call) async {
      if (call.method == 'hostManagement' &&
          call.arguments['action'] == 'radioRecords') {
        expect(call.arguments['scope'], scope);
        expect(call.arguments['page'], 'devices');
        expect(call.arguments['peers'], isEmpty);
        calls.add(MethodCall('radioRecords', call.arguments));
        if (listError != null) throw PlatformException(code: listError!);
        return {'items': await (pending?.future ?? Future.value(devices))};
      }
      calls.add(call);
      if (call.method == 'state') {
        return {
          'scope': scope,
          'roles': [],
          'name': '访客',
          'model': '',
          'engine': 'local',
          'capabilities': capabilities,
        };
      }
      expect(call.arguments['scope'], scope);
      return switch (call.method) {
        'services' => services,
        'nativePage' => true,
        'hostManagement' => () {
          if (call.arguments['action'] == 'uninstall' &&
              call.arguments['id'] == 'old') {
            expect(services.single.remove('legacyId'), 'old');
            services.single.remove('legacyVersion');
            return {'items': services};
          }
          expect(call.arguments['id'], 'two');
          expect(call.arguments['page'], 'services');
          if (call.arguments['action'] == 'enable' ||
              call.arguments['action'] == 'disable') {
            services.single['connected'] = call.arguments['action'] == 'enable';
            return {'items': services};
          }
          if (call.arguments['action'] == 'uninstall') {
            services.removeWhere((r) => r['id'] == call.arguments['id']);
            return {'items': []};
          }
          expect(call.arguments['action'], 'detail');
          return {
            'tools': [
              {'name': 'getState', 'access': 'read'},
            ],
            'events': ['stateChanged'],
          };
        }(),
        _ => throw UnimplementedError(call.method),
      };
    }

    messenger.setMockMethodCallHandler(channel, handle);
    messenger.setMockMethodCallHandler(plugin, handle);
    business = Business(channel: channel);
  });
  tearDown(() {
    business.dispose();
    messenger.setMockMethodCallHandler(channel, null);
    messenger.setMockMethodCallHandler(plugin, null);
  });

  Future<void> mount(
    WidgetTester tester, {
    bool phone = false,
    bool rail = false,
    Size? window,
  }) async {
    final size =
        window ??
        (phone
            ? const Size(320, 550)
            : rail
            ? const Size(840, 572)
            : const Size(1280, 640));
    await tester.binding.setSurfaceSize(size);
    addTearDown(() => tester.binding.setSurfaceSize(null));
    await business.refresh();
    await tester.pumpWidget(
      MaterialApp(
        home: MediaQuery(
          data: MediaQueryData(
            size: size,
            textScaler: TextScaler.linear(phone ? 2 : 1),
          ),
          child: Scaffold(
            body: Padding(
              padding: EdgeInsets.only(left: rail ? 107 : 0),
              child: DevicesPage(business: business),
            ),
          ),
        ),
      ),
    );
  }

  testWidgets(
    'unavailable capabilities show explanations without touching native APIs',
    (tester) async {
      await mount(tester, phone: true);
      expect(find.text('设备'), findsOneWidget);
      expect(find.text('当前平台暂不支持管理设备。'), findsOneWidget);
      expect(find.text('管理设备'), findsNothing);
      expect(find.byTooltip('刷新设备与服务'), findsNothing);
      expect(calls.map((c) => c.method), ['state']);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'device refresh keeps the previous snapshot on transient failure',
    (t) async {
      capabilities = ['deviceList'];
      await mount(t);
      await t.pumpAndSettle();
      listError = 'failed';
      t.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
      t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await t.pumpAndSettle();
      expect(find.text('耳机'), findsOneWidget);
      expect(find.text('重试'), findsOneWidget);
      listError = null;
      devices = [];
      await t.tap(find.text('重试'));
      await t.pumpAndSettle();
      expect(find.text('耳机'), findsNothing);
    },
  );

  testWidgets(
    'returning to the app keeps installed services and device rows visible',
    (tester) async {
      capabilities = ['deviceList', 'serviceList'];
      await mount(tester);
      await tester.pumpAndSettle();
      pending = Completer<List<Map>>();
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pump();
      expect(find.text('计分板'), findsOneWidget);
      expect(find.text('耳机'), findsOneWidget);
      expect(calls.where((c) => c.method == 'services'), hasLength(1));
      pending!.complete([
        {'id': 'one', 'title': '更新后的耳机'},
      ]);
      await tester.pumpAndSettle();
      expect(find.text('更新后的耳机'), findsOneWidget);
    },
  );

  for (final size in [const Size(800, 1100), const Size(640, 360)]) {
    testWidgets(
      'services appear and paired devices follow orientation at $size',
      (tester) async {
        capabilities = ['deviceList', 'serviceList'];
        await mount(tester, window: size);
        await tester.pumpAndSettle();
        final service = tester.getTopLeft(find.text('已安装的服务'));
        final device = tester.getTopLeft(find.text('已配对的设备'));
        if (size.height > size.width) {
          expect(service.dx, device.dx);
          expect(service.dy, lessThan(device.dy));
        } else {
          expect(service.dy, device.dy);
          expect(service.dx, lessThan(device.dx));
        }
      },
    );
  }

  testWidgets('scrolling past a long device list reuses installed services', (
    tester,
  ) async {
    capabilities = ['deviceList', 'serviceList'];
    devices = List.generate(16, (i) => {'id': 'd$i', 'title': '耳机 $i'});
    await mount(tester, phone: true);
    await tester.pumpAndSettle();
    final scroll = tester
        .state<ScrollableState>(find.byType(Scrollable).first)
        .position;
    for (var i = 0; i < 2; i++) {
      scroll.jumpTo(scroll.maxScrollExtent);
      await tester.pumpAndSettle();
      expect(find.text('耳机 15').hitTestable(), findsOneWidget);
      scroll.jumpTo(0);
      await tester.pumpAndSettle();
      expect(find.text('计分板'), findsOneWidget);
    }
    expect(calls.where((c) => c.method == 'services'), hasLength(1));
  });

  testWidgets('local inventory works without advertising a remote catalog', (
    t,
  ) async {
    capabilities = ['services', 'serviceList', 'builtInServices'];
    await mount(t);
    await t.pumpAndSettle();
    expect(find.textContaining('Live2D'), findsWidgets);
    expect(find.byTooltip('服务市场'), findsNothing);
    expect(find.byTooltip('添加服务'), findsNothing);
    expect(calls.map((call) => call.method), ['state']);

    capabilities.addAll(['serviceCatalog', 'login']);
    await business.refresh();
    await t.pumpAndSettle();
    expect(find.byTooltip('服务市场'), findsOneWidget);
    expect(find.byTooltip('添加服务'), findsOneWidget);
    expect(calls.map((call) => call.method), ['state', 'state']);
  });

  testWidgets('reads cached snapshots; native actions require a tap', (
    tester,
  ) async {
    capabilities = ['deviceList', 'serviceList', 'devices', 'services'];
    await mount(tester);
    await tester.pumpAndSettle();
    expect(find.text('耳机'), findsOneWidget);
    expect(find.text('计分板'), findsOneWidget);
    expect(tester.getSize(find.byTooltip('添加服务')), const Size.square(48));
    expect(calls.map((c) => c.method), ['state', 'services', 'radioRecords']);
    await tester.drag(find.byType(ListView).first, const Offset(0, 350));
    await tester.pumpAndSettle();
    expect(calls.where((c) => c.method == 'radioRecords'), hasLength(2));
    expect(calls.where((c) => c.method == 'services'), hasLength(2));
    expect(find.text('管理服务'), findsNothing);
    await tester.tap(find.text('管理设备'));
    await tester.pumpAndSettle();
    final recent = calls.sublist(calls.length - 2);
    expect(recent.map((c) => c.method), ['nativePage', 'radioRecords']);
    expect(recent.first.arguments['page'], 'devices');
    expect(recent.last.arguments['scope'], scope);
  });

  testWidgets('portrait services show only names and themed status icons', (
    tester,
  ) async {
    capabilities = ['services', 'serviceList'];
    services.single.addAll({'version': '1.0.0', 'device': true});
    services.add({
      'id': 'phub.video',
      'title': '视频服务 · Video Service',
      'builtIn': true,
      'connected': true,
    });
    await mount(tester, window: const Size(390, 844));
    await tester.pumpAndSettle();
    expect(find.text('视频服务'), findsOneWidget);
    expect(find.textContaining('项已启用'), findsNothing);
    expect(find.text('v1.0.0'), findsNothing);
    final video = find.byIcon(CupertinoIcons.play_rectangle);
    final colors = Theme.of(tester.element(video)).colorScheme;
    expect(tester.widget<Icon>(video).color, colors.onPrimary);
    expect(
      tester.widget<Icon>(find.byIcon(CupertinoIcons.bluetooth)).color,
      colors.onSurfaceVariant,
    );
    expect(
      tester.getCenter(video).dy,
      tester.getCenter(find.byIcon(CupertinoIcons.bluetooth)).dy,
    );
    await tester.tap(find.text('计分板'));
    await tester.pumpAndSettle();
    expect(find.text('服务详情'), findsOneWidget);
  });

  testWidgets('BLE service toggles without a scan or control grant', (
    tester,
  ) async {
    capabilities = [
      'services',
      'serviceList',
      'deviceList',
      'devices',
      'flutterPages',
      'androidPlugins',
    ];
    services.single.addAll({
      'device': true,
      'canEnable': true,
      'title': 'SKG 蓝牙',
    });
    await mount(tester);
    await tester.pumpAndSettle();
    await tester.tap(find.text('SKG 蓝牙'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('启用服务'));
    await tester.pumpAndSettle();
    expect(services.single['connected'], true);
    expect(find.text('添加设备'), findsOneWidget);
    await tester.ensureVisible(find.text('停用服务'));
    await tester.tap(find.text('停用服务'));
    await tester.pumpAndSettle();
    expect(services.single['connected'], false);
    expect(find.text('启用服务'), findsOneWidget);
    expect(
      calls
          .where((c) => c.method == 'hostManagement')
          .map((c) => c.arguments['action']),
      ['detail', 'enable', 'disable'],
    );
  });

  testWidgets(
    'installed service opens verified tools directly and removes only after confirmation',
    (tester) async {
      capabilities = [
        'services',
        'serviceList',
        'flutterPages',
        'androidPlugins',
      ];
      services.single.addAll({
        'description': '设备状态和控制',
        'version': '1.0.0',
        'apiVersion': 1,
      });
      await mount(tester);
      await tester.pumpAndSettle();
      expect(find.text('管理服务'), findsNothing);
      await tester.tap(find.text('计分板'));
      await tester.pumpAndSettle();
      expect(find.text('服务详情'), findsOneWidget);
      expect(find.text('设备状态和控制'), findsOneWidget);
      expect(find.text('v1.0.0'), findsOneWidget);
      expect(find.text('getState'), findsOneWidget);
      expect(find.text('stateChanged'), findsOneWidget);
      await tester.tap(find.text('卸载服务'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('取消'));
      await tester.pumpAndSettle();
      expect(services, hasLength(1));
      await tester.tap(find.text('卸载服务'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('卸载'));
      await tester.pumpAndSettle();
      expect(services, isEmpty);
      expect(find.widgetWithText(HomeEmpty, '暂无已安装的服务。'), findsOneWidget);
    },
  );

  for (final window in [const Size(390, 760), const Size(800, 430)]) {
    testWidgets(
      'service shortcuts protect built-ins and confirm removal at $window',
      (t) async {
        capabilities = [
          'services',
          'serviceList',
          'flutterPages',
          'androidPlugins',
        ];
        services.add({'id': 'builtin', 'builtIn': true, 'title': '内置测试'});
        await mount(t, window: window);
        await t.pumpAndSettle();
        await t.longPress(find.text('计分板'));
        await t.pump();
        expect(find.byTooltip('移除 内置测试'), findsNothing);
        expect(find.text('卸载'), findsNothing);
        await t.tap(find.byTooltip('移除 计分板'));
        await t.pumpAndSettle();
        expect(services, hasLength(2));
        await t.tap(find.text('卸载'));
        await t.pumpAndSettle();
        expect(find.text('计分板'), findsNothing);
      },
    );
  }

  testWidgets('old service removal is independent of the market version', (
    tester,
  ) async {
    capabilities = [
      'services',
      'serviceList',
      'flutterPages',
      'androidPlugins',
    ];
    services.single.addAll({
      'legacyId': 'old',
      'legacyVersion': '1.0.0',
      'version': '1.1.0',
      'title': 'SKG Massager',
    });
    await mount(tester);
    await tester.pumpAndSettle();
    await tester.tap(find.text('SKG Massager'));
    await tester.pumpAndSettle();
    await tester.ensureVisible(find.text('卸载旧版本地服务'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('卸载旧版本地服务'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('卸载'));
    await tester.pumpAndSettle();
    expect(find.text('SKG Massager'), findsOneWidget);
    expect(services.single['id'], 'two');
    expect(services.single.containsKey('legacyId'), isFalse);
  });

  testWidgets(
    'built-in service details are read only and scoped to the account',
    (tester) async {
      capabilities = [
        'services',
        'serviceList',
        'flutterPages',
        'androidPlugins',
      ];
      services.single.addAll({'builtIn': true, 'title': 'Live2D'});
      await mount(tester);
      await tester.pumpAndSettle();
      await tester.tap(find.text('Live2D'));
      await tester.pumpAndSettle();
      expect(find.text('卸载服务'), findsNothing);
      expect(find.text('读取状态'), findsOneWidget);
      scope = 'next';
      await business.refresh();
      await tester.pumpAndSettle();
      expect(find.text('读取状态'), findsNothing);
      expect(find.text('账号已切换'), findsOneWidget);
    },
  );

  testWidgets('scope change drops unfinished device list and removes actions', (
    tester,
  ) async {
    capabilities = ['deviceList', 'devices'];
    pending = Completer<List<Map>>();
    await mount(tester);
    await tester.pump();
    expect(find.byType(LinearProgressIndicator), findsOneWidget);
    scope = 'next';
    capabilities = [];
    await business.refresh();
    await tester.pump();
    pending!.complete([
      {'id': 'old', 'title': '先前设备', 'description': '', 'connected': true},
    ]);
    await tester.pumpAndSettle();
    expect(find.text('先前设备'), findsNothing);
    expect(find.text('管理设备'), findsNothing);
    expect(find.text('当前平台暂不支持管理设备。'), findsOneWidget);
  });

  testWidgets('management stays reachable above long lists at 840 by 572', (
    tester,
  ) async {
    capabilities = ['devices', 'services', 'deviceList', 'serviceList'];
    devices = List.generate(
      15,
      (i) => {'id': 'd$i', 'title': '耳机 $i', 'connected': false},
    );
    services = List.generate(
      10,
      (i) => {'id': 's$i', 'title': '服务 $i', 'connected': true},
    );
    await mount(tester, rail: true);
    await tester.pumpAndSettle();
    expect(find.text('管理设备').hitTestable(), findsOneWidget);
    expect(find.text('管理服务'), findsNothing);
    await tester.tap(find.text('服务 0'));
    await tester.pumpAndSettle();
    expect(find.text('服务详情'), findsOneWidget);
    expect(find.text('服务 0'), findsOneWidget);
    expect(calls.where((c) => c.method == 'nativePage'), isEmpty);
    expect(tester.takeException(), isNull);
  });

  testWidgets(
    'expanding snapshots never scans, authorizes or opens a native page',
    (tester) async {
      capabilities = ['devices', 'services', 'deviceList', 'serviceList'];
      devices.single.addAll({
        'connectionState': 'failed',
        'connected': false,
        'linkedService': '助眠服务',
        'addressMissing': true,
      });
      services.single.addAll({
        'version': '1.0.0',
        'apiVersion': 1,
        'running': false,
        'authorized': false,
      });
      await mount(tester);
      await tester.pumpAndSettle();
      expect(find.text('连接失败'), findsOneWidget);
      expect(find.text('未启用'), findsNothing);
      expect(find.text('v1.0.0'), findsNothing);
      await tester.tap(find.text('耳机'));
      await tester.pumpAndSettle();
      expect(find.textContaining('助眠服务'), findsWidgets);
      expect(find.textContaining('重新添加'), findsOneWidget);
      await tester.tap(find.text('计分板'));
      await tester.pumpAndSettle();
      expect(find.textContaining('API 1'), findsWidgets);
      expect(find.text('已停止'), findsOneWidget);
      expect(find.text('未授权'), findsOneWidget);
      expect(calls.map((c) => c.method), ['state', 'services', 'radioRecords']);
      await tester.pageBack();
      await tester.pumpAndSettle();
      await tester.tap(find.text('前往设备管理'));
      await tester.pumpAndSettle();
      expect(
        calls.where((c) => c.method == 'nativePage').single.arguments['page'],
        'devices',
      );
    },
  );

  testWidgets('offline inventory can retry without losing the other category', (
    tester,
  ) async {
    capabilities = ['deviceList', 'serviceList'];
    listError = 'offline';
    await mount(tester);
    await tester.pumpAndSettle();
    expect(find.text('网络不可用，请检查连接后重试。'), findsOneWidget);
    expect(find.text('计分板'), findsOneWidget);
    expect(
      find.ancestor(of: find.text('计分板'), matching: find.byType(ExpansionTile)),
      findsNothing,
    );
    expect(find.text('未授权'), findsNothing);
    expect(find.text('管理服务'), findsNothing);
    listError = null;
    await tester.tap(find.text('重试'));
    await tester.pumpAndSettle();
    expect(find.text('耳机'), findsOneWidget);
    expect(calls.map((c) => c.method), [
      'state',
      'services',
      'radioRecords',
      'radioRecords',
    ]);
  });

  testWidgets('large text details disappear with the account', (tester) async {
    capabilities = ['deviceList', 'devices'];
    devices.single.addAll({
      'connectionState': 'connecting',
      'connected': false,
      'hasLinkedService': false,
    });
    await mount(tester, phone: true);
    await tester.pumpAndSettle();
    await tester.ensureVisible(find.text('耳机'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('耳机'));
    await tester.pumpAndSettle();
    expect(find.text('正在连接'), findsOneWidget);
    expect(find.text('未绑定 MiniService'), findsOneWidget);
    expect(tester.takeException(), isNull);
    scope = 'other';
    devices = [];
    await business.refresh();
    await tester.pumpAndSettle();
    expect(find.text('耳机'), findsNothing);
    expect(find.text('未绑定 MiniService'), findsNothing);
    expect(find.text('还没有配对的设备。'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });
}
