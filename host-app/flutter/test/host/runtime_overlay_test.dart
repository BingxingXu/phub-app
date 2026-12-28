import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/widgets/runtime_overlay.dart';

void main() {
  const channel = MethodChannel('phub/runtime-overlay');
  late List<MethodCall> sent;
  Future<void> boot(WidgetTester tester) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    sent = [];
    messenger.setMockMethodCallHandler(channel, (call) async {
      sent.add(call);
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.pumpWidget(const MaterialApp(home: RuntimeOverlay()));
    expect(sent.first.method, 'ready');
  }

  Future<void> state(WidgetTester tester, Map data) async {
    await tester.binding.defaultBinaryMessenger.handlePlatformMessage(
      channel.name,
      channel.codec.encodeMethodCall(MethodCall('state', data)),
      (_) {},
    );
    await tester.pumpAndSettle();
  }

  testWidgets('mobile runtime routes tasks and dismisses its modal', (
    tester,
  ) async {
    await boot(tester);
    await state(tester, {
      'session': 'a',
      'title': '示例',
      'actions': [
        {'id': 'tasks', 'label': '任务', 'group': 1},
      ],
    });
    await tester.tap(find.byTooltip('更多'));
    await tester.pumpAndSettle();
    expect(find.text('示例'), findsOneWidget);
    expect(sent.last.arguments['modal'], true);
    await tester.tap(find.text('任务'));
    await tester.pumpAndSettle();
    expect(sent.any((call) => call.method == 'tasks'), isTrue);
    expect(sent.last.arguments['modal'], false);
  });

  testWidgets(
    'Android overlay forwards host-owned switches and sheet identity',
    (tester) async {
      await boot(tester);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.resetDevicePixelRatio);
      final base = {
        'buttons': [698, 0, 96, 48],
        'buddy': [8, 0, 84, 48],
        'active': true,
        'label': '陪玩',
      };
      await state(tester, base);
      await tester.tap(find.text('陪玩'));
      expect(sent.last.method, 'buddy');
      await tester.tap(find.byTooltip('更多'));
      expect(sent.last.method, 'more');
      await state(tester, {
        ...base,
        'sheet': {
          'id': 22,
          'title': '角色陪伴',
          'items': [
            {
              'kind': 'toggle',
              'group': 1,
              'id': 8,
              'checked': true,
              'label': '开启陪伴',
            },
            {
              'kind': 'toggle',
              'group': 2,
              'id': 9,
              'enabled': false,
              'label': '语音播报',
            },
          ],
        },
      });
      await tester.tap(find.text('开启陪伴'));
      expect(sent.last.method, 'select');
      expect(sent.last.arguments, {'sheet': 22, 'id': 8});
      await tester.tap(find.text('语音播报'));
      expect(sent.last.arguments['id'], 8);
      await tester.tapAt(const Offset(10, 10));
      expect(sent.last.method, 'dismiss');
      expect(sent.last.arguments, 22);
    },
  );
}
