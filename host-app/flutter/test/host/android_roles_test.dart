import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/pages/android_roles.dart';
import 'package:phub_desktop/host/services/business.dart';
import 'package:phub_desktop/host/services/host_state.dart';

import 'model_fixture.dart';

class _Archive extends FixtureStore {
  _Archive(String owner, this.rows, this.calls) : super(owner, (_) async => []);
  final List<Map> rows, calls;
  @override
  Future<List<Map>> list(
    Map<String, String> names, {
    bool archive = false,
  }) async => List.of(rows);
  @override
  Future<void> move(ChatKey key, ChatKey target, int revision) async {
    calls.add({
      'method': 'move',
      'scope': owner,
      'id': revision,
      'role': target.role,
    });
    rows.clear();
  }

  @override
  Future<void> clear(ChatKey key, {int? revision}) async {
    calls.add({'method': 'clear', 'scope': owner, 'id': revision});
    rows.clear();
  }
}

void main() {
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  const channel = MethodChannel('phub/business/v1');
  late Business b;
  late List<Map> calls;
  late List<Map> roles;
  List<Map>? tables;
  late String owner;
  late bool local;
  late bool recording;
  late List<Map> archives;
  setUp(() {
    owner = 'guest-a';
    local = false;
    tables = null;
    recording = false;
    calls = [];
    archives = [];
    roles = [
      {
        'name': '青松',
        'id': 'local:one',
        'description': '访客创建',
        'tags': [],
        'local': true,
      },
    ];
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'state') {
        return {
          'scope': owner,
          'roles': archives.isEmpty ? [] : roles,
          'name': '访客',
          'model': 'local',
          'engine': 'local',
          'capabilities': [
            if (local) ...[
              'localRoles',
              if (tables != null) 'seatRoles',
              'role.directory',
            ] else ...[
              'flutterPages',
              'hostRoles',
            ],
            'roles',
            'role.create',
            'role.edit',
            'threads',
            'chatScene',
            'allConversations',
          ],
        };
      }
      if (call.method == 'stopVoice') return true;
      expect(call.method, 'hostRoles');
      final args = call.arguments as Map;
      calls.add(args);
      switch (args['action']) {
        case 'list':
          return {'rows': roles};
        case 'begin':
          if (local) {
            return {
              'name': '青松',
              'prompt': '原始设定',
              'scenario': '',
              'revision': '42',
              'seatApps': ?tables,
              'recording': recording,
            };
          }
          return {
            'draft': 'draft-a',
            'name': args['id'] != null ? '青松' : '',
            'prompt': '原始提示词',
            'scenario': args['id'] == null ? '' : '雨夜',
            'originalScenario': args['id'] == null ? '' : '书店',
            'greeting': '欢迎',
            'original': '原始提示词',
            'voice': '',
            'defaultVoice': '默认声音',
            'voices': [],
            'scale': .78,
            'motion': 1.0,
            'live': true,
          };
        case 'remove':
          roles.clear();
      }
      return {};
    });
    b = Business(createStore: (owner, _) => _Archive(owner, archives, calls));
  });
  tearDown(() {
    b.dispose();
    messenger.setMockMethodCallHandler(channel, null);
  });
  Future<void> show(WidgetTester tester, String page, [String? id]) async {
    await b.refresh();
    await tester.pumpWidget(
      ProviderScope(
        overrides: [businessProvider.overrideWithValue(b)],
        child: MaterialApp(
          home: Builder(
            builder: (context) => Scaffold(
              body: TextButton(
                onPressed: () => openAndroidRoles(context, b, page, id),
                child: const Text('打开'),
              ),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('打开'));
    await tester.pumpAndSettle();
  }

  testWidgets(
    'Guest catalog uses the shared page without install or edit access',
    (tester) async {
      local = true;
      roles.single.addAll({
        'id': 'public.role',
        'local': false,
        'editable': false,
      });
      await show(tester, 'role.directory');
      expect(calls.single, {
        'scope': owner,
        'action': 'list',
        'more': false,
        'page': 'role.directory',
      });
      await tester.tap(find.text('青松'));
      await tester.pumpAndSettle();
      expect(find.text('登录后添加角色'), findsOneWidget);
      expect(find.text('编辑角色'), findsNothing);
      expect(find.text('添加到本机'), findsNothing);
      expect(find.text('从本机移除'), findsNothing);
    },
  );

  testWidgets('Installed recording only passes the scoped role ID', (
    tester,
  ) async {
    local = true;
    recording = true;
    await show(tester, 'role.edit', 'public.one');
    await tester.ensureVisible(find.text('试听原声'));
    await tester.tap(find.text('试听原声'));
    await tester.pumpAndSettle();
    expect(calls.last, {
      'scope': owner,
      'page': 'role.edit',
      'action': 'sample',
      'id': 'public.one',
    });
  });

  testWidgets('Local editors reuse Flutter and submit only supported fields', (
    tester,
  ) async {
    local = true;
    await show(tester, 'role.edit', 'local:one');
    expect(find.byType(TextField), findsNWidgets(4));
    await tester.enterText(find.byKey(const ValueKey('role-scenario')), '海边');
    expect(find.text('角色经历'), findsNothing);
    await tester.enterText(find.byType(TextField).first, '');
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();
    expect(calls, hasLength(1));
    await tester.enterText(find.byType(TextField).first, '青松');
    await tester.enterText(find.byType(TextField).at(1), '更新');
    await tester.enterText(find.byType(TextField).last, '你好');
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();
    expect(calls.last, {
      'scope': 'guest-a',
      'page': 'role.edit',
      'action': 'save',
      'name': '青松',
      'prompt': '更新',
      'scenario': '海边',
      'greeting': '你好',
      'id': 'local:one',
      'revision': '42',
    });
    await expectLater(
      b.androidCall('hostAccount', {}),
      throwsA(isA<PlatformException>()),
    );
  });

  testWidgets('Create validates input and sends only a scoped draft', (
    tester,
  ) async {
    await show(tester, 'role.create');
    expect(find.text('创建角色'), findsOneWidget);
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();
    expect(find.textContaining('1 至 64'), findsOneWidget);
    expect(calls.length, 1);
    await tester.enterText(find.byType(TextField).first, ' 松果 ');
    await tester.enterText(find.byType(TextField).at(1), '新的设定');
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();
    expect(find.text('打开'), findsOneWidget);
    expect(calls.last['scope'], 'guest-a');
    expect(calls.last['action'], 'save');
    expect(calls.last['name'], '松果');
    expect(calls.last['prompt'], '新的设定');
    expect(calls.last['draft'], 'draft-a');
    expect(calls.last.containsKey('id'), isFalse);
    expect(calls.last['photo'], 'keep');
  });

  testWidgets(
    'Role scenario loads, resets and saves with the same role draft',
    (t) async {
      await show(t, 'role.edit', 'public.one');
      const key = ValueKey('role-scenario');
      final field = find.byKey(key);
      expect(t.widget<TextField>(field).controller!.text, '雨夜');
      await t.ensureVisible(field);
      await t.pumpAndSettle();
      await t.tap(find.byTooltip('恢复原场景'));
      await t.pumpAndSettle();
      expect(t.widget<TextField>(field).controller!.text, '书店');
      await t.enterText(field, ' 老街的书店 ');
      await t.tap(find.text('保存'));
      await t.pumpAndSettle();
      expect(calls.last['scenario'], '老街的书店');
      expect(calls.last['draft'], 'draft-a');
    },
  );

  testWidgets('Seat choices are saved for the correct game', (t) async {
    local = true;
    tables = [
      for (final id in ['alpha', 'beta'])
        {
          'entryId': id,
          'seatTitle': id,
          'seatIds': ['A', 'B'],
          'seatId': 'A',
        },
    ];
    await show(t, 'role.edit', 'local:one');
    final selector = find.byKey(const ValueKey('table:beta'));
    await t.ensureVisible(selector);
    await t.pumpAndSettle();
    await t.tap(selector);
    await t.pumpAndSettle();
    await t.tap(find.text('B').last);
    await t.pumpAndSettle();
    await t.tap(find.text('保存'));
    await t.pumpAndSettle();
    final saved = calls.singleWhere((row) => row['action'] == 'save');
    expect(saved['seatSelections'], {'alpha': 'A', 'beta': 'B'});
    expect(saved.containsKey('seatId'), false);
  });

  testWidgets('Back abandons unsaved changes without editing the old role', (
    tester,
  ) async {
    await show(tester, 'role.edit', 'local:one');
    expect(calls.first['id'], 'local:one');
    expect(find.text('青松'), findsOneWidget);
    await tester.enterText(find.byType(TextField).first, '不应保存');
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(calls.map((e) => e['action']), ['begin', 'close']);
    expect(calls.last['draft'], 'draft-a');
  });

  testWidgets('A stale role editor cannot write to a new account', (
    tester,
  ) async {
    await show(tester, 'role.edit', 'local:one');
    owner = 'guest-b';
    await b.refresh();
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();
    expect(find.textContaining('账号已变更'), findsOneWidget);
    expect(calls.length, 1);
  });

  testWidgets('Local removal asks first and retains history', (tester) async {
    await show(tester, 'roles');
    await tester.tap(find.text('青松'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('从本机移除'));
    await tester.pumpAndSettle();
    expect(find.textContaining('聊天记录会保留'), findsOneWidget);
    expect(calls.length, 1);
    await tester.tap(find.text('从本机移除'));
    await tester.pumpAndSettle();
    expect(calls.last['action'], 'remove');
    expect(calls.last['reset'], isTrue);
    expect(calls.last['id'], 'local:one');
    expect(find.text('没有找到角色'), findsOneWidget);
  });

  Map archived() => {
    'id': 7,
    'role': 'removed',
    'name': '旧角色',
    'text': '上一句',
    'updatedAt': 10,
  };
  Future<void> history(WidgetTester t) async {
    archives = [archived()];
    await show(t, 'roles');
    await t.tap(find.byTooltip('全部历史'));
    await t.pumpAndSettle();
  }

  testWidgets('Recover removed role to an independent conversation', (t) async {
    await history(t);
    await t.tap(find.text('旧角色'));
    await t.pumpAndSettle();
    await t.tap(find.text('青松'));
    await t.pumpAndSettle();
    expect(b.selected.role, 'local:one');
    expect(b.selected.thread, startsWith('rig:'));
    expect(calls.last, {
      'method': 'move',
      'scope': owner,
      'id': 7,
      'role': 'local:one',
    });
    expect(find.text('打开'), findsOneWidget);
  });
  testWidgets('Deleting inaccessible history is confirmed and reloads', (
    t,
  ) async {
    await history(t);
    await t.tap(find.byIcon(CupertinoIcons.ellipsis));
    await t.pumpAndSettle();
    await t.tap(find.text('删除对话'));
    await t.pumpAndSettle();
    expect(calls.length, 1);
    await t.tap(find.text('确认删除'));
    await t.pumpAndSettle();
    expect(calls.last, {'method': 'clear', 'scope': owner, 'id': 7});
    expect(find.text('暂无聊天记录'), findsOneWidget);
  });
  test('Stale archive cannot delete after owner change', () async {
    archives = [archived()];
    await b.refresh();
    final row = (await b.allConversations()).single;
    owner = 'guest-b';
    await b.refresh();
    await expectLater(
      b.discardConversation(row),
      throwsA(isA<PlatformException>()),
    );
    expect(calls, isEmpty);
  });
  test('Moving a live conversation preserves its draft', () async {
    roles.add({'id': 'local:two', 'name': '松果', 'description': '新角色'});
    archives = [
      {...archived(), 'role': 'local:one'},
    ];
    await b.refresh();
    b.draft = '明天';
    final row = (await b.allConversations()).single;
    expect(await b.restoreConversation(row, b.roles.last), isTrue);
    expect(b.draft, '明天');
    expect(b.draftFor(row.key!), isEmpty);
  });
}
