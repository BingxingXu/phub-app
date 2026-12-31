import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/pages/android_routes.dart';
import 'package:phub_desktop/host/pages/profile_page.dart';
import 'package:phub_desktop/host/services/business.dart';
import 'package:phub_desktop/host/services/channel.dart';

void main() {
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  const channel = MethodChannel('phub/business/v1');
  late Business business;
  late Map<String, dynamic> state;
  late List<MethodCall> calls;
  late List<bool> stores;
  Future<bool> Function(String id)? open;

  setUp(() {
    open = null;
    calls = [];
    stores = [];
    state = {
      'scope': 'one',
      'name': '测试',
      'signedIn': false,
      'localReady': true,
      'engine': 'local',
      'model': 'Qwen',
      'roles': [],
      'capabilities': [],
    };
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      switch (call.method) {
        case 'state':
          return state;
        case 'nativePage':
          if (open != null) return open!(call.arguments['page']);
          return true;
        case 'settings':
          state.addAll(Map<String, dynamic>.from(call.arguments));
          return true;
        default:
          return true;
      }
    });
    business = Business();
  });

  tearDown(() {
    messenger.setMockMethodCallHandler(channel, null);
    business.dispose();
  });

  Future<void> show(WidgetTester t, List<String> capabilities) async {
    state['capabilities'] = capabilities;
    await business.refresh();
    await t.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: ListenableBuilder(
            listenable: business,
            builder: (_, _) => ProfilePage(
              business: business,
              store: (downloads) async => stores.add(downloads),
            ),
          ),
        ),
      ),
    );
    await t.pumpAndSettle();
  }

  Future<void> select(WidgetTester t, String label) async {
    final item = find.text(label);
    await t.scrollUntilVisible(item, 160);
    await t.pumpAndSettle();
    await t.tap(item);
    await t.pumpAndSettle();
  }

  testWidgets(
    'Android opens each original profile route and updates summaries',
    (t) async {
      const pages = {
        '测试': 'profile.account',
        '外观': 'profile.appearance',
        '语言': 'profile.language',
        '对话模型': 'profile.model',
        '语音模型': 'profile.voice',
        '陪玩词典': 'profile.lexicon',

        '下载与分析': 'profile.videos',
        '数据与缓存': 'profile.storage',
        '应用代理': 'profile.network',
      };
      state.addAll({
        'signedIn': true,
        'appVersion': '1.2.3',
        'profileDetails': {'profile.language': '跟随系统'},
      });
      open = (page) async {
        if (page == 'profile.language') {
          state['profileDetails'] = {'profile.language': '简体中文'};
        }
        return true;
      };
      await show(t, [
        ...pages.values,
        'profile.api',
        'apps.replays',
        'profile.profile',
        'profile.redeem',
        'roles',
        'settings',
        'voice',
      ]);
      expect(find.text('退出'), findsNothing);
      expect(find.text('管理角色'), findsNothing);
      expect(find.text('最近对局'), findsNothing);
      expect(find.text('编辑资料'), findsNothing);
      expect(find.text('兑换码充值'), findsNothing);
      expect(find.text('账号管理'), findsNothing);
      expect(find.text('推理方式'), findsNothing);
      expect(find.text('自定义 API'), findsNothing);
      expect(find.text('语音识别模型'), findsOneWidget);
      expect(find.text('对话模型'), findsOneWidget);
      expect(find.text('跟随系统'), findsOneWidget);
      for (final entry in pages.entries) {
        calls.clear();
        await select(t, entry.key);
        expect(calls.map((c) => c.method), ['nativePage', 'state']);
        expect(calls.first.arguments, {'scope': 'one', 'page': entry.value});
        if (entry.value == 'profile.language') {
          expect(find.text('简体中文'), findsOneWidget);
        }
      }
      expect(find.text('更多设置'), findsNothing);
      expect(find.textContaining('1.2.3'), findsOneWidget);
      expect(t.takeException(), isNull);
    },
  );

  testWidgets(
    'Mine shows account cache before refreshing and keeps balance offline',
    (t) async {
      state['signedIn'] = true;
      final pending = Completer<Map>();
      messenger.setMockMethodCallHandler(channel, (call) async {
        if (call.method == 'state') return state;
        final args = call.arguments as Map;
        expect(call.method, 'hostAccount');
        expect(args['scope'], 'one');
        if (args['page'] == 'profile.profile') {
          if (args['action'] == 'cached') return {'name': '缓存昵称'};
          return pending.future;
        }
        if (args['action'] == 'cached') return {'balance': '86,081.794'};
        throw PlatformException(code: 'offline');
      });
      await show(t, [
        'flutterPages',
        'profileCache',
        'profile.account',
        'profile.profile',
        'profile.redeem',
      ]);
      expect(find.text('缓存昵称'), findsOneWidget);
      expect(find.text('积分余额 86,081'), findsOneWidget);
      pending.complete({'name': '最新昵称'});
      await t.pumpAndSettle();
      expect(find.text('最新昵称'), findsOneWidget);
      expect(find.text('积分余额 86,081'), findsOneWidget);
    },
  );

  testWidgets('Balance updates only after a successful read and stays scoped', (
    t,
  ) async {
    state['signedIn'] = true;
    final pending = Completer<Map>();
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'state') return state;
      if (call.arguments['scope'] != 'one') return {};
      if (call.arguments['action'] == 'cached') return {'balance': '9.99'};
      return pending.future;
    });
    await show(t, [
      'flutterPages',
      'profileCache',
      'profile.account',
      'profile.redeem',
    ]);
    expect(find.text('积分余额 9'), findsOneWidget);
    pending.complete({'balance': '10.08'});
    await t.pumpAndSettle();
    expect(find.text('积分余额 10'), findsOneWidget);
    state['scope'] = 'two';
    await business.refresh();
    await t.pumpAndSettle();
    expect(find.text('积分余额 10'), findsNothing);
  });

  testWidgets('Nested redemption refreshes the single account row', (t) async {
    state['signedIn'] = true;
    var balance = '9.12';
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'state') return state;
      final args = call.arguments as Map;
      if (args['page'] == 'profile.account') {
        return {'email': 'a@example.org', 'signedIn': true, 'configured': true};
      }
      if (args['page'] == 'profile.profile') return {'name': '小雨'};
      if (args['action'] == 'redeem') balance = '25.79';
      return {'balance': balance, 'redeemed': args['action'] == 'redeem'};
    });
    await show(t, [
      'flutterPages',
      'profileCache',
      'profile.account',
      'profile.redeem',
      'profile.profile',
    ]);
    business.androidRouter = (page, roleId) => openAndroidPage(
      t.element(find.byType(ProfilePage)),
      business,
      const HostChannel(),
      page,
      roleId,
    );
    await select(t, '积分余额 9');
    expect(find.text('编辑资料'), findsOneWidget);
    await select(t, '兑换码充值');
    await t.enterText(find.byType(TextField), 'valid');
    await t.pump();
    await t.tap(find.text('兑换'));
    await t.pumpAndSettle();
    for (var i = 0; i < 2; i++) {
      await t.pageBack();
      await t.pumpAndSettle();
    }
    expect(find.text('积分余额 25'), findsOneWidget);
    expect(find.text('兑换码充值'), findsNothing);
  });

  testWidgets(
    'NeuTTS and sample are one choice and custom names are required',
    (t) async {
      String mode = 'LTVOX';
      String? sample;
      messenger.setMockMethodCallHandler(channel, (call) async {
        if (call.method == 'state') return state;
        final args = call.arguments as Map;
        calls.add(call);
        if (args['action'] == 'select') {
          mode = args['id'];
          sample = args['sample'];
        }
        return {
          'mode': mode,
          'online': false,
          'systemOnly': true,
          'sample': sample,
          'voices': [
            for (final id in ['LTVOX', 'TINY_MALE', 'NEUTTS'])
              {
                'id': id,
                'title': id == 'TINY_MALE' ? 'Tiny Mix' : id,
                'label': 'test',
                'installed': true,
                'sample': id == 'NEUTTS',
              },
          ],
          'samples': [
            {'id': 'a', 'name': '小雨'},
          ],
        };
      });
      await show(t, ['flutterPages', 'profile.voice']);
      business.androidRouter = (page, roleId) => openAndroidPage(
        t.element(find.byType(ProfilePage)),
        business,
        const HostChannel(),
        page,
        roleId,
      );
      await select(t, '语音模型');
      expect(find.text('LtVox-内置女声'), findsNWidgets(2));
      expect(find.text('Tiny Mix-test'), findsOneWidget);
      expect(find.text('NeuTTS Mini 1-女声'), findsOneWidget);
      await select(t, 'NeuTTS Mini 1-小雨');
      expect(mode, 'NEUTTS');
      expect(sample, 'a');
      await select(t, '导入声音');
      final importButton = find.text('选择 WAV / MP3 并导入');
      await t.ensureVisible(importButton);
      await t.pumpAndSettle();
      await t.tap(importButton);
      await t.pumpAndSettle();
      expect(find.text('请输入不重复的音色名称'), findsOneWidget);
      expect(calls.where((c) => c.arguments['action'] == 'import'), isEmpty);
      await t.pageBack();
      await t.pumpAndSettle();
    },
  );

  testWidgets('ASR includes both languages without a separate video download', (
    t,
  ) async {
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'state') return state;
      return {'prepSupported': true};
    });
    await show(t, ['flutterPages', 'profile.videos']);
    await select(t, '语音识别模型');
    expect(find.text('TinyASR · 中文'), findsOneWidget);
    expect(find.text('TinyASR · English'), findsOneWidget);
    expect(find.text('SenseVoice'), findsNothing);
  });

  for (final voice in [true, false]) {
    testWidgets(
      'Cloud ${voice ? "speech" : "chat"} loads automatically and preserves cached choices',
      (t) async {
        final page = voice ? 'profile.voice' : 'profile.model';
        state['signedIn'] = true;
        final pending = Completer<Map>();
        var loads = 0;
        String? selected;
        messenger.setMockMethodCallHandler(channel, (call) async {
          if (call.method == 'state') return state;
          final args = call.arguments as Map;
          expect(args['page'], page);
          if (args['action'] == 'cloudList') {
            if (++loads == 1) return pending.future;
            throw PlatformException(code: 'offline');
          }
          if (args['action'] == 'cloud') selected = args['id'];
          return {
            'cloud': true,
            'cloudRefresh': selected == null,
            'online': false,
            'mode': selected == null ? 'LTVOX' : 'PHUB',
            'engine': 'cloud',
            'selected': selected,
            'label': '当前音色',
            'cloudModels': [
              {'id': 'model', 'label': selected == null ? '缓存模型' : '最新模型'},
            ],
          };
        });
        await show(t, ['flutterPages', page]);
        business.androidRouter = (page, roleId) => openAndroidPage(
          t.element(find.byType(ProfilePage)),
          business,
          const HostChannel(),
          page,
          roleId,
        );
        await select(t, voice ? '语音模型' : '对话模型');
        if (voice) {
          expect(loads, 0);
          await select(t, 'PHub 云端');
        }
        expect(loads, 1);
        expect(find.text('缓存模型'), findsOneWidget);
        if (!voice) expect(find.text('跟随推荐（缓存模型）'), findsOneWidget);
        pending.complete({
          'cloudModels': [
            {'id': 'model', 'label': '最新模型'},
          ],
        });
        await t.pumpAndSettle();
        if (!voice) expect(find.text('跟随推荐（最新模型）'), findsOneWidget);
        await select(t, '最新模型');
        expect(selected, 'model');
        await select(t, '刷新云端模型列表');
        expect(loads, 2);
        expect(find.text('最新模型'), findsOneWidget);
        expect(
          t.widget<ListTile>(find.widgetWithText(ListTile, '最新模型')).selected,
          isTrue,
        );
        await t.pageBack();
        await t.pumpAndSettle();
        if (voice) {
          await t.pageBack();
          await t.pumpAndSettle();
        }
        await select(t, voice ? '语音模型' : '对话模型');
        if (voice) await select(t, 'PHub 云端');
        expect(loads, 2);
        expect(find.text('最新模型'), findsOneWidget);
        await t.pageBack();
        await t.pumpAndSettle();
      },
    );
  }

  testWidgets('Switching owners drops the old snapshot and pending read', (
    t,
  ) async {
    state['signedIn'] = true;
    final pending = Completer<Map>();
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'state') return state;
      if (call.arguments['scope'] == 'two') return {};
      if (call.arguments['action'] == 'cached') return {'name': '旧账号'};
      return pending.future;
    });
    await show(t, ['flutterPages', 'profileCache', 'profile.profile']);
    expect(find.text('旧账号'), findsOneWidget);
    state.addAll({'scope': 'two', 'name': '新账号'});
    await business.refresh();
    await t.pumpAndSettle();
    expect(find.text('旧账号'), findsNothing);
    pending.complete({'name': '旧资料'});
    await t.pumpAndSettle();
    expect(find.text('新账号'), findsOneWidget);
    expect(find.text('旧资料'), findsNothing);
  });

  testWidgets('guest access and pending native operations stay scoped', (
    t,
  ) async {
    final pending = Completer<bool>();
    open = (_) => pending.future;
    await show(t, [
      'profile.account',
      'profile.profile',
      'profile.redeem',
      'profile.language',
    ]);
    expect(find.text('编辑资料'), findsNothing);
    expect(find.text('兑换码充值'), findsNothing);
    expect(find.text('登录'), findsNothing);
    await t.tap(find.text('语言'));
    await t.pump();
    expect(find.byType(LinearProgressIndicator), findsNothing);
    await t.tap(find.text('账号管理'));
    expect(calls.where((c) => c.method == 'nativePage'), hasLength(1));
    pending.completeError(PlatformException(code: 'unavailable'));
    await t.pumpAndSettle();
    expect(find.text('此设备暂不支持这项功能。'), findsOneWidget);
    expect(find.byType(LinearProgressIndicator), findsNothing);
  });

  testWidgets('signed in desktop can select an available cloud model', (
    t,
  ) async {
    state.addAll({'signedIn': true, 'cloudReady': true});
    await show(t, ['login']);
    await select(t, '对话模型');
    await t.tap(find.text('PHub 云端'));
    await t.pumpAndSettle();
    expect(business.engine, 'cloud');
  });

  testWidgets('desktop guest cannot use a stale cloud flag', (t) async {
    state['cloudReady'] = true;
    await show(t, ['market', 'downloads', 'roles', 'voice', 'login']);
    expect(find.text('账号管理'), findsNothing);
    expect(find.text('语言'), findsNothing);
    expect(find.text('语音模型'), findsNothing);
    await select(t, '对话模型');
    await t.tap(find.text('PHub 云端'));
    await t.pumpAndSettle();
    expect(business.engine, 'local');
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    expect(find.text('朗读回复'), findsNothing);
    expect(find.text('退出'), findsNothing);
    expect(find.text('管理角色'), findsNothing);
    expect(find.text('编辑资料'), findsNothing);
    expect(find.text('兑换码充值'), findsNothing);
    expect(find.text('账号管理'), findsNothing);
    expect(find.text('应用市场'), findsNothing);
    expect(find.text('下载管理'), findsNothing);
    expect(stores, isEmpty);
  });

  testWidgets(
    'My settings never shows domain grants and supports legacy model installation',
    (t) async {
      state['localReady'] = false;
      await show(t, ['permissions', 'settings', 'modelInstall']);
      await select(t, '对话模型');
      await t.tap(find.text('安装本地模型'));
      await t.pumpAndSettle();
      expect(calls.singleWhere((c) => c.method == 'installModel').arguments, {
        'scope': 'one',
      });
      expect(find.text('网络授权'), findsNothing);
      await select(t, '更多设置');
      expect(
        calls.singleWhere((c) => c.method == 'nativePage').arguments['page'],
        'settings',
      );
    },
  );

  testWidgets(
    'Returning from a Flutter preference leaves the shell and history alone',
    (t) async {
      messenger.setMockMethodCallHandler(channel, (call) async {
        calls.add(call);
        if (call.method == 'state') return state;
        if (call.method == 'history') return [];
        if (call.method == 'hostSettings') return {'value': ''};
        throw UnimplementedError(call.method);
      });
      state['roles'] = [
        {'id': 'local', 'name': '小皮'},
      ];
      await show(t, ['flutterPages', 'profile.language']);
      business.androidRouter = (page, roleId) => openAndroidPage(
        t.element(find.byType(ProfilePage)),
        business,
        const HostChannel(),
        page,
        roleId,
      );
      calls.clear();
      await select(t, '语言');
      expect(find.text('English'), findsOneWidget);
      await t.pageBack();
      await t.pump();
      await t.pump(const Duration(milliseconds: 260));
      expect(find.text('English'), findsNothing);
      await t.pumpAndSettle();
      expect(find.text('我的'), findsOneWidget);
      expect(calls.map((c) => c.method), ['hostSettings']);
      expect(calls.single.arguments['action'], 'read');
    },
  );

  testWidgets(
    'Account edit updates My summary after the route exits, not on a read-only visit',
    (t) async {
      state['signedIn'] = true;
      var name = '小雨';
      messenger.setMockMethodCallHandler(channel, (call) async {
        calls.add(call);
        if (call.method == 'state') return state;
        if (call.method != 'hostAccount') throw UnimplementedError(call.method);
        final args = call.arguments as Map;
        if (args['action'] == 'save') name = args['name'] as String;
        return {'name': name, 'bio': '', 'version': '1'};
      });
      await show(t, ['flutterPages', 'profileCache', 'profile.profile']);
      business.androidRouter = (page, roleId) => openAndroidPage(
        t.element(find.byType(ProfilePage)),
        business,
        const HostChannel(),
        page,
        roleId,
      );
      await select(t, '编辑资料');
      calls.clear();
      await t.pageBack();
      await t.pumpAndSettle();
      expect(calls, isEmpty);
      await select(t, '编辑资料');
      await t.enterText(find.byType(TextField).first, '新名字');
      await t.pump();
      await t.tap(find.text('保存资料'));
      await t.pumpAndSettle();
      calls.clear();
      await t.pageBack();
      await t.pump();
      await t.pump(const Duration(milliseconds: 90));
      expect(calls, isEmpty);
      await t.pumpAndSettle();
      expect(find.text('新名字'), findsOneWidget);
      expect(calls.every((c) => c.method == 'hostAccount'), isTrue);
    },
  );

  testWidgets('projection install is scoped and separate from text readiness', (
    t,
  ) async {
    state['localReady'] = true;
    await show(t, ['visionInstall']);
    await select(t, '对话模型');
    expect(find.text('安装本地模型'), findsNothing);
    await t.tap(find.text('安装视觉投影文件'));
    await t.pumpAndSettle();
    expect(calls.singleWhere((c) => c.method == 'installVision').arguments, {
      'scope': 'one',
    });
  });

  testWidgets(
    'unsupported engines are read-only without installation capability',
    (t) async {
      state['localReady'] = false;
      await show(t, []);
      await select(t, '对话模型');
      expect(find.byType(SimpleDialog), findsNothing);
      expect(find.text('安装本地模型'), findsNothing);
      expect(find.text('更多设置'), findsNothing);
      expect(calls.map((c) => c.method), ['state']);
    },
  );

  testWidgets('compact, large type and logout after an identity change', (
    t,
  ) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(320, 720);
    t.platformDispatcher.textScaleFactorTestValue = 2;
    addTearDown(() {
      t.view.resetDevicePixelRatio();
      t.view.resetPhysicalSize();
      t.platformDispatcher.clearTextScaleFactorTestValue();
    });
    state.addAll({'signedIn': true, 'name': '很长的个人资料用户名', 'model': '很长的模型名称'});
    await show(t, ['voice', 'profile.language', 'profile.model']);
    await t.tap(find.text('退出'));
    await t.pumpAndSettle();
    state['scope'] = 'two';
    await business.refresh();
    await t.pumpAndSettle();
    await t.tap(find.widgetWithText(FilledButton, '退出'));
    await t.pumpAndSettle();
    expect(calls.where((c) => c.method == 'logout'), isEmpty);
    expect(find.text('朗读回复'), findsNothing);
    expect(t.takeException(), isNull);
  });
}
