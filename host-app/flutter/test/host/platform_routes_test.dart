import 'dart:async';

import 'package:phub_desktop/host/services/distribution.dart';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/pages/android_device.dart';
import 'package:phub_desktop/host/services/service_catalog.dart'
    show probeModel;
import 'package:phub_desktop/host/pages/android_routes.dart';
import 'package:phub_desktop/host/pages/score_controls.dart';
import 'package:phub_desktop/host/services/business.dart';
import 'package:phub_desktop/host/services/channel.dart';
import 'package:phub_desktop/host/strings.dart';

void main() {
  const channel = MethodChannel('phub/business/v1');
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  late Business business;
  late List<String> calls;
  late bool scoreboard, inventory;
  bool boundRole = false;
  bool seatEditor = true;

  setUp(() async {
    ServicePresentation.all = [
      ServicePresentation({
        'title': '账本',
        'valueKey': 'balance',
        'valueText': '当前余额  {0}    版本 {1}',
        'version': '2.0.0',
        'apiVersion': 1,
        'unit': '元',
      }),
    ];
    calls = [];
    scoreboard = false;
    inventory = false;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'state') {
        return {
          'scope': 'owner',
          'roles': [],
          'name': '访客',
          'model': 'local',
          'engine': 'local',
          'capabilities': [
            if (scoreboard) ...['scoreSession', 'services'],
            if (inventory) ...[
              'builtInServices',
              'services',
              'videoPreparation',
            ],
            'publicReplays',
            if (seatEditor) 'seatRoles',
            'gameCompanion',
            'apps.replays',
            'bleSession',
            'bleProbe',
            'deviceList',
            'devices',
            'hostPreferences',
            'profile.language',
            'profile.storage',
            'profile.lexicon',
            'profile.api',
            'profile.model',
            'localRoles',
            'roleVoice',
            'profile.voice',
            'roles',
            'role.create',
            'role.directory',
            'apps.home',
            'sessionRecents',
          ],
        };
      }
      final args = call.arguments as Map;
      expect(args['scope'], 'owner');
      if (call.method == 'hostSettings' && args['page'] == 'profile.lexicon') {
        calls.add(args['action'] as String);
        if (args['action'] == 'setCompanionAllowed') {
          return {'companionAllowed': args['allowed']};
        }
        if (args['action'] == 'selectCompanion') {
          expect(args['id'], 'role-2');
          return {'companionRole': 'role-2'};
        }
        return {
          'companionRole': 'role-1',
          'companionAllowed': true,
          'enabled': true,
          'companionApps': [
            {'entryId': 'left', 'title': 'Left', 'roleId': 'role-1'},
            {'entryId': 'right', 'title': 'Right', 'roleId': 'role-1'},
          ],
        };
      }
      if (call.method == 'hostSettings' && args['page'] == 'profile.voice') {
        expect(args['action'], 'read');
        calls.add('read');
        return {
          'mode': 'LTVOX',
          'voices': [
            {'id': 'LTVOX', 'role': true, 'installed': true},
          ],
        };
      }
      if (call.method == 'hostRoles' && args['action'] == 'speak') {
        expect(args['voice'], 'LTVOX');
        calls.add('speak');
        return false;
      }
      expect(call.method, 'hostManagement');
      if (args['page'] == 'apps.replays') {
        final action = args['action'] as String;
        calls.add(action);
        if (action != 'list') expect(args['id'], 'sealed');
        if (action == 'saveMemory') {
          expect(args['seat'], 'A');
          expect(args['text'], '我找到了一封信');
        }
        if (action == 'read' || action == 'saveMemory') {
          return {
            if (boundRole)
              'offers': [
                {'seat': 'A', 'name': '太阳', 'text': '我找到了一封信'},
              ],
            'count': 9,
            'step': args['step'],
            'text': args['step'] == 9 ? '结案说明' : '公开发言',
            'evidence': [3],
          };
        }
        if (action == 'delete') {
          expect(args['also'], boundRole);
          return {'items': []};
        }
        return {
          'items': [
            {
              'id': 'sealed',
              'title': '静音七秒',
              'description': '旁观',
              'hasMemories': false,
            },
          ],
        };
      }
      if (args['page'] == 'services' && scoreboard) {
        final action = args['action'] as String;
        if (action != 'open') {
          expect(args['session'], 'run');
          expect(args['sequence'], calls.length - 1);
        }
        calls.add(action);
        if (action == 'close') return {};
        return {
          if (args['serviceId'] != null) 'serviceId': args['serviceId'],
          'session': 'run',
          'sequence': calls.length - 1,
          'installed': true,
          'enabled': true,
          'running': true,
          'authorized': true,
          'reading': action == 'grantRead',
          'balance': 1,
          'revision': 1,
          'localReady': true,
          'actions': [
            if (action == 'grantRead') 'revokeRead' else 'grantRead',
            'revoke',
          ],
        };
      }
      expect(args['page'], 'devices');
      calls.add(args['action'] as String);
      if (['connect', 'disconnect'].contains(args['action'])) {
        expect(args['id'], 'opaque');
      }
      if (args['action'] == 'probe') {
        expect(args['id'], 'opaque');
        return {'probe': 'scan-session', 'probing': true};
      }
      if (args['action'] == 'cancelProbe' || args['action'] == 'probeStatus') {
        expect(args['id'], 'opaque');
        expect(args['probe'], 'scan-session');
        if (args['action'] == 'cancelProbe') return {};
        return {
          'ticket': 'one-shot',
          'name': '蓝牙耳机',
          'recognition': '已完成只读检测',
          'modelBytes': [32, 77, 49, 0],
          'verified': false,
          'services': [
            {
              'uuid': '180a',
              'characteristics': [
                {'uuid': '2a24', 'properties': 18},
              ],
            },
          ],
        };
      }
      if (args['action'] == 'bind') {
        expect(args['ticket'], 'one-shot');
        expect(args['name'], '耳机别名');
        expect(args.containsKey('binding'), isFalse);
        return {};
      }
      return {
        'scanning': args['action'] == 'scan',
        'items': [
          if (['remember', 'connect', 'disconnect'].contains(args['action']))
            {
              'id': 'opaque',
              'title': '耳机',
              'description': '未连接',
              'remembered': true,
              'available': false,
              'reconnectable': true,
              'pending': args['action'] == 'connect',
            },
          if (['scan', 'forget'].contains(args['action']))
            {
              'id': 'opaque',
              'title': '耳机',
              'description': '可以连接',
              'remembered': args['action'] == 'remember',
            },
        ],
      };
    });
    business = Business();
    await business.refresh();
  });
  tearDown(() {
    business.dispose();
    messenger.setMockMethodCallHandler(channel, null);
  });

  test(
    'Offline service inventory includes protected avatar and video rows',
    () async {
      inventory = true;
      await business.refresh();
      final rows = await business.connectedItems(true);
      expect(rows.map((r) => r['id']), [
        '74e207ce-cac6-4e55-b582-c8648abc5cc9',
        'phub.video',
      ]);
      expect(rows.every((r) => r['builtIn'] == true), isTrue);
      expect(rows.last['connected'], isTrue);
      await expectLater(
        business.openLocalService('phub.video'),
        throwsA(isA<PlatformException>()),
      );
    },
  );

  test(
    'Partial host routes only advertised pages without Android plugins',
    () async {
      final pages = <String>[];
      business.androidRouter = (page, _) async {
        pages.add(page);
      };
      for (final page in [
        'roles',
        'profile.language',
        'profile.storage',
        'profile.lexicon',
        'profile.api',
        'profile.model',
        'profile.voice',
        'devices',
        'apps.home',
      ]) {
        await business.openNativePage(page);
      }
      await business.rolePage('role.directory');
      expect(pages, [
        'roles',
        'profile.language',
        'profile.storage',
        'profile.lexicon',
        'profile.api',
        'profile.model',
        'profile.voice',
        'devices',
        'apps.home',
        'role.directory',
      ]);
      await expectLater(
        business.androidCall('hostManagement', {'page': 'services'}),
        throwsA(isA<PlatformException>()),
      );
      await expectLater(
        business.androidCall('hostSettings', {'page': 'profile.network'}),
        throwsA(isA<PlatformException>()),
      );
    },
  );

  test(
    'Role audition uses the scoped business channel and accepts stop',
    () async {
      final state = await business.androidCall('hostSettings', {
        'page': 'profile.voice',
        'action': 'read',
      });
      expect(state['mode'], 'LTVOX');
      final stopped = await business.androidCall('hostRoles', {
        'page': 'role.edit',
        'action': 'speak',
        'voice': 'LTVOX',
      });
      expect(stopped, isEmpty);
      expect(calls, ['read', 'speak']);
    },
  );

  test(
    'Changing the ICE-X role preserves the current dictionary settings',
    () async {
      final before = await business.androidCall('hostSettings', {
        'page': 'profile.lexicon',
        'action': 'read',
      });
      expect(before['companionRole'], 'role-1');
      final selected = await business.androidCall('hostSettings', {
        'page': 'profile.lexicon',
        'action': 'selectCompanion',
        'id': 'role-2',
      });
      expect(selected['companionRole'], 'role-2');
      expect(selected['enabled'], true);
      expect(calls, ['read', 'selectCompanion']);
    },
  );

  test('revoking game access preserves dictionary and role choices', () async {
    Future<Map> change(String action, [bool? allowed]) => business.androidCall(
      'hostSettings',
      {'page': 'profile.lexicon', 'action': action, 'allowed': ?allowed},
    );
    final before = await change('read');
    expect(before['companionAllowed'], isTrue);
    final disabled = await change('setCompanionAllowed', false);
    expect(disabled['companionAllowed'], isFalse);
    expect(disabled['enabled'], isTrue);
    expect(disabled['companionApps'], before['companionApps']);
    expect(
      (await change('setCompanionAllowed', true))['companionAllowed'],
      isTrue,
    );
    expect(calls, ['read', 'setCompanionAllowed', 'setCompanionAllowed']);
  });

  test(
    'Changing one companion keeps other game roles and dictionary',
    () async {
      await business.androidCall('hostSettings', {
        'page': 'profile.lexicon',
        'action': 'read',
      });
      final state = await business.androidCall('hostSettings', {
        'page': 'profile.lexicon',
        'action': 'selectCompanion',
        'entryId': 'right',
        'id': 'role-2',
      });
      expect(state['enabled'], true);
      expect(state['companionApps'], [
        {'entryId': 'left', 'title': 'Left', 'roleId': 'role-1'},
        {'entryId': 'right', 'title': 'Right', 'roleId': 'role-2'},
      ]);
    },
  );

  Widget inspection() => MaterialApp(
    home: Builder(
      builder: (context) => Scaffold(
        body: TextButton(
          onPressed: () => Navigator.of(context).push<String>(
            MaterialPageRoute(
              builder: (_) => AndroidDevicePage(
                business,
                nearby: true,
                device: const {'title': '耳机', 'id': 'opaque'},
              ),
            ),
          ),
          child: const Text('查看'),
        ),
      ),
    ),
  );

  test('Model Number is optional bounded UTF-8, never a device identifier', () {
    expect(probeModel([32, 77, 49, 0]), 'M1');
    for (final invalid in [
      null,
      [],
      [0xff],
      [65, 0, 66],
      [10, 66],
      [256],
      List.filled(129, 65),
    ]) {
      expect(probeModel(invalid), isNull);
    }
  });

  testWidgets('BLE probe only saves a local name after confirmation', (
    t,
  ) async {
    await t.pumpWidget(inspection());
    await t.tap(find.text('查看'));
    await t.pumpAndSettle();
    expect(calls, isEmpty);
    await t.tap(find.text('只读检测设备'));
    await t.pumpAndSettle();
    expect(calls, ['probe', 'probeStatus']);
    expect(find.text('关联'), findsNothing);
    expect(find.textContaining('M1 ·'), findsOneWidget);
    await t.tap(
      find.descendant(
        of: find.widgetWithText(ExpansionTile, '180a'),
        matching: find.byIcon(CupertinoIcons.chevron_down),
      ),
    );
    await t.pumpAndSettle();
    expect(
      find.byWidgetPredicate(
        (w) => w is SelectableText && w.data == '2a24 · 读取 · 通知',
      ),
      findsOneWidget,
    );
    await t.enterText(find.byType(TextField), '耳机别名');
    await t.ensureVisible(find.text('保存设备记录'));
    await t.tap(find.text('保存设备记录'));
    await t.pumpAndSettle();
    expect(calls, isNot(contains('bind')));
    await t.tap(find.text('确认'));
    await t.pumpAndSettle();
    expect(calls, ['probe', 'probeStatus', 'bind', 'cancelProbe']);
  });

  testWidgets('Closing the probe page releases its own inspection token', (
    t,
  ) async {
    await t.pumpWidget(inspection());
    await t.tap(find.text('查看'));
    await t.pumpAndSettle();
    await t.tap(find.text('只读检测设备'));
    await t.pumpAndSettle();
    await t.pageBack();
    await t.pumpAndSettle();
    expect(calls, ['probe', 'probeStatus', 'cancelProbe']);
  });

  test(
    'single-service selection also rejects a different service id',
    () async {
      ServicePresentation.all = [
        ServicePresentation({'id': 'a', 'title': 'First'}),
      ];
      scoreboard = true;
      await business.refresh();
      await expectLater(
        business.scoreAction('open', serviceId: 'b'),
        throwsA(isA<PlatformException>()),
      );
      expect(calls, isEmpty);
      await business.scoreAction('open', serviceId: 'a');
      expect(business.score?['serviceId'], 'a');
      await expectLater(
        business.scoreAction('open', serviceId: 'b'),
        throwsA(isA<PlatformException>()),
      );
      expect(calls, ['open']);
    },
  );

  test('A counter grant cannot be moved to another service', () async {
    ServicePresentation.all = [
      ServicePresentation({'id': 'a', 'title': 'First'}),
      ServicePresentation({'id': 'b', 'title': 'Second'}),
    ];
    scoreboard = true;
    await business.refresh();
    await business.scoreAction('open', serviceId: 'b');
    expect(business.score?['serviceId'], 'b');
    expect(
      ServicePresentation.forId(business.score?['serviceId']).fields['title'],
      'Second',
    );
    await expectLater(
      business.scoreAction('open', serviceId: 'a'),
      throwsA(isA<PlatformException>()),
    );
    expect(calls, ['open']);
    await business.scoreAction('close');
    await business.scoreAction('open', serviceId: 'a');
    expect(business.score?['serviceId'], 'a');
  });

  for (final english in [false, true]) {
    testWidgets(
      'counter actions use the selected profile even without labels (English: $english)',
      (t) async {
        ServicePresentation.all = [
          ServicePresentation({
            'id': 'a',
            'title': 'Other',
            'minimum': 0,
            'step': 1,
          }),
          ServicePresentation({
            'id': 'b',
            'title': '计数',
            'minimum': 3,
            'step': 2,
            'apiVersion': 1,
            'version': '1.2.0',
            'valueKey': 'rounds',
            'en': {
              'title': 'Counter',
              'step': 88,
              'minimum': 44,
              'valueKey': 'revision',
              'labels': {'increment': 'Next pair', 'revoke': 'Wrong'},
            },
          }),
        ];
        scoreboard = true;
        await business.refresh();
        await business.scoreAction('open', serviceId: 'b');
        final data = business.score!;
        data['rounds'] = 5;
        data['actions'] = ['increment', 'reset', 'revoke'];
        await t.pumpWidget(
          MaterialApp(
            localizationsDelegates: const [
              HostStrings.delegate,
              ...GlobalMaterialLocalizations.delegates,
            ],
            supportedLocales: const [Locale('zh'), Locale('en')],
            locale: Locale(english ? 'en' : 'zh'),
            home: Scaffold(body: ScoreControls(business: business)),
          ),
        );
        await t.pumpAndSettle();
        expect(find.text(english ? 'Next pair' : '增加 2'), findsOneWidget);
        expect(find.text(english ? 'Reset to 3' : '重置为 3'), findsOneWidget);
        expect(find.text('5'), findsOneWidget);
        expect(find.text('Wrong'), findsNothing);
        expect(find.byKey(const ValueKey('score-grantRead')), findsNothing);
        await t.tap(find.byKey(const ValueKey('score-reset')));
        await t.pumpAndSettle();
        expect(calls, ['open', 'reset']);
        expect(business.score?['serviceId'], 'b');
        expect(business.score?['sequence'], 1);
      },
    );
  }

  testWidgets(
    'a stopped counter cannot display session metadata as its value',
    (t) async {
      ServicePresentation.all = [
        ServicePresentation({
          'id': 'a',
          'title': 'Counter',
          'valueKey': 'session',
          'version': '1.0.0',
          'apiVersion': 1,
        }),
      ];
      scoreboard = true;
      await business.refresh();
      await business.scoreAction('open', serviceId: 'a');
      business.score!['running'] = false;
      await t.pumpWidget(
        MaterialApp(
          home: Scaffold(body: ScoreControls(business: business)),
        ),
      );
      expect(find.textContaining('run'), findsNothing);
      expect(find.textContaining('已启用'), findsWidgets);
    },
  );

  test('Closing the native window retires its score controls', () async {
    scoreboard = true;
    await business.refresh();
    await business.nativePage('services');
    await messenger.handlePlatformMessage(
      channel.name,
      const StandardMethodCodec().encodeMethodCall(
        const MethodCall('scoreChanged', {
          'scope': 'owner',
          'value': {
            'session': 'run',
            'sequence': 1,
            'closed': true,
            'actions': [],
          },
        }),
      ),
      (_) {},
    );
    expect(business.score, isNull);
    expect(business.scoreExpanded, isFalse);
  });

  testWidgets('Score controls keep the grant revocable after collapsing', (
    tester,
  ) async {
    await expectLater(
      business.scoreAction('open'),
      throwsA(isA<PlatformException>()),
    );
    scoreboard = true;
    await business.refresh();
    await business.nativePage('services');
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: ListenableBuilder(
            listenable: business,
            builder: (_, _) => ScoreControls(business: business),
          ),
        ),
      ),
    );
    expect(find.textContaining('当前余额  1'), findsOneWidget);
    await tester.tap(find.text('允许小皮读取一次'));
    await tester.pumpAndSettle();
    expect(find.byTooltip('展开账本'), findsOneWidget);
    for (final update in [
      {'scope': 'other', 'session': 'run', 'sequence': 20},
      {'scope': 'owner', 'session': 'previous', 'sequence': 20},
      {'scope': 'owner', 'session': 'run', 'sequence': 0},
    ]) {
      await messenger.handlePlatformMessage(
        channel.name,
        const StandardMethodCodec().encodeMethodCall(
          MethodCall('scoreChanged', {
            'scope': update['scope'],
            'value': {...update, 'actions': [], 'reading': false},
          }),
        ),
        (_) {},
      );
    }
    expect(business.score?['reading'], true);
    await tester.tap(find.text('撤销小皮读取权限'));
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('关闭账本'));
    await tester.pumpAndSettle();
    expect(calls, ['open', 'grantRead', 'revokeRead', 'close']);
    expect(business.score, isNull);
  });

  for (final (bound, editor) in [(false, true), (true, true), (true, false)]) {
    testWidgets(
      !editor
          ? 'Bound replay saves even when the host has no seat editor'
          : bound
          ? 'Bound replay saves only after approval and supports linked deletion'
          : 'Unbound replay supports steps without role memory deletion',
      (t) async {
        boundRole = bound;
        seatEditor = editor;
        addTearDown(() {
          boundRole = false;
          seatEditor = true;
        });
        await business.refresh();
        await t.pumpWidget(
          MaterialApp(
            home: Builder(
              builder: (context) {
                business.androidRouter = (page, id) => openAndroidPage(
                  context,
                  business,
                  const HostChannel(),
                  page,
                  id,
                );
                return Scaffold(
                  body: TextButton(
                    onPressed: () => business.nativePage('apps.replays'),
                    child: const Text('打开'),
                  ),
                );
              },
            ),
          ),
        );
        Future<void> tap(String label) async {
          await t.tap(find.text(label).last);
          await t.pumpAndSettle();
        }

        await tap('打开');
        await tap('静音七秒');
        expect(find.text('公开发言'), findsOneWidget);
        await tap('第 4 步回顾');
        expect(find.textContaining('第 4 步'), findsWidgets);
        await tap('查看总结');
        expect(find.text('结案说明'), findsOneWidget);
        if (bound) {
          await tap('保存经历 · A 席 太阳');
          await tap('取消');
          expect(calls, isNot(contains('saveMemory')));
          await tap('保存经历 · A 席 太阳');
          await tap('确认并允许引用');
        } else {
          expect(find.textContaining('保存经历'), findsNothing);
        }
        await tap('删除本局');
        expect(find.text('同时删除经历'), bound ? findsOneWidget : findsNothing);
        await tap(bound ? '同时删除经历' : '删除本局');
        expect(calls, [
          'list',
          'read',
          'read',
          'read',
          if (bound) 'saveMemory',
          'delete',
        ]);
        expect(find.text('还没有已完成的对局'), findsOneWidget);
      },
    );
  }
  Future<void> openDevices(WidgetTester t, {bool english = false}) async {
    await t.pumpWidget(
      MaterialApp(
        localizationsDelegates: const [
          HostStrings.delegate,
          ...GlobalMaterialLocalizations.delegates,
        ],
        supportedLocales: const [Locale('zh'), Locale('en')],
        locale: Locale(english ? 'en' : 'zh'),
        home: Builder(
          builder: (context) {
            business.androidRouter = (page, id) => openAndroidPage(
              context,
              business,
              const HostChannel(),
              page,
              id,
            );
            return Scaffold(
              body: TextButton(
                onPressed: () => business.openNativePage('devices'),
                child: const Text('打开'),
              ),
            );
          },
        ),
      ),
    );
    await t.tap(find.text('打开'));
    await t.pumpAndSettle();
  }

  for (final english in [false, true]) {
    testWidgets(
      'Android scan (english=$english) shows the full name and accepts taps during a pending poll',
      (t) async {
        await t.binding.setSurfaceSize(const Size(320, 640));
        addTearDown(() => t.binding.setSurfaceSize(null));
        const name = 'NGML/bC1bmueim+jRpWRlbcwg-12345678901234567890';
        final poll = Completer<Map>();
        var polls = 0;
        messenger.setMockMethodCallHandler(channel, (call) async {
          if (call.method == 'state') {
            return {
              'scope': 'owner',
              'roles': [],
              'name': '访客',
              'model': 'local',
              'engine': 'local',
              'capabilities': ['flutterPages', 'deviceList', 'devices'],
            };
          }
          final action = call.arguments['action'] as String;
          if (action == 'list' && calls.contains('scan')) {
            polls++;
            return poll.future;
          }
          calls.add(action);
          return {
            'scanning': action == 'scan',
            'nearby': [
              if (action == 'scan') ...[
                {'id': 'a', 'title': name, 'description': '-65 dBm'},
                {'id': 'b', 'title': '耳机', 'description': '-70 dBm'},
              ],
            ],
          };
        });
        await business.refresh();
        await openDevices(t, english: english);
        await t.tap(find.text(english ? 'Scan nearby' : '扫描附近设备'));
        await t.pumpAndSettle();
        expect(
          find.text(english ? 'Available devices' : '可用设备'),
          findsOneWidget,
        );
        expect(t.getSize(find.text(name)).height, greaterThan(30));
        await t.pump(const Duration(seconds: 1));
        await t.pump();
        await t.tap(find.text(name));
        await t.pumpAndSettle();
        expect(
          find.text(english ? 'Add Bluetooth device' : '添加蓝牙设备'),
          findsOneWidget,
        );
        expect(find.text(name), findsOneWidget);
        expect(calls, ['list', 'scan', 'stop']);
        poll.complete({'scanning': true, 'nearby': []});
        await t.pump();
        await t.pump(const Duration(seconds: 2));
        expect(polls, 1);
        await t.pumpWidget(const SizedBox());
      },
    );
  }
  testWidgets('BLE page lists passively and closes the session on exit', (
    t,
  ) async {
    await openDevices(t);
    expect(calls, ['list']);
    await t.tap(find.text('扫描附近设备'));
    await t.pumpAndSettle();
    expect(find.text('耳机'), findsOneWidget);
    expect(find.text('解除配对'), findsNothing);
    await t.tap(find.byTooltip('记住设备'));
    await t.pumpAndSettle();
    await t.tap(find.text('连接'));
    await t.pumpAndSettle();
    await t.tap(find.text('取消连接'));
    await t.pumpAndSettle();
    await t.tap(find.byTooltip('移除设备记录'));
    await t.pumpAndSettle();
    await t.tap(find.widgetWithText(FilledButton, '移除设备记录'));
    await t.pumpAndSettle();
    await t.tap(find.text('连接'));
    await t.pumpAndSettle();
    await t.tap(find.byType(BackButton));
    await t.pumpAndSettle();
    expect(calls, [
      'list',
      'scan',
      'remember',
      'connect',
      'disconnect',
      'forget',
      'connect',
      'close',
    ]);
  });
}
