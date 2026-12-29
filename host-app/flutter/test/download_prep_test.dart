import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/pages/android_settings.dart';
import 'package:phub_desktop/host/bootstrap.dart';
import 'package:phub_desktop/host/services/business.dart';

void main() {
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  const channel = MethodChannel('phub/business/v1');
  late Business b;
  late List<Map> calls;
  late Map<String, Map> replies;

  setUp(() async {
    b = Business(channel: channel);
    calls = [];
    replies = {
      'profile.videos': {
        'prepSupported': true,
        'destination': 'Luna · example.com',
        'speechCached': false,
        'hooks': [],
        'videos': [
          {
            'id': 'v',
            'title': '短片',
            'state': '已完成',
            'bytes': 1024,
            'active': false,
            'percent': 100,
            'local': true,
            'tracks': 0,
            'analysis': false,
            'sound': false,
            'plugins': <String>[],
            'prep': <String, dynamic>{},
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
          'capabilities': ['flutterPages'],
          'model': 'q',
          'engine': 'local',
        };
      }
      if (call.method == 'history') return [];
      expect(call.method, 'hostSettings');
      expect(args['scope'], 'guest');
      calls.add(args);
      if (args['action'] == 'inspect') return {'query': 'once'};
      if (args['action'] == 'inspection') {
        expect(args['id'], 'once');
        return {
          'answer':
              '{"video":{"title":"分集"},"positionSec":70,"status":{"video":"ready"},"comments":[{"text":"一条评论"}],"hidden":"secret"}',
        };
      }
      if (args['action'] == 'search') {
        replies['profile.api']!.addAll({
          'searchAddress': args['searchAddress'],
          'searchEnabled': args['searchEnabled'],
        });
      }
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
    await Scrollable.ensureVisible(t.element(find.text(label)), alignment: 0.5);
    await t.pump();
    await t.tap(find.text(label));
    await t.pumpAndSettle();
  }

  testWidgets('shared SearXNG opt-in is independent of model credentials', (
    t,
  ) async {
    replies['profile.api'] = {'searchAvailable': true, 'searchEnabled': false};
    await open(t, 'api');
    expect(find.text('允许所有 Agent 搜索'), findsOneWidget);
    await t.enterText(find.byType(EditableText).first, 'https://s.example');
    await tap(t, '保存并开启搜索');
    expect(calls.last['action'], 'search');
    expect(calls.last['searchAddress'], 'https://s.example');
    expect(calls.last['searchEnabled'], isTrue);
    expect(calls.last.containsKey('secret'), isFalse);
    await tap(t, '允许所有 Agent 搜索');
    expect(calls.last['searchEnabled'], isFalse);
    expect(calls.last['searchAddress'], 'https://s.example');
  });

  testWidgets('page information stays local and requires confirmation', (
    t,
  ) async {
    replies['profile.videos']!.addAll({
      'candidate': 'playing',
      'pageDownloads': true,
      'metaTool': true,
      'mediaTitle': '当前片名',
    });
    await open(t, 'videos');
    expect(find.text('当前片名'), findsOneWidget);
    await tap(t, '查看播放信息');
    await tap(t, '取消');
    expect(calls.last['action'], 'read');
    await tap(t, '查看播放信息');
    // The progress indicator remains active until the result dialog closes.
    await t.tap(find.text('确认'));
    await t.pump();
    await t.pump(const Duration(milliseconds: 300));
    await t.pump(const Duration(milliseconds: 300));
    expect(
      calls.where((e) => e['action'] == 'inspect').single['id'],
      'playing',
    );
    expect(find.textContaining('播放到 1:10'), findsOneWidget);
    expect(find.textContaining('一条评论'), findsOneWidget);
    expect(find.textContaining('secret'), findsNothing);
    await tap(t, '关闭');
  });

  Map item() => replies['profile.videos']!['videos'][0];

  testWidgets(
    'Page downloads require the original confirmation and expose only supported controls',
    (t) async {
      replies['profile.videos']!.addAll({
        'candidate': 'current',
        'split': true,
        'pageDownloads': true,
      });
      item().remove('prep');
      await open(t, 'videos');
      expect(find.text('分析扩展'), findsNothing);
      await tap(t, '下载当前视频和音轨');
      await tap(t, '取消');
      expect(calls.last['action'], 'read');
      await tap(t, '下载当前视频和音轨');
      await tap(t, '确认');
      expect(calls.last, {
        'scope': 'guest',
        'page': 'profile.videos',
        'action': 'download',
        'id': 'current',
      });
      await tap(t, '短片');
      expect(find.text('离线播放'), findsOneWidget);
      expect(find.text('开始分析'), findsNothing);
      expect(find.text('开始备课'), findsNothing);
    },
  );

  testWidgets(
    'Local frame analysis requests no audio and can show the resulting trace',
    (t) async {
      replies['profile.videos']!.addAll({
        'pageDownloads': true,
        'hooks': [
          {
            'name': '画面亮度',
            'id': 'brightness',
            'audio': false,
            'bundled': true,
            'version': '1.0.0',
            'grant': '缩略图',
          },
        ],
      });
      item().remove('prep');
      await open(t, 'videos');
      await tap(t, '短片');
      expect(find.text('声音分析'), findsNothing);
      await tap(t, '画面亮度');
      item()['brightness'] = {
        'values': [0.1, 0.6],
        'duration': 20000,
        'samples': 2,
        'dark': 1,
      };
      await tap(t, '开始分析');
      expect(calls.last['action'], 'redo');
      expect(calls.last['sound'], false);
      expect(calls.last['plugins'], ['brightness']);
      expect(find.text('画面亮度曲线'), findsOneWidget);
    },
  );

  testWidgets(
    'Native audio analysis requires an installed model and returns three curves',
    (t) async {
      replies['profile.videos']!.addAll({
        'pageDownloads': true,
        'audioModel': {'installed': true},
      });
      item().remove('prep');
      await open(t, 'videos');
      await tap(t, '短片');
      await tap(t, '声音分析');
      item()['audioCurves'] = [
        [0.2],
        [0.1],
        [0.05],
      ];
      await tap(t, '开始分析');
      expect(calls.last['action'], 'redo');
      expect(calls.last['sound'], true);
      expect(calls.last['plugins'], isEmpty);
      expect(find.text('声音曲线'), findsOneWidget);
    },
  );

  testWidgets(
    'Imported hooks require per-video selection and retain saved curves',
    (t) async {
      replies['profile.videos']!.addAll({
        'pageDownloads': true,
        'extensions': true,
        'audioModel': {'installed': true},
        'hooks': [
          {
            'name': '人声示例',
            'id': 'voice-digest',
            'grant': '声音曲线',
            'audio': true,
            'version': '1',
            'bundled': false,
          },
        ],
      });
      await open(t, 'videos');
      await tap(t, '导入 MiniService 扩展');
      expect(calls.last['action'], 'import');
      await tap(t, '短片');
      await tap(t, '人声示例');
      expect(find.text('所选扩展需要声音曲线'), findsOneWidget);
      item()['extensionCurves'] = [
        {
          'name': '人声示例',
          'id': 'voice-digest',
          'values': [0.0, 0.5],
        },
      ];
      replies['profile.videos']!['hooks'] = [];
      await tap(t, '开始分析');
      expect(calls.last['action'], 'redo');
      expect(calls.last['sound'], true);
      expect(calls.last['plugins'], ['voice-digest']);
      expect(find.text('扩展曲线'), findsOneWidget);
    },
  );

  testWidgets('Resume uses only the saved analysis plan', (t) async {
    replies['profile.videos']!.addAll({
      'pageDownloads': true,
      'hooks': [
        {
          'name': '画面亮度',
          'id': 'brightness',
          'grant': '缩略图',
          'audio': false,
          'version': '1',
          'bundled': true,
        },
      ],
    });
    item()['pendingAnalysis'] = {
      'plugins': ['brightness'],
      'sound': false,
    };
    await open(t, 'videos');
    await tap(t, '短片');
    await t.scrollUntilVisible(find.text('仅删除分析'), 160);
    expect(find.text('仅删除分析'), findsOneWidget);
    await tap(t, '画面亮度');
    expect(
      t
          .widget<FilledButton>(find.widgetWithText(FilledButton, '继续分析'))
          .onPressed,
      isNull,
    );
    await tap(t, '画面亮度');
    await tap(t, '继续分析');
    expect(calls.last['action'], 'redo');
    expect(calls.last['continueAnalysis'], true);
    expect(calls.last['plugins'], ['brightness']);
    expect(calls.last['sound'], false);
  });

  testWidgets('Removing a hook cannot silently resume a reduced plan', (
    t,
  ) async {
    replies['profile.videos']!.addAll({
      'pageDownloads': true,
      'hooks': [
        {
          'name': '画面亮度',
          'id': 'brightness',
          'grant': '缩略图',
          'audio': false,
          'version': '1',
          'bundled': true,
        },
      ],
    });
    item()['pendingAnalysis'] = {
      'plugins': ['brightness', 'removed'],
      'sound': false,
    };
    await open(t, 'videos');
    await tap(t, '短片');
    expect(
      t
          .widget<FilledButton>(find.widgetWithText(FilledButton, '继续分析'))
          .onPressed,
      isNull,
    );
    await tap(t, '从头分析');
    expect(find.textContaining('将清除未完成的进度'), findsOneWidget);
    expect(calls.last['action'], 'read');
  });

  testWidgets('Preparation requires consent before cloud requests', (t) async {
    await open(t, 'videos');
    expect(find.textContaining('可备课'), findsOneWidget);
    await tap(t, '短片');
    await tap(t, '开始备课');
    expect(find.textContaining('可能产生 API 费用'), findsOneWidget);
    await tap(t, '取消');
    expect(calls.last['action'], 'read');
    await tap(t, '开始备课');
    await tap(t, '确认');
    expect(calls.last['action'], 'prepare');
    expect(calls.last['asrDir'], contains('phub-asr-'));
    expect(calls.last.containsKey('asrConfig'), isFalse);
    expect(calls.last['destination'], 'Luna · example.com');
    expect(calls.last['id'], 'v');
  });

  testWidgets('Rig watch needs a separate grant for the current model', (
    t,
  ) async {
    replies['profile.videos']!['rigWatch'] = true;
    item()['prep'] = {'ready': true, 'lines': 1, 'dialogue': 2, 'preview': []};
    await open(t, 'videos');
    await tap(t, '短片');
    expect(find.text('带解说播放'), findsNothing);
    await tap(t, '开启 AI 陪看');
    expect(find.textContaining('近期对白'), findsOneWidget);
    await tap(t, '取消');
    expect(calls.last['action'], 'read');
    await tap(t, '开启 AI 陪看');
    await tap(t, '确认');
    expect(calls.last['action'], 'playPrepared');
    expect(calls.last.containsKey('role'), isFalse);
    expect(calls.last['destination'], 'Luna · example.com');
  });

  testWidgets('Local video with tracks plays offline without API', (t) async {
    replies['profile.videos']!['destination'] = null;
    item()['prep'] = {
      'ready': true,
      'lines': 1,
      'dialogue': 2,
      'preview': [
        {'ms': 3100, 'text': '门开了'},
      ],
    };
    await open(t, 'videos');
    await tap(t, '短片');
    await tap(t, '解说预览');
    expect(find.text('0:03'), findsOneWidget);
    expect(find.text('带解说播放'), findsNothing);
    await tap(t, '离线播放');
    expect(calls.last['action'], 'play');
    expect(calls.last.containsKey('destination'), isFalse);
  });

  testWidgets(
    'Cancellation releases controls and a failed task can be retried',
    (t) async {
      await open(t, 'videos');
      item()['prep'] = {'stage': '识别对白'};
      await t.tap(find.text('短片'));
      await t.pump();
      await t.pump(const Duration(milliseconds: 500));
      await t.pump();
      expect(find.text('识别对白'), findsOneWidget);
      expect(find.text('全部删除'), findsNothing);
      item()['prep'] = {'error': '生成失败'};
      await tap(t, '停止备课');
      expect(calls.last['action'], 'cancelPrep');
      expect(find.text('重试备课'), findsOneWidget);
    },
  );

  testWidgets('Unfinished downloads cannot start preparation', (t) async {
    item()['local'] = false;
    await open(t, 'videos');
    await tap(t, '短片');
    expect(find.text('开始备课'), findsNothing);
    expect(find.textContaining('视频下载完成后'), findsOneWidget);
  });
}
