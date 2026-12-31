import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/pages/android_settings.dart';
import 'package:phub_desktop/host/widgets/host_glass.dart';
import 'package:phub_desktop/host/bootstrap.dart';
import 'package:phub_desktop/host/services/business.dart';

void main() {
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  const channel = MethodChannel('phub/business/v1');
  late Business b;
  late List<Map> calls;
  late Map<String, Map> replies;
  late List<String> capabilities;

  setUp(() async {
    b = Business(channel: channel);
    calls = [];
    capabilities = ['flutterPages'];
    replies = {
      'profile.language': {'value': 'zh'},
      'profile.appearance': {'value': 'auto'},
      'profile.network': {'enabled': false, 'address': '', 'canTest': true},
      'profile.api': {'address': null, 'model': null},
      'profile.voice': {
        'mode': 'LTVOX',
        'online': false,
        'voices': [
          {'id': 'LTVOX', 'title': 'LTVOX', 'label': '中文', 'installed': true},
        ],
      },
      'profile.lexicon': {'count': 3, 'enabled': false},
      'profile.storage': {'IMAGES': 1024, 'ALL': 1024},
      'profile.model': {
        'supported': true,
        'models': [
          {
            'name': 'q',
            'title': '本地 Q',
            'description': 'Q4',
            'ready': true,
            'bytes': 200,
          },
        ],
      },
      'profile.videos': {
        'hooks': [
          {
            'id': 'a',
            'name': '测试分析',
            'audio': true,
            'grant': '声音曲线',
            'version': '1.0',
            'bundled': false,
          },
        ],
        'videos': [
          {
            'id': 'v',
            'title': '测试视频',
            'state': '完成',
            'bytes': 1024,
            'active': false,
            'percent': 100,
            'local': true,
            'tracks': 0,
            'analysis': false,
            'sound': false,
            'plugins': <String>[],
          },
        ],
      },
    };
    messenger.setMockMethodCallHandler(channel, (call) async {
      final args = call.arguments as Map;
      if (call.method == 'state') {
        return {
          'scope': 'guest',
          'name': '测试',
          'roles': <Map>[],
          'capabilities': capabilities,
          'model': 'q',
          'engine': 'local',
        };
      }
      if (call.method == 'history') return [];
      expect(call.method, 'hostSettings');
      expect(args['scope'], 'guest');
      calls.add(args);
      return replies[args['page']];
    });
    await b.refresh();
  });

  tearDown(() {
    b.dispose();
    messenger.setMockMethodCallHandler(channel, null);
  });

  Future<void> open(
    WidgetTester t,
    String page, [
    Brightness brightness = Brightness.light,
  ]) async {
    await t.pumpWidget(
      MaterialApp(
        theme: hostTheme(brightness),
        home: Builder(
          builder: (context) => Scaffold(
            body: TextButton(
              onPressed: () => openAndroidSettings(context, b, 'profile.$page'),
              child: const Text('设置'),
            ),
          ),
        ),
      ),
    );
    await t.tap(find.text('设置'));
    await t.pumpAndSettle();
    expect(calls.last['page'], 'profile.$page');
    expect(calls.last['action'], 'read');
    expect(find.byTooltip('返回'), findsOneWidget);
  }

  Future<void> tap(WidgetTester t, String label) async {
    await t.ensureVisible(find.text(label));
    await t.tap(find.text(label));
    await t.pumpAndSettle();
  }

  testWidgets('background video reads can be retried without starting work', (
    t,
  ) async {
    messenger.setMockMethodCallHandler(channel, (call) async {
      final args = call.arguments as Map;
      calls.add(args);
      if (calls.length == 1) throw PlatformException(code: 'foreground_required');
      return replies[args['page']];
    });
    await open(t, 'videos');
    expect(find.text('请将 PHub 切回前台后重试。'), findsOneWidget);
    await tap(t, '重试');
    expect(find.text('测试视频'), findsOneWidget);
    expect(calls.map((call) => call['action']), ['read', 'read']);
  });

  testWidgets('Guest confirms a pinned model download and can cancel it', (
    t,
  ) async {
    capabilities = ['hostPreferences', 'profile.model', 'modelInstall'];
    await b.refresh();
    final weight = {'downloadWeight': 'qwen', 'weightMiB': 508};
    replies['profile.model'] = weight;
    await open(t, 'model');
    await tap(t, '下载Qwen3.5 0.8B Q4_K_M');
    expect(calls.single['action'], 'read');
    expect(find.textContaining('Hugging Face'), findsOneWidget);
    replies['profile.model'] = {...weight, 'working': true, 'progress': 37};
    await tap(t, '确认');
    expect(calls.last, {
      'scope': 'guest',
      'page': 'profile.model',
      'action': 'download',
      'id': 'qwen',
    });
    expect(find.textContaining('37%'), findsOneWidget);
    replies['profile.model'] = weight;
    await tap(t, '停止');
    expect(calls.last['action'], 'cancel');
    expect(find.text('停止'), findsNothing);
  });

  testWidgets('Catalog selects a GGUF alongside the iOS system model', (
    t,
  ) async {
    capabilities = ['hostPreferences', 'profile.model'];
    await b.refresh();
    replies['profile.model'] = {
      'supported': true,
      'modelCatalog': true,
      'localChoices': [
        {'id': 'apple', 'label': 'Apple 系统模型'},
      ],
      'local': 'apple',
      'models': [
        {
          'name': 'huihui',
          'title': 'Huihui',
          'description': 'Q4',
          'bytes': 527503840,
          'ready': true,
          'vision': false,
          'visionBytes': 204987168,
          'removable': false,
        },
      ],
    };
    await open(t, 'model');
    expect(find.text('Apple 系统模型'), findsOneWidget);
    replies['profile.model'] = {
      ...replies['profile.model']!,
      'local': 'huihui',
    };
    await tap(t, 'Huihui');
    expect(calls.last, {
      'scope': 'guest',
      'page': 'profile.model',
      'action': 'select',
      'id': 'huihui',
    });
    expect(find.textContaining('使用中'), findsOneWidget);
    expect(find.text('下载视觉组件'), findsNothing);
    await t.tap(find.byTooltip('管理 Huihui'));
    await t.pumpAndSettle();
    expect(find.text('删除模型'), findsNothing);
    await tap(t, '下载视觉组件');
    await tap(t, '确认');
    expect(calls.last, {
      'scope': 'guest',
      'page': 'profile.model',
      'action': 'download',
      'id': 'huihui',
      'vision': true,
    });
  });

  testWidgets('Qwen benchmark uses only the native model id and shows timing', (
    t,
  ) async {
    capabilities = ['hostPreferences', 'profile.model'];
    await b.refresh();
    replies['profile.model'] = {'benchmarkWeight': 'qwen'};
    await open(t, 'model');
    replies['profile.model'] = {
      'benchmarkWeight': 'qwen',
      'speed': {'count': 21, 'rate': 10.0, 'firstMs': 125},
    };
    await tap(t, '本地模型测速');
    expect(calls.last, {
      'scope': 'guest',
      'page': 'profile.model',
      'action': 'benchmark',
      'id': 'qwen',
    });
    expect(find.textContaining('10.0 tokens/s'), findsOneWidget);
    expect(find.text('首 token 125 ms · 生成 21 个 token'), findsOneWidget);
  });

  testWidgets(
    'Local selection is scoped and remains independent of cloud choices',
    (t) async {
      capabilities = ['hostPreferences', 'profile.model'];
      await b.refresh();
      replies['profile.model'] = {
        'localChoices': [
          {'id': 'apple', 'label': 'Apple 系统模型'},
          {'id': 'qwen', 'label': 'Qwen3.5 0.8B Q4_K_M'},
        ],
        'local': 'apple',
      };
      await open(t, 'model');
      expect(find.text('Apple 系统模型'), findsOneWidget);
      replies['profile.model'] = {
        ...replies['profile.model']!,
        'local': 'qwen',
      };
      await tap(t, 'Qwen3.5 0.8B Q4_K_M');
      expect(calls.last, {
        'scope': 'guest',
        'page': 'profile.model',
        'action': 'select',
        'id': 'qwen',
      });
    },
  );

  testWidgets('Preview cleanup is limited to cached role images', (t) async {
    replies['profile.storage'] = {'previewOnly': true, 'IMAGES': 1024};
    await open(t, 'storage');
    expect(find.text('全部缓存'), findsNothing);
    expect(find.text('音视频分片'), findsNothing);
    await tap(t, '清除');
    expect(find.textContaining('保留已安装的头像'), findsOneWidget);
    await tap(t, '确认');
    expect(calls.last['action'], 'clear');
    expect(calls.last['id'], 'IMAGES');
  });

  for (final pair in {
    'appearance': '深色',
    'language': 'English',
    'model': '本地 Q',
    'voice': '试听',
    'api': '保存并使用',
    'lexicon': '替换词典',
    'network': '测试连接',
    'storage': '全部缓存',
    'videos': '测试视频',
  }.entries) {
    for (final brightness in Brightness.values) {
      testWidgets(
        'Flutter ${pair.key} $brightness reads scoped data and pops once',
        (t) async {
          await open(t, pair.key, brightness);
          expect(find.byType(ProfileGroup), findsWidgets);
          final panel = find
              .descendant(
                of: find.byType(ProfileGroup),
                matching: find.byType(HostPanel),
              )
              .first;
          expect(
            Theme.of(t.element(panel)).colorScheme.primary,
            brightness == Brightness.dark
                ? const Color(0xff0a84ff)
                : const Color(0xff007aff),
          );
          expect(t.getSize(panel).width, lessThanOrEqualTo(724));
          expect(find.text(pair.value), findsOneWidget);
          await t.tap(find.byTooltip('返回'));
          await t.pumpAndSettle();
          expect(find.text('设置'), findsOneWidget);
          expect(
            calls.map((c) => c['action']),
            pair.key == 'voice' ? ['read', 'stop'] : ['read'],
          );
        },
      );
    }
  }
  testWidgets('Appearance selection persists the Android setting', (t) async {
    await open(t, 'appearance');
    await tap(t, '深色');
    expect(calls.last, containsPair('action', 'set'));
    expect(calls.last, containsPair('value', 'dark'));
  });

  testWidgets('Cache removal is scoped and requires confirmation', (t) async {
    await open(t, 'storage');
    await t.tap(find.text('清除').first);
    await t.pumpAndSettle();
    await tap(t, '取消');
    expect(calls.length, 1);
    await t.tap(find.text('清除').first);
    await t.pumpAndSettle();
    await tap(t, '确认');
    expect(calls.last, containsPair('id', 'IMAGES'));
    expect(calls.last, containsPair('action', 'clear'));
  });

  testWidgets('API key stays obscured and is cleared after successful save', (
    t,
  ) async {
    await open(t, 'api');
    final field = find.byType(TextField).last;
    expect(t.widget<TextField>(field).obscureText, isTrue);
    await t.enterText(field, 'test-key');
    await tap(t, '保存并使用');
    expect(calls.last['secret'], 'test-key');
    expect(t.widget<TextField>(field).controller!.text, isEmpty);
  });

  testWidgets(
    'A video extension requiring sound enables the corresponding plan',
    (t) async {
      await open(t, 'videos');
      await tap(t, '测试视频');
      await tap(t, '测试分析');
      await tap(t, '开始分析');
      expect(calls.last['id'], 'v');
      expect(calls.last['action'], 'redo');
      expect(calls.last['sound'], isTrue);
      expect(calls.last['plugins'], ['a']);
    },
  );
}
