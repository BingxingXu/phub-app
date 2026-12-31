import 'package:liquid_glass_widgets/liquid_glass_widgets.dart';

import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/bootstrap.dart';
import 'package:phub_desktop/host/services/host_state.dart';
import 'package:phub_desktop/host/shell.dart';
import 'package:phub_desktop/host/widgets/host_glass.dart';

import 'model_fixture.dart';

void main() {
  late FixtureHandler handle;
  final binding = TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('phub/business/v1');
  const input = ValueKey('chat-input');
  late String owner;
  late List<Map<String, Object>> rows;
  late List<String> clears;
  late int loads;
  late bool offline;
  final roleActions = <Map>[];
  bool rolePages = false, localRoles = false;
  final extraRoles = <Map<String, Object>>[];
  Completer<List>? delayed;

  setUp(() {
    owner = 'a';
    roleActions.clear();
    extraRoles.clear();
    rolePages = localRoles = false;
    loads = 0;
    offline = false;
    delayed = null;
    rows = [
      {'role': 'p', 'text': '前一条消息', 'updatedAt': 1000},
      {'role': 'q', 'text': '最新的回复', 'updatedAt': 2000},
    ];
    clears = [];
    handle = (call) async {
      switch (call.method) {
        case 'state':
          return {
            'scope': owner,
            'language': 'zh',
            'name': '访客',
            'model': '测试',
            'engine': 'local',
            'localReady': true,
            'capabilities': [
              'roles',
              if (localRoles) 'localRoles',
              'conversations',
              'threads',
              'newThread',
              if (rolePages) ...['role.create', 'role.directory', 'role.edit'],
            ],
            'roles': [
              ...extraRoles,
              {'id': 'p', 'name': '小皮'},
              {
                'id': 'q',
                'name': '小青',
                'editable': true,
                'description': '角色简介',
              },
            ],
          };
        case 'hostRoles':
          roleActions.add(call.arguments as Map);
          return {
            'rows': [
              {'id': 'q', 'name': '小青', 'local': true, 'revision': 42},
            ],
          };
        case 'nativePage':
          roleActions.add(call.arguments as Map);
          return true;
        case 'conversations':
          loads++;
          if (offline) throw PlatformException(code: 'offline');
          if (delayed != null) return delayed!.future;
          return rows;
        case 'newThread':
          return 'session1';
        case 'history':
          return [];
        case 'clear':
          clears.add(call.arguments['role'] as String);
          rows.removeWhere(
            (e) =>
                e['role'] == clears.last &&
                e['thread'] == call.arguments['thread'],
          );
          return true;
        case 'fixtureGenerate':
          rows = [
            {'role': 'p', 'text': '持久回复', 'updatedAt': 3000},
          ];
          return {'text': '持久回复'};
        default:
          return true;
      }
    };
    binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, handle);
  });
  tearDown(
    () =>
        binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, null),
  );
  Future<void> launch(WidgetTester t, {double width = 390}) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = Size(width, 760);
    addTearDown(t.view.reset);

    await t.pumpWidget(withModelFixture(HostApp(), handle));
    await t.pumpAndSettle();
  }

  testWidgets('empty chat keeps the prompt and create action in their cards', (
    t,
  ) async {
    rolePages = true;
    rows.clear();
    await launch(t);
    expect(find.byType(HomeCard), findsNWidgets(2));
    expect(find.widgetWithText(HomeEmpty, '选择角色开始聊天'), findsOneWidget);
    expect(t.getSize(find.byTooltip('创建角色')), const Size.square(48));
  });

  testWidgets('roles move left of recent chats on rotation', (t) async {
    await launch(t);
    final roles = find.text('我的角色');
    final recent = find.text('最近对话');
    expect(t.getTopLeft(roles).dy, lessThan(t.getTopLeft(recent).dy));
    t.view.physicalSize = const Size(760, 390);
    await t.pumpAndSettle();
    expect(t.getTopLeft(roles).dx, lessThan(t.getTopLeft(recent).dx));
    expect(t.getTopLeft(roles).dy, t.getTopLeft(recent).dy);
  });

  for (final width in [390.0, 1200.0]) {
    testWidgets('Glass tabs and role management in chat at $width', (t) async {
      await launch(t, width: width);
      expect(
        find.byType(GlassTabBar),
        width < 600 ? findsOneWidget : findsNothing,
      );
      if (width >= 600) {
        expect(find.byType(GlassButton), findsAtLeastNWidgets(4));
      }
      await t.tap(find.text('管理角色'));
      await t.pumpAndSettle();
      expect(roleActions.single['page'], 'roles');
      expect(t.takeException(), isNull);
    });
  }

  testWidgets(
    'Recent conversations share a panel and the tab lens is transparent',
    (t) async {
      await launch(t);
      final card = find.ancestor(
        of: find.text('最新的回复'),
        matching: find.byType(HostPanel),
      );
      expect(card, findsOneWidget);
      expect(
        find.descendant(of: card, matching: find.text('前一条消息')),
        findsOneWidget,
      );
      expect(
        find.descendant(of: card, matching: find.byType(Divider)),
        findsOneWidget,
      );
      final bar = t.widget<GlassTabBar>(find.byType(GlassTabBar));
      expect(bar.settings?.glassColor, Colors.transparent);
      expect(bar.quality, GlassQuality.premium);
      expect(bar.indicatorLens, IndicatorLensOptics.native);
      expect(bar.maskingQuality, MaskingQuality.high);
      for (final mode in Brightness.values) {
        expect(hostOverlay(mode).statusBarColor, Colors.transparent);
        expect(hostOverlay(mode).systemStatusBarContrastEnforced, isFalse);
      }
    },
  );

  testWidgets('a renamed role is revealed in an overflowing row', (t) async {
    rolePages = true;
    for (var i = 0; i < 8; i++) {
      extraRoles.add({'id': 'r$i', 'name': '角色$i'});
    }
    await launch(t, width: 1200);
    extraRoles.last['name'] = '新名字';
    await t.tap(find.byTooltip('角色市场'));
    await t.pumpAndSettle();
    expect(find.bySemanticsLabel('与新名字聊天').hitTestable(), findsOneWidget);
  });

  testWidgets('tapping an avatar in edit mode retains the original actions', (
    t,
  ) async {
    localRoles = rolePages = true;
    await launch(t);
    final avatar = find.bySemanticsLabel('与小青聊天');
    final center = t.getCenter(avatar) - const Offset(0, 12);
    await t.longPress(avatar);
    await t.pump();
    await t.tapAt(center);
    await t.pumpAndSettle();
    expect(find.text('编辑角色'), findsOneWidget);
    expect(find.text('新建对话'), findsOneWidget);
    expect(roleActions, isEmpty);
  });

  testWidgets('role X asks first and removes the reviewed local revision', (
    t,
  ) async {
    localRoles = true;
    await launch(t);
    await t.longPress(find.bySemanticsLabel('与小青聊天'));
    await t.pump();
    expect(find.byTooltip('移除 小皮'), findsNothing);
    expect(roleActions, isEmpty);
    await t.tap(find.byTooltip('移除 小青'));
    await t.pumpAndSettle();
    expect(roleActions.single['action'], 'list');
    await t.tap(find.text('从本机移除'));
    await t.pumpAndSettle();
    expect(roleActions.last, {
      'scope': 'a',
      'page': 'roles',
      'action': 'remove',
      'id': 'q',
      'revision': 42,
      'reset': true,
    });
  });

  testWidgets('role profile and scoped direct routes on narrow screens', (
    t,
  ) async {
    rolePages = true;
    await launch(t, width: 320);
    for (final label in ['创建角色', '角色市场']) {
      await t.tap(find.byTooltip(label));
      await t.pumpAndSettle();
    }
    await t.longPress(find.bySemanticsLabel('与小青聊天'));
    await t.pumpAndSettle();
    await t.tap(find.text('编辑角色'));
    await t.pumpAndSettle();
    expect(roleActions, [
      {'scope': 'a', 'page': 'role.create'},
      {'scope': 'a', 'page': 'role.directory'},
      {'scope': 'a', 'page': 'role.edit', 'role': 'q'},
    ]);
    await t.longPress(find.bySemanticsLabel('与小青聊天'));
    await t.pumpAndSettle();
    expect(find.text('角色简介'), findsOneWidget);
    await t.tap(find.text('编辑角色'));
    await t.pumpAndSettle();
    expect(roleActions, hasLength(4));
    await t.longPress(find.bySemanticsLabel('与小皮聊天'));
    await t.pumpAndSettle();
    expect(find.text('编辑角色'), findsNothing);
    await t.tap(find.text('新建对话'));
    await t.pumpAndSettle();
    expect(find.byKey(input), findsOneWidget);
  });

  testWidgets(
    'compact inbox opens a role, keeps its draft and handles system back',
    (t) async {
      await launch(t);
      expect(find.byKey(input), findsNothing);
      expect(
        t.getTopLeft(find.text('最新的回复')).dy,
        lessThan(t.getTopLeft(find.text('前一条消息')).dy),
      );
      await t.tap(find.bySemanticsLabel('与小青聊天'));
      await t.pumpAndSettle();
      await t.enterText(find.byKey(input), '约定时间');
      await t.tap(find.byTooltip('返回会话列表'));
      await t.pumpAndSettle();
      expect(find.text('草稿 · 约定时间'), findsOneWidget);
      await t.tap(find.bySemanticsLabel('与小皮聊天'));
      await t.pumpAndSettle();
      expect(t.widget<TextField>(find.byKey(input)).controller!.text, isEmpty);
      await binding.handlePopRoute();
      await t.pumpAndSettle();
      await t.tap(find.text('草稿 · 约定时间'));
      await t.pumpAndSettle();
      expect(t.widget<TextField>(find.byKey(input)).controller!.text, '约定时间');
    },
  );
  testWidgets(
    'desktop draft updates preview without reloading history; committed reply invalidates once',
    (t) async {
      await launch(t, width: 840);
      expect(find.text('最近对话'), findsOneWidget);
      expect(find.byKey(input), findsNothing);
      await t.tap(find.text('最新的回复'));
      await t.pumpAndSettle();
      expect(find.byKey(input), findsOneWidget);
      final before = loads;
      await t.enterText(find.byKey(input), '你好');
      await t.pumpAndSettle();
      expect(loads, before);
      await t.binding.handlePopRoute();
      await t.pumpAndSettle();
      expect(find.text('草稿 · 你好'), findsOneWidget);
      await t.tap(find.text('草稿 · 你好'));
      await t.pumpAndSettle();
      await t.tap(find.byTooltip('发送'));
      await t.pumpAndSettle();
      expect(loads, before + 1);
      expect(find.text('持久回复'), findsWidgets);
      expect(find.text('草稿 · 你好'), findsNothing);
    },
  );
  testWidgets(
    'delete asks for confirmation and only removes the selected role',
    (t) async {
      await launch(t);
      for (final choice in ['取消', '删除']) {
        await t.longPress(find.text('最新的回复'));
        await t.pumpAndSettle();
        await t.tap(find.text('删除会话'));
        await t.pumpAndSettle();
        expect(clears, isEmpty);
        await t.tap(find.text(choice));
        await t.pumpAndSettle();
      }
      expect(clears, ['q']);
      expect(find.text('最新的回复'), findsNothing);
      expect(find.text('前一条消息'), findsOneWidget);
    },
  );
  testWidgets(
    'failed summaries retry explicitly and discard old account content',
    (t) async {
      offline = true;
      await launch(t, width: 1100);
      offline = false;
      await t.tap(find.text('重试加载会话'));
      await t.pumpAndSettle();
      expect(find.text('最新的回复'), findsOneWidget);
      await t.tap(find.text('最新的回复'));
      await t.pumpAndSettle();
      await t.enterText(find.byKey(input), 'A 的消息');
      await t.binding.handlePopRoute();
      await t.pumpAndSettle();

      final container = ProviderScope.containerOf(
        t.element(find.byType(HostShell)),
        listen: false,
      );
      final b = container.read(businessProvider);
      delayed = Completer<List>();
      await b.refresh();
      await t.pump();
      final old = delayed!;
      delayed = null;
      owner = 'b';
      rows = [];
      await b.refresh();
      await t.pumpAndSettle();
      old.complete([
        {'role': 'p', 'text': '已过期', 'updatedAt': 3000},
      ]);
      await t.pumpAndSettle();
      expect(find.text('选择角色开始聊天'), findsOneWidget);
      expect(find.textContaining('A 的消息'), findsNothing);
      expect(find.text('已过期'), findsNothing);
      expect(find.text('最新的回复'), findsNothing);
    },
  );
  testWidgets('new chat retains a separate unsent draft for the same role', (
    t,
  ) async {
    await launch(t, width: 840);
    await t.tap(find.bySemanticsLabel('与小皮聊天'));
    await t.pumpAndSettle();
    await t.enterText(find.byKey(input), '主会话');
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();

    await t.longPress(find.bySemanticsLabel('与小皮聊天'));
    await t.pumpAndSettle();
    await t.tap(find.text('新建对话'));
    await t.pumpAndSettle();
    expect(t.widget<TextField>(find.byKey(input)).controller!.text, isEmpty);
    await t.enterText(find.byKey(input), '第二条');
    await t.pumpAndSettle();
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    expect(find.text('草稿 · 第二条'), findsOneWidget);
    await t.tap(find.text('草稿 · 主会话'));
    await t.pumpAndSettle();
    expect(t.widget<TextField>(find.byKey(input)).controller!.text, '主会话');
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    await t.tap(find.text('草稿 · 第二条'));
    await t.pumpAndSettle();
    expect(t.widget<TextField>(find.byKey(input)).controller!.text, '第二条');
  });

  testWidgets('two previews with same role keep independent delete targets', (
    t,
  ) async {
    rows.add({
      'role': 'p',
      'thread': 'session1',
      'text': '另一条会话',
      'updatedAt': 2500,
    });
    await launch(t);
    expect(find.text('前一条消息'), findsOneWidget);
    await t.longPress(find.text('另一条会话'));
    await t.pumpAndSettle();
    await t.tap(find.text('删除会话'));
    await t.pumpAndSettle();
    await t.tap(find.text('删除'));
    await t.pumpAndSettle();
    expect(find.text('前一条消息'), findsOneWidget);
    expect(find.text('另一条会话'), findsNothing);
  });
}
