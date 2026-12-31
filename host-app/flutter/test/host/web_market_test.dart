import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/bootstrap.dart';

void main() {
  final binding = TestWidgetsFlutterBinding.ensureInitialized();
  final messenger = binding.defaultBinaryMessenger;
  const business = MethodChannel('phub/business/v1');
  const host = MethodChannel('phub/host/v1');
  const events = MethodChannel('phub/host/events/v1');
  final calls = <MethodCall>[];
  late Map<String, Object?> result;
  late bool web,
      signedIn,
      resume,
      installed,
      localRole,
      localService,
      hasRoleUpdate;
  late String owner;
  String? companionRole;
  Completer<Map>? pending, resolving;
  Completer<bool>? downloading;
  const app = '01234567-0123-4123-8123-0123456789ab';
  const service = '98765432-0123-4123-8123-0123456789ab';

  List<Map> arguments(String name) => [
    for (final c in calls)
      if (c.method == name) c.arguments as Map,
  ];

  setUp(() {
    companionRole = null;
    web = true;
    calls.clear();
    installed = resume = hasRoleUpdate = localRole = localService = false;
    signedIn = true;
    pending = resolving = null;
    downloading = null;
    owner = 'owner';
    result = {};
    messenger.setMockMethodCallHandler(events, (_) async => null);
    messenger.setMockMethodCallHandler(host, (call) async {
      calls.add(call);
      if (call.method == 'open') {
        return {'sessionId': 's', 'generation': 1, 'reused': false};
      }
      if (call.method != 'catalog') return [];
      return [
        if (installed)
          {
            'entryId': 'native-entry',
            'downloadId': 'verified-release',
            'title': '星星',
            'description': '游戏',
            'runtime': 'lynx',
            'iconKey': 'lynx',
            'available': true,
          },
      ];
    });
    messenger.setMockMethodCallHandler(business, (call) async {
      calls.add(call);
      final args = call.arguments as Map;
      switch (call.method) {
        case 'state':
          return {
            'scope': owner,
            'companionRole': ?companionRole,
            'signedIn': signedIn,
            'language': 'zh',
            'name': '访客',
            'model': '',
            'engine': 'local',
            'roles': [
              if (localRole) {'id': 'author-only', 'name': '私有示例'},
            ],
            'capabilities': [
              'flutterPages',
              if (web) 'webMarket',
              if (resume) 'webMarketResume',
              'conversations',
              'threads',
              'newThread',
              'roles',
              'role.directory',
              if (companionRole != null) 'role.edit',
              'market',
              'downloads',
              'services',
              'serviceList',
              'login',
            ],
          };
        case 'webMarket':
          if (args['action'] == 'cancelLogin') return {};
          return pending?.future ?? result;
        case 'services':
          return [
            if (localService) {'id': 'service-slot', 'title': '已装台灯'},
          ];
        case 'newThread':
          return 'thread-handle';
        case 'conversations':
        case 'history':
        case 'downloads':
          return [];
        case 'market':
          return [
            {
              'id': 'verified-release',
              'title': '星星',
              'kind': 'game',
              'available': true,
              'installed': installed,
            },
          ];
        case 'hostRoles':
          if (args['action'] == 'begin') {
            return {
              'draft': 'role-draft',
              'name': '私有示例',
              'prompt': '原始设定',
              'original': '原始设定',
              'voice': '',
              'defaultVoice': '默认声音',
              'voices': [],
              'scale': .78,
              'motion': 1.0,
              'live': true,
            };
          }
          if (args['action'] == 'list') return {'rows': []};
          if (args['action'] == 'select') {
            return {
              'id': 'author-only',
              'name': '私有示例',
              'local': localRole,
              'update': hasRoleUpdate,
            };
          }
          return {};
        case 'hostManagement':
          if (args['action'] == 'resolveMarket') {
            if (resolving != null) return resolving!.future;
            return {
              'title': '台灯',
              'serviceId': service,
              'ticket': 'reviewed-release',
              'publisher': '测试',
              'version': '1.2.3',
              'apiVersion': 1,
              'device': true,
              'reads': ['read-light'],
              'writes': ['set-light'],
              'notify': [],
            };
          }
          if (args['action'] == 'install') {
            localService = true;
            return {'version': '1.2.3'};
          }
          return {'items': []};
        case 'hostAccount':
          return {'google': true};
        case 'download':
          if (downloading != null && !await downloading!.future) return false;
          installed = true;
          return true;
        default:
          return true;
      }
    });
  });
  tearDown(() {
    for (final channel in [business, host, events]) {
      messenger.setMockMethodCallHandler(channel, null);
    }
  });

  Future<void> mount(WidgetTester t) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(400, 820);
    addTearDown(t.view.reset);
    await t.pumpWidget(HostApp());
    await t.pumpAndSettle();
  }

  Future<void> tab(WidgetTester t, String label) async {
    await t.tapAt(t.getCenter(find.bySemanticsLabel(label).first));
    await t.pumpAndSettle();
  }

  Future<void> tap(WidgetTester t, Finder target) async {
    await t.ensureVisible(target);
    await t.tap(target);
    await t.pumpAndSettle();
  }

  for (final (section, title, target) in [
    ('聊天', '角色市场', 'roles'),
    ('应用', '应用市场', 'apps'),
    ('设备', '服务市场', 'devices'),
  ]) {
    testWidgets('Companion launch opens the selected role editor directly', (
      tester,
    ) async {
      companionRole = 'author-only';
      localRole = true;
      await mount(tester);
      final begin = arguments('hostRoles')
          .singleWhere((a) => a['action'] == 'begin');
      expect(begin['page'], 'role.edit');
      expect(begin['id'], companionRole);
      expect(find.text('编辑角色'), findsOneWidget);
      expect(arguments('webMarket'), isEmpty);
    });

    testWidgets('without the web capability $target opens the scoped catalog', (
      t,
    ) async {
      web = false;
      await mount(t);
      await tab(t, section);
      await tap(t, find.byTooltip(title));
      final method = switch (target) {
        'apps' => 'market',
        'roles' => 'hostRoles',
        _ => 'hostManagement',
      };
      final request = arguments(method).single;
      expect(request['scope'], owner);
      if (target == 'roles') expect(request['page'], 'role.directory');
      if (target == 'devices') {
        expect(request['page'], 'serviceCatalog');
        expect(request['action'], 'catalog');
      }
      expect(arguments('webMarket'), isEmpty);
      expect(arguments('download'), isEmpty);
      expect(t.takeException(), isNull);
    });

    testWidgets('guest $target opens the same scoped market without login', (
      t,
    ) async {
      signedIn = false;
      await mount(t);
      await tab(t, section);
      await tap(t, find.byTooltip(title));
      if (target == 'apps') {
        expect(arguments('webMarket'), isEmpty);
        expect(arguments('market').single['scope'], owner);
        expect(arguments('hostAccount'), isEmpty);
        return;
      }
      expect(arguments('webMarket'), [
        {'tab': target, 'scope': owner},
      ]);
      expect(arguments('hostAccount'), isEmpty);
      expect(arguments('market'), isEmpty);
      expect(arguments('hostRoles'), isEmpty);
      expect(arguments('hostManagement'), isEmpty);
    });
  }

  testWidgets('market and downloads stay on the apps tab', (t) async {
    await mount(t);
    await tab(t, '我的');
    expect(find.text('应用市场'), findsNothing);
    expect(find.text('下载管理'), findsNothing);
    await tab(t, '应用');
    await tap(t, find.byTooltip('应用市场'));
    expect(arguments('webMarket'), isEmpty);
    expect(arguments('market'), hasLength(1));
    await tap(t, find.text('下载管理'));
    expect(arguments('downloads'), hasLength(1));
    expect(find.text('还没有下载的应用'), findsOneWidget);
    await tap(t, find.text('应用市场'));
    expect(arguments('market'), hasLength(2));
    await tap(t, find.text('浏览完整市场'));
    expect(arguments('webMarket').single['tab'], 'apps');
  });

  testWidgets('market rejects extra launch parameters before lookup', (
    t,
  ) async {
    result = {
      'action': 'install',
      'kind': 'role',
      'id': 'author-only',
      'url': 'https://example.org',
    };
    await mount(t);
    await tap(t, find.byTooltip('角色市场'));
    expect(arguments('hostRoles'), isEmpty);
  });
  testWidgets('expired cookie only renews once on the selected tab', (t) async {
    result = {'action': 'renew', 'tab': 'devices'};
    await mount(t);
    await tap(t, find.byTooltip('角色市场'));
    expect(arguments('webMarket').map((r) => r['tab']), ['roles', 'devices']);
    expect(arguments('hostRoles'), isEmpty);
  });

  testWidgets('role updates are explicit and keep the existing conversation', (
    t,
  ) async {
    localRole = hasRoleUpdate = true;
    result = {'action': 'install', 'kind': 'role', 'id': 'author-only'};
    await mount(t);
    await tap(t, find.byTooltip('角色市场'));
    expect(arguments('hostRoles').map((a) => a['action']), ['select']);
    await tap(t, find.text('更新角色'));
    expect(arguments('hostRoles').map((a) => a['action']), [
      'select',
      'update',
    ]);
    expect(arguments('newThread'), isEmpty);
  });

  testWidgets(
    'role management keeps its local list and opens the online directory',
    (t) async {
      await mount(t);
      await tap(t, find.text('管理角色'));
      await tap(t, find.text('角色目录'));
      expect(arguments('webMarket'), [
        {'tab': 'roles', 'scope': owner},
      ]);
      expect(arguments('hostRoles').map((a) => a['page']), ['roles', 'roles']);
    },
  );

  testWidgets(
    'a game picked from another tab downloads by release handle after confirmation',
    (t) async {
      result = {'action': 'install', 'kind': 'app', 'id': app};
      await mount(t);
      await tab(t, '应用');
      await tab(t, '聊天');
      await tap(t, find.byTooltip('角色市场'));
      expect(arguments('market').single['selection'], app);
      expect(find.text('星星'), findsOneWidget);
      expect(arguments('download'), isEmpty);
      final dialog = t.element(find.byType(AlertDialog));
      await tap(t, find.widgetWithText(FilledButton, '下载'));
      expect(t.element(find.byType(AlertDialog)), same(dialog));
      expect(find.text('安装完成'), findsOneWidget);
      expect(find.byType(SnackBar), findsNothing);
      await tap(t, find.widgetWithText(FilledButton, '打开'));
      expect(arguments('open').single['entryId'], 'native-entry');
      expect(arguments('download'), [
        {'scope': owner, 'id': 'verified-release'},
      ]);
      await tab(t, '应用');
      expect(find.text('星星'), findsOneWidget);
    },
  );

  testWidgets('pending install, failure and retry share the original dialog', (
    t,
  ) async {
    result = {'action': 'install', 'kind': 'app', 'id': app};
    downloading = Completer<bool>();
    await mount(t);
    await tap(t, find.byTooltip('角色市场'));
    final dialog = t.element(find.byType(AlertDialog));
    final download = find.widgetWithText(FilledButton, '下载');
    await t.tap(download);
    await t.tap(download);
    await t.pump();
    expect(find.text('正在下载并安装…'), findsOneWidget);
    expect(arguments('download'), hasLength(1));
    await t.binding.handlePopRoute();
    await t.pump();
    expect(find.byType(AlertDialog), findsOneWidget);
    downloading!.complete(false);
    await t.pumpAndSettle();
    downloading = null;
    await tap(t, find.text('重试'));
    expect(t.element(find.byType(AlertDialog)), same(dialog));
    expect(arguments('download'), hasLength(2));
    expect(find.text('安装完成'), findsOneWidget);
    installed = false;
    await tap(t, find.text('打开'));
    expect(arguments('open'), isEmpty);
    installed = true;
    await tap(t, find.text('重试'));
    expect(arguments('open').single['entryId'], 'native-entry');
    expect(arguments('download'), hasLength(2));
  });

  testWidgets(
    'an installed app is opened only through its native catalog entry',
    (t) async {
      result = {'action': 'install', 'kind': 'app', 'id': app};
      installed = true;
      await mount(t);
      await tap(t, find.byTooltip('角色市场'));
      await tap(t, find.widgetWithText(FilledButton, '打开'));
      expect(arguments('open').single['entryId'], 'native-entry');
      expect(arguments('download'), isEmpty);
    },
  );

  testWidgets(
    'a private role is selected from the authenticated catalog before adding it',
    (t) async {
      result = {'action': 'install', 'kind': 'role', 'id': 'author-only'};
      await mount(t);
      await tap(t, find.byTooltip('角色市场'));
      expect(find.text('私有示例'), findsOneWidget);
      expect(arguments('hostRoles'), [
        {
          'scope': owner,
          'page': 'role.directory',
          'action': 'select',
          'id': 'author-only',
        },
      ]);
      await tap(t, find.widgetWithText(FilledButton, '添加到本机'));
      expect(arguments('hostRoles').last, {
        'scope': owner,
        'page': 'role.directory',
        'action': 'install',
        'id': 'author-only',
      });
    },
  );

  testWidgets('already installed role opens a host chat from the app market', (
    t,
  ) async {
    localRole = true;
    result = {'action': 'install', 'kind': 'role', 'id': 'author-only'};
    await mount(t);
    await tab(t, '应用');
    await tap(t, find.byTooltip('应用市场'));
    await tap(t, find.text('浏览完整市场'));
    await tap(t, find.widgetWithText(FilledButton, '新建独立对话'));
    expect(arguments('hostRoles').map((a) => a['action']), ['select']);
    expect(arguments('newThread'), isEmpty);
    expect(find.byKey(const ValueKey('chat-input')), findsOneWidget);
    expect(arguments('history').where((a) => a['thread'] != null), isEmpty);
  });

  testWidgets(
    'device service checks user-selected version and confirms capabilities before redeeming ticket',
    (t) async {
      result = {
        'action': 'install',
        'kind': 'service',
        'id': service,
        'version': '1.2.3',
      };
      await mount(t);
      await tab(t, '设备');
      await tab(t, '聊天');
      await tap(t, find.byTooltip('角色市场'));
      expect(arguments('hostManagement'), [
        {
          'scope': owner,
          'page': 'serviceCatalog',
          'action': 'resolveMarket',
          'id': service,
          'version': '1.2.3',
        },
      ]);
      expect(find.textContaining('set-light'), findsOneWidget);
      await tap(t, find.widgetWithText(FilledButton, '确认'));
      expect(
        arguments('hostManagement').where((a) => a['action'] == 'install'),
        [
          {
            'scope': owner,
            'page': 'serviceCatalog',
            'action': 'install',
            'id': 'reviewed-release',
          },
        ],
      );
      await tab(t, '设备');
      expect(find.text('已装台灯'), findsOneWidget);
    },
  );

  testWidgets('a different service version cannot be confirmed', (t) async {
    result = {
      'action': 'install',
      'kind': 'service',
      'id': service,
      'version': '1.3.0',
    };
    await mount(t);
    await tap(t, find.byTooltip('角色市场'));
    expect(find.textContaining('未通过校验'), findsOneWidget);
    expect(find.widgetWithText(FilledButton, '确认'), findsNothing);
    expect(
      arguments('hostManagement').where((a) => a['action'] == 'install'),
      isEmpty,
    );
  });

  testWidgets('leaving a pending service lookup ignores its late reply', (
    t,
  ) async {
    resolving = Completer<Map>();
    result = {'action': 'install', 'kind': 'service', 'id': service};
    await mount(t);
    await t.tap(find.byTooltip('角色市场'));
    await t.pump();
    await t.pump(const Duration(milliseconds: 350));
    await tap(t, find.widgetWithText(TextButton, '取消'));
    resolving!.completeError(PlatformException(code: 'cancelled'));
    await t.pumpAndSettle();
    expect(t.takeException(), isNull);
    expect(arguments('hostManagement').map((a) => a['action']), [
      'resolveMarket',
      'cancel',
    ]);
  });

  testWidgets('closing service confirmation discards its ticket', (t) async {
    result = {'action': 'install', 'kind': 'service', 'id': service};
    await mount(t);
    await tap(t, find.byTooltip('角色市场'));
    await tap(t, find.widgetWithText(TextButton, '取消'));
    expect(arguments('hostManagement').map((a) => a['action']), [
      'resolveMarket',
      'cancel',
    ]);
  });

  testWidgets(
    'a guest login opens host credentials and clears pending resume if cancelled',
    (t) async {
      signedIn = false;
      result = {'action': 'login', 'tab': 'roles'};
      await mount(t);
      await tap(t, find.byTooltip('角色市场'));
      expect(find.text('登录 PHub'), findsOneWidget);
      await binding.handlePopRoute();
      await t.pumpAndSettle();
      expect(arguments('webMarket').last, {
        'scope': owner,
        'action': 'cancelLogin',
      });
    },
  );

  testWidgets(
    'market login tags the authentication without sending browser data',
    (t) async {
      signedIn = false;
      result = {'action': 'login', 'tab': 'roles'};
      await mount(t);
      await tap(t, find.byTooltip('角色市场'));
      await tap(t, find.text('使用 Google 登录'));
      expect(arguments('hostAccount').last, {
        'scope': owner,
        'page': 'login',
        'action': 'google',
        'resumeMarket': true,
      });
    },
  );

  testWidgets(
    'new engine resumes the market exactly once for a completed login',
    (t) async {
      resume = true;
      await mount(t);
      await tab(t, '设备');
      expect(arguments('webMarket'), [
        {'scope': owner, 'tab': 'resume'},
      ]);
    },
  );

  testWidgets(
    'account replacement discards a late response from the old browser',
    (t) async {
      pending = Completer<Map>();
      await mount(t);
      await tap(t, find.byTooltip('角色市场'));
      expect(arguments('webMarket'), hasLength(1));
      owner = 'other';
      binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
      binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await t.pumpAndSettle();
      pending!.complete({'action': 'install', 'kind': 'app', 'id': app});
      await t.pumpAndSettle();
      expect(arguments('market'), isEmpty);
      expect(arguments('download'), isEmpty);
    },
  );
}
