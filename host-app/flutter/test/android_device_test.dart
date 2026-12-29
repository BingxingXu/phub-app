import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/pages/android_device.dart';
import 'package:phub_desktop/host/services/business.dart';

void main() {
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  const channel = MethodChannel('phub/business/v1');
  late Business business;
  late List<Map> calls;
  late Map<String, Map> replies;
  setUp(() async {
    business = Business(channel: channel);
    calls = [];
    replies = {
      'catalog': {
        'items': [
          {'id': 'catalog-item', 'title': '测试服务'},
        ],
      },
      'resolve': {
        'ticket': 'pinned-release',
        'title': '测试服务',
        'version': '1.2.0',
        'apiVersion': 1,
        'serviceId': 'abc',
        'device': true,
        'reads': ['read-1'],
        'writes': ['write-1'],
        'notify': [],
      },
      'install': {'version': '1.2.0'},
      'detail': {
        'name': '设备',
        'transport': 'ble',
        'connected': true,
        'service': '测试服务',
        'controller': '小游戏',
        'lease': 'pending',
        'canProbe': true,
      },
      'probe': {
        'ticket': 'read-only',
        'name': '广播名',
        'recognition': '未知设备',
        'verified': false,
        'services': [],
        'matches': [],
      },
    };
    messenger.setMockMethodCallHandler(channel, (call) async {
      final args = call.arguments as Map;
      if (call.method == 'state') {
        return {
          'scope': 'session',
          'roles': [],
          'name': '访客',
          'model': 'q',
          'engine': 'local',
          'capabilities': ['flutterPages'],
        };
      }
      expect(call.method, 'hostManagement');
      expect(args['scope'], 'session');
      calls.add(args);
      return replies[args['action']] ?? {};
    });
    await business.refresh();
  });
  tearDown(() {
    business.dispose();
    messenger.setMockMethodCallHandler(channel, null);
  });
  Future<void> open(
    WidgetTester t, {
    bool nearby = false,
    bool service = false,
  }) async {
    await t.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (context) => Scaffold(
            body: FilledButton(
              child: const Text('打开'),
              onPressed: () => Navigator.of(context).push<String>(
                MaterialPageRoute(
                  builder: (_) => AndroidDevicePage(
                    business,
                    device: service ? null : {'id': 'device', 'title': '设备'},
                    nearby: nearby,
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
    );
    await t.tap(find.text('打开'));
    await t.pumpAndSettle();
  }

  Future<void> tap(WidgetTester t, String label) async {
    await t.ensureVisible(find.text(label));
    await t.tap(find.text(label));
    await t.pumpAndSettle();
  }

  testWidgets(
    'Service installation requires confirmation of the exact native release',
    (t) async {
      await open(t, service: true);
      await tap(t, '测试服务');
      expect(find.textContaining('write-1'), findsOneWidget);
      expect(find.byType(LinearProgressIndicator), findsNothing);
      expect(
        t
            .widget<IconButton>(
              find.widgetWithIcon(IconButton, CupertinoIcons.arrow_clockwise),
            )
            .onPressed,
        isNull,
      );
      expect(calls.map((c) => c['action']), ['catalog', 'resolve']);
      await tap(t, '取消');
      expect(calls.map((c) => c['action']), ['catalog', 'resolve']);
      replies['resolve']!['ticket'] = 'second-release';
      await tap(t, '测试服务');
      await tap(t, '确认');
      expect(
        calls.where((c) => c['action'] == 'install').single['id'],
        'second-release',
      );
    },
  );
  testWidgets(
    'An advertised name alone cannot bind a device or grant a service',
    (t) async {
      await open(t, nearby: true);
      expect(calls, isEmpty);
      await tap(t, '只读检测设备');
      expect(calls.single['action'], 'probe');
      expect(find.text('兼容服务'), findsNothing);
      await tap(t, '仅保存蓝牙配对');
      await tap(t, '取消');
      expect(calls.length, 1);
      await tap(t, '仅保存蓝牙配对');
      await tap(t, '确认');
      final saved = calls.where((c) => c['action'] == 'bind').single;
      expect(saved['ticket'], 'read-only');
      expect(saved.containsKey('binding'), isFalse);
    },
  );
  testWidgets(
    'Only the service handle from the probe is bound after confirmation',
    (t) async {
      replies['probe']!.addAll({
        'verified': true,
        'recognition': '已验证',
        'matches': [
          {'id': 'match', 'title': '设备服务', 'version': '1.0.0'},
        ],
      });
      await open(t, nearby: true);
      await tap(t, '只读检测设备');
      await tap(t, '设备服务');
      expect(calls.length, 1);
      await tap(t, '确认');
      final saved = calls.where((c) => c['action'] == 'bind').single;
      expect(saved['ticket'], 'read-only');
      expect(saved['binding'], 'match');
    },
  );
  testWidgets(
    'Revoking control checks the displayed lease and never assumes a stop',
    (t) async {
      replies['revoke'] = {...replies['detail']!, 'message': '未确认停止，请使用实体停止按钮'};
      await open(t);
      await tap(t, '撤销控制并停止');
      await tap(t, '取消');
      expect(calls.single['action'], 'detail');
      await tap(t, '撤销控制并停止');
      await tap(t, '确认');
      expect(calls.last['lease'], 'pending');
      expect(calls.last['action'], 'revoke');
      expect(find.text('未确认停止，请使用实体停止按钮'), findsOneWidget);
    },
  );
}
