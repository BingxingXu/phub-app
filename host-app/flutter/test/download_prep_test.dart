import 'dart:async';
import 'dart:io';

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
  Completer<Map>? refreshing;
  Map<String, Object>? progress;
  bool denseCurve = false;
  bool supportsPaging = true;
  Completer<void>? secondPage;

  setUp(() async {
    b = Business(channel: channel);
    refreshing = null;
    progress = null;
    denseCurve = false;
    supportsPaging = true;
    secondPage = null;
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
    var generation = 1;
    String? playerRole;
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
      expectSync(call.method, 'hostSettings');
      expectSync(args['scope'], 'guest');
      calls.add(args);
      const source = {
        'extension': 'demo',
        'digest': 'script-digest',
        'version': '1',
      };
      if (args['action'] == 'listTracks') {
        if (denseCurve) {
          return {
            'durationMs': 60000,
            'tracks': [
              {
                'id': 'speech',
                'name': '声轨采样',
                'kind': 'curve',
                'count': 121,
                'source': source,
              },
            ],
          };
        }
        return {
          'durationMs': 61000,
          'tracks': [
            {
              'id': 'hint',
              'name': '片段提示',
              'kind': 'event',
              'count': 1,
              'source': source,
            },
          ],
        };
      }
      if (args['action'] == 'preview') {
        if (denseCurve) {
          final offset = args['offset'] as int? ?? 0;
          final limit = args['limit'] as int;
          final start = args['startMs'] as int;
          final end = args['endMs'] as int;
          if (start == 0 && offset == 64) await secondPage?.future;
          final stamps = [for (var ms = start; ms < end; ms += 500) ms];
          return {
            'entries': [
              for (final ms in stamps.skip(offset).take(limit))
                {
                  'track': 'speech',
                  'kind': 'curve',
                  'source': source,
                  'startMs': ms,
                  'availableAtMs': ms,
                  'value': 0.6,
                  if (ms == 0 || ms == 59500 || ms == 60000) 'label': '采样 $ms',
                },
            ],
            if (supportsPaging && offset + limit < stamps.length)
              'nextOffset': offset + limit,
          };
        }
        return {
          'entries': [
            if (args['startMs'] == 0)
              {
                'track': 'hint',
                'kind': 'event',
                'source': source,
                'startMs': 1200,
                'availableAtMs': 1600,
                'text': '远处的灯亮了',
              },
          ],
        };
      }
      if (args['action'] == 'read' && refreshing != null) {
        return refreshing!.future;
      }
      if (args['action'] == 'read' &&
          args['progressOnly'] != null &&
          progress != null) {
        return {'progress': progress};
      }
      if ([
        'open',
        'command',
        'watch',
        'events',
        'close',
      ].contains(args['action'])) {
        if (args['action'] == 'open') playerRole = args['roleId'];
        if (args['action'] == 'command') generation++;
        if (args['action'] == 'watch') {
          generation++;
          playerRole = args['roleId'];
        }
        return {
          'session': {'id': 'session-one', 'generation': generation},
          'player': {
            'generation': generation,
            'seq': generation,
            'type': args['action'] == 'close' ? 'closed' : 'playing',
            'roleId': playerRole,
            'playing': true,
            'positionMs': 1500,
            'durationMs': 61000,
          },
        };
      }
      if (args['action'] == 'inspect') return {'query': 'once'};
      if (args['action'] == 'inspection') {
        expect(args['id'], 'once');
        return {
          'answer': '{"video":{"title":"分集"},"positionSec":70,"status":{"video":"ready"},"comments":[{"text":"一条评论"}],"hidden":"secret"}',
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
      item()['audioReusable'] = true; // A v1 host cannot consume a reuse grant.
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
      expect(calls.last.containsKey('reuseAudio'), isFalse);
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
    await tap(t, 'AI 备课');
    await tap(t, '开始分析');
    expect(find.textContaining('可能产生 API 费用'), findsOneWidget);
    await tap(t, '取消');
    expect(calls.last['action'], 'read');
    await tap(t, '开始分析');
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
    replies['profile.videos']!['watchRoles'] = [
      {'id': 'default', 'name': '小皮'},
      {'id': 'ying', 'name': '小映'},
    ];
    item()['prep'] = {'ready': true, 'lines': 1, 'dialogue': 2, 'preview': []};
    await open(t, 'videos');
    await tap(t, '短片');
    expect(find.text('带解说播放'), findsNothing);
    await tap(t, '陪看角色');
    await tap(t, '小映');
    await tap(t, '开启 AI 陪看');
    expect(find.textContaining('小映的设定'), findsOneWidget);
    expect(find.textContaining('近期对白'), findsOneWidget);
    await tap(t, '取消');
    expect(calls.last['action'], 'read');
    await tap(t, '开启 AI 陪看');
    await tap(t, '确认');
    expect(calls.last['action'], 'playPrepared');
    expect(calls.last['roleId'], 'ying');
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
      expect(find.text('AI 备课'), findsOneWidget);
      await tap(t, 'AI 备课');
      await tap(t, '开始分析');
      expect(find.textContaining('可能产生 API 费用'), findsOneWidget);
    },
  );

  testWidgets('Unfinished downloads cannot start preparation', (t) async {
    item()['local'] = false;
    await open(t, 'videos');
    await tap(t, '短片');
    expect(find.text('开始备课'), findsNothing);
    expect(find.textContaining('视频下载完成后'), findsOneWidget);
  });
  void nativeV2() {
    replies['profile.videos']!.addAll({
      'mediaVersion': 2,
      'rigWatch': true,
      'watchRoles': [
        {'id': 'ying', 'name': '小映'},
        {'id': 'another', 'name': '另一位'},
      ],
      'analysisExtensions': [
        {'id': 'builtin.preparation', 'name': 'AI 备课', 'bundled': true},
        {'id': 'builtin.audio', 'name': '声音分析', 'bundled': true},
        {
          'id': 'builtin.brightness',
          'name': '画面亮度',
          'bundled': true,
          'digest': 'legacy',
        },
        {
          'id': 'demo',
          'name': '场景标注',
          'digest': 'script-digest',
          'inputs': ['dialogue'],
          'grant': '对白',
        },
      ],
      'audioModel': {'installed': true},
    });
  }

  void audioHook({bool reusable = true, bool pageDownloads = true}) {
    nativeV2();
    final library = replies['profile.videos']!;
    library['pageDownloads'] = pageDownloads;
    if (pageDownloads) {
      library['audioModel'] = {'installed': false};
    } else {
      library.remove('audioModel');
      library['audioCached'] = false;
    }
    library['analysisExtensions'] = [
      {'id': 'builtin.audio', 'name': '声音分析', 'bundled': true},
      {
        'id': 'voice',
        'name': '人声标注',
        'audio': true,
        'digest': 'voice-digest',
        'grant': '声音曲线',
      },
    ];
    item().addAll(<String, Object>{
      'analysis': true,
      'tracks': 2,
      'audioReusable': reusable,
      'producers': [
        {'id': 'voice', 'name': '人声标注'},
      ],
    });
  }

  const reuseHint = '将使用此视频已有的声音结果，无需重新运行声音模型。';
  void expectReuse() {
    expect(calls.last['action'], 'analyze');
    expect(calls.last['selected'], ['voice']);
    expect(calls.last['selectedDigests'], {'voice': 'voice-digest'});
    expect(calls.last['reuseAudio'], isTrue);
    expect(calls.last.containsKey('destination'), isFalse);
    expect(calls.last.containsKey('asrDir'), isFalse);
    expect(calls.any((call) => call['action'] == 'audioInstall'), isFalse);
  }

  testWidgets(
    'single audio hook rerun uses existing scores without an installed model',
    (t) async {
      audioHook();
      await open(t, 'videos');
      await tap(t, '短片');
      await t.scrollUntilVisible(find.byTooltip('重新分析此项'), 160);
      await Scrollable.ensureVisible(
        t.element(find.byTooltip('重新分析此项')),
        alignment: 0.5,
      );
      await t.pumpAndSettle();
      await t.tap(find.byTooltip('重新分析此项'));
      await t.pumpAndSettle();
      expect(find.textContaining(reuseHint), findsOneWidget);
      expect(find.textContaining('将从 Hugging Face'), findsNothing);
      await tap(t, '确认');
      expectReuse();
    },
  );

  testWidgets(
    'audio hook can be selected with a missing model only when reusable',
    (t) async {
      audioHook();
      await open(t, 'videos');
      await tap(t, '短片');
      await tap(t, '人声标注');
      expect(find.text(reuseHint), findsOneWidget);
      final audio = t.widget<SwitchListTile>(
        find.widgetWithText(SwitchListTile, '声音分析'),
      );
      expect(audio.value, isFalse);
      expect(audio.onChanged, isNull);
      await tap(t, '重新分析');
      await tap(t, '确认');
      expectReuse();
    },
  );

  testWidgets(
    'an explicit audio selection requests recomputation and requires download approval',
    (t) async {
      audioHook(pageDownloads: false);
      await open(t, 'videos');
      await tap(t, '短片');
      await tap(t, '人声标注');
      expect(find.text(reuseHint), findsOneWidget);
      await tap(t, '声音分析');
      expect(find.text(reuseHint), findsNothing);
      await tap(t, '重新分析');
      expect(find.textContaining('将从 Hugging Face'), findsOneWidget);
      await tap(t, '取消');
      expect(calls.every((c) => c['action'] == 'read'), isTrue);
      await tap(t, '重新分析');
      await tap(t, '确认');
      expect(
        calls.last['selected'],
        unorderedEquals(['voice', 'builtin.audio']),
      );
      expect(calls.last.containsKey('reuseAudio'), isFalse);
    },
  );

  testWidgets(
    'missing model blocks the hook when this video has no reusable scores',
    (t) async {
      audioHook(reusable: false);
      await open(t, 'videos');
      await tap(t, '短片');
      final hook = t.widget<SwitchListTile>(
        find.widgetWithText(SwitchListTile, '人声标注'),
      );
      expect(hook.onChanged, isNull);
      expect(find.text(reuseHint), findsNothing);
      await t.scrollUntilVisible(find.byTooltip('重新分析此项'), 160);
      final rerun = find.byWidgetPredicate(
        (w) => w is IconButton && w.tooltip == '重新分析此项',
      );
      expect(t.widget<IconButton>(rerun).onPressed, isNull);
      expect(calls.every((c) => c['action'] == 'read'), isTrue);
    },
  );

  for (final reuse in [true, false]) {
    testWidgets('resume keeps the saved audio reuse choice (reuse=$reuse)', (
      t,
    ) async {
      audioHook();
      item()['pendingAnalysis'] = {
        'sound': false,
        'plugins': ['voice-digest'],
        if (reuse) 'reuseAudio': true,
      };
      await open(t, 'videos');
      await tap(t, '短片');
      await t.scrollUntilVisible(find.text('继续分析'), 160);
      if (reuse) {
        await tap(t, '继续分析');
        expectReuse();
        expect(calls.last['restart'], isFalse);
      } else {
        expect(
          t
              .widget<FilledButton>(find.widgetWithText(FilledButton, '继续分析'))
              .onPressed,
          isNull,
        );
        expect(calls.every((c) => c['action'] == 'read'), isTrue);
      }
    });
  }

  testWidgets(
    'only a live player handle enables online controls, independent of download',
    (t) async {
      nativeV2();
      final data = replies['profile.videos']!;
      data.addAll({
        'candidate': 'download-only',
        'queueFull': true,
        'pageDownloads': true,
      });
      await open(t, 'videos');
      expect(find.text('连接当前播放器'), findsNothing);
      await t.tap(find.byTooltip('返回'));
      await t.pumpAndSettle();
      data['authorizedSourceId'] = 'live-window';
      await t.tap(find.text('设置'));
      await t.pumpAndSettle();
      await tap(t, '连接当前播放器');
      expect(calls.singleWhere((m) => m['action'] == 'open'), {
        'page': 'profile.videos',
        'action': 'open',
        'scope': 'guest',
        'authorizedSourceId': 'live-window',
      });
      expect(find.text('关闭播放器'), findsNothing);
      expect(find.text('停止陪看'), findsNothing);
      await t.tap(find.byTooltip('暂停'));
      await t.pumpAndSettle();
      final command = calls.singleWhere((m) => m['action'] == 'command');
      expect(command['op'], 'pause');
      expect(command.containsKey('authorizedSourceId'), isFalse);
      expect(command['session']['id'], 'session-one');
      await tap(t, '断开控制');
      expect(calls.last['action'], 'close');
      expect(find.text('连接当前播放器'), findsOneWidget);
    },
  );

  testWidgets(
    'switching from offline to online needs consent before closing the player',
    (t) async {
      nativeV2();
      replies['profile.videos']!['authorizedSourceId'] = 'live-window';
      await open(t, 'videos');
      await tap(t, '短片');
      await tap(t, '离线播放');
      await t.tap(find.byTooltip('返回'));
      await t.pumpAndSettle();
      await tap(t, '连接当前播放器');
      await tap(t, '取消');
      expect(calls.where((m) => m['action'] == 'close'), isEmpty);
      await tap(t, '连接当前播放器');
      await tap(t, '确认');
      final actions = calls.where(
        (m) => ['open', 'close'].contains(m['action']),
      );
      expect(actions.map((m) => m['action']), ['open', 'close', 'open']);
      expect(actions.last['authorizedSourceId'], 'live-window');
      await tap(t, '断开控制');
    },
  );

  testWidgets(
    'legacy cancel tap withdraws the local stage before a silent read completes',
    (t) async {
      final library = replies['profile.videos']!;
      library.addAll({
        'pageDownloads': true,
        'analysisBusy': false,
        'hooks': [
          {'id': 'extension', 'name': '画面标注'},
        ],
      });
      await open(t, 'videos');
      item()['prep'] = {'stage': 'ASR'};
      await b.videos.call({
        'id': 'v',
        'action': 'prepare',
        'plugins': ['extension'],
      });
      await t.tap(find.text('短片'));
      await t.pump();
      await t.pump(const Duration(milliseconds: 450));
      refreshing = Completer<Map>();
      await t.pump(const Duration(seconds: 1));
      await t.tap(find.text('停止备课'));
      await t.pump();
      item()['prep'] = {'ready': true, 'lines': 1, 'dialogue': 1};
      refreshing!.complete(library);
      await t.pumpAndSettle();
      expect(calls.last['action'], 'cancelPrep');
      expect(calls.where((call) => call['action'] == 'redo'), isEmpty);
    },
  );

  testWidgets(
    'interrupted combined job resumes only the native checkpoint after AI succeeds',
    (t) async {
      nativeV2();
      await open(t, 'videos');
      await tap(t, '短片');
      await tap(t, 'AI 备课');
      await tap(t, '场景标注');
      await tap(t, '开始分析');
      item().addAll(<String, Object>{
        'jobId': 'combined',
        'active': true,
        'prep': {'stage': '提取画面', 'ready': true, 'lines': 1, 'dialogue': 1},
      });
      await t.tap(find.text('确认'));
      await t.pump();
      await t.pump(const Duration(milliseconds: 450));
      expect(calls.last['selected'], ['builtin.preparation', 'demo']);
      item().addAll(<String, Object>{
        'active': false,
        'prep': {'ready': true, 'lines': 1, 'dialogue': 1, 'error': '分析已停止'},
        'pendingAnalysis': {
          'plugins': ['script-digest'],
          'sound': false,
        },
      });
      await tap(t, '停止分析');
      expect(calls.last['jobId'], 'combined');
      await t.scrollUntilVisible(find.text('继续分析'), 160);
      expect(
        t
            .widget<FilledButton>(find.widgetWithText(FilledButton, '继续分析'))
            .onPressed,
        isNotNull,
      );
      await tap(t, '继续分析');
      expect(calls.last['action'], 'analyze');
      expect(calls.last['restart'], isFalse);
      expect(calls.last['selected'], ['demo']);
      expect(calls.last['selectedDigests'], {'demo': 'script-digest'});
      expect(calls.last.containsKey('asrDir'), isFalse);
      expect(calls.last.containsKey('destination'), isFalse);
    },
  );

  testWidgets(
    'automatic video progress uses a narrow read on both list and detail until completion',
    (t) async {
      nativeV2();
      const target = {'id': 'v', 'jobId': 'local', 'preparing': false};
      final library = replies['profile.videos']!;
      library['supportsAnalysisProgress'] = true;
      library['analysisBusy'] = true;
      item().addAll(<String, Object>{
        'active': true,
        'analyzing': true,
        'downloading': false,
        'state': '分析中',
        'jobId': 'local',
        'percent': 17,
      });
      await open(t, 'videos');
      expect(calls.last.containsKey('progressOnly'), isFalse);
      progress = {'id': 'v', 'jobId': 'local', 'percent': 33};
      await t.pump(const Duration(seconds: 1));
      await t.pump();
      expect(calls.last['progressOnly'], target);
      expect(find.textContaining('33%'), findsOneWidget);
      expect(find.text('短片'), findsOneWidget);
      // A list poll finishing during navigation must not restart a second
      // polling loop underneath the detail page.
      final pending = refreshing = Completer<Map>();
      await t.pump(const Duration(seconds: 1));
      await t.tap(find.text('短片'));
      await t.pump();
      refreshing = null;
      pending.complete({'progress': progress});
      await t.pumpAndSettle();
      expect(calls.last['action'], 'read');
      expect(calls.last.containsKey('progressOnly'), isFalse);
      final beforeDetailPoll = calls.length;
      progress = {'id': 'v', 'jobId': 'local', 'percent': 71};
      await t.pump(const Duration(seconds: 1));
      await t.pump();
      expect(calls.length, beforeDetailPoll + 1);
      expect(calls.last['progressOnly'], target);
      expect(
        t
            .widget<LinearProgressIndicator>(
              find.byType(LinearProgressIndicator),
            )
            .value,
        0.71,
      );
      expect(find.text('停止分析'), findsOneWidget);
      progress = null;
      library['analysisBusy'] = false;
      item().addAll(<String, Object>{
        'active': false,
        'analyzing': false,
        'state': '已完成',
        'analysis': true,
        'tracks': 2,
      });
      item().remove('jobId');
      await t.pump(const Duration(seconds: 1));
      await t.pump();
      expect(find.text('停止分析'), findsNothing);
      expect(find.textContaining('2 条轨道'), findsOneWidget);
      final count = calls.length;
      await t.pump(const Duration(seconds: 3));
      expect(calls.length, count);
      await t.tap(find.byTooltip('返回'));
      await t.pumpAndSettle();
      expect(calls.length, count + 1);
      expect(calls.last.containsKey('progressOnly'), isFalse);
    },
  );

  testWidgets('cancel waits for a silent refresh and targets the visible job', (
    t,
  ) async {
    nativeV2();
    replies['profile.videos']!['supportsAnalysisProgress'] = true;
    await open(t, 'videos');
    item().addAll(<String, Object>{
      'active': true,
      'jobId': 'job-one',
      'prep': {'stage': 'ASR'},
    });
    await t.tap(find.text('短片'));
    await b.videos.analyze(
      'v',
      b.videos.media.registry.configure(['builtin.preparation']),
      restart: true,
      speech: b.speech,
      destination: 'Luna · example.com',
      language: b.speech.language,
    );
    final mailbox = Directory(calls.last['asrDir'] as String);
    expect(mailbox.existsSync(), isTrue);
    // Indeterminate native analysis progress keeps the frame clock running.
    await t.pump();
    await t.pump(const Duration(milliseconds: 450));
    expect(find.textContaining('100%'), findsNothing);
    expect(find.byType(LinearProgressIndicator), findsOneWidget);
    progress = {'id': 'v', 'jobId': 'job-one', 'stage': 'ASR 2'};
    await t.pump(const Duration(seconds: 1));
    await t.pump();
    expect(find.text('ASR 2'), findsOneWidget);
    expect(mailbox.existsSync(), isTrue);
    refreshing = Completer<Map>();
    await t.pump(const Duration(seconds: 1));
    await t.tap(find.text('停止分析'));
    await t.pump();
    expect(calls.last['action'], 'read');
    final stoppedBeforeRead = !mailbox.existsSync();
    final request = calls.last;
    item().addAll(<String, Object>{
      'active': false,
      'prep': {'ready': false},
    });
    item().remove('jobId');
    refreshing!.complete({
      'progress': {'id': 'v', 'jobId': 'job-one', 'stage': 'ASR 3'},
    });
    await t.pump();
    expect(stoppedBeforeRead, isTrue);
    expect(request['progressOnly'], {
      'id': 'v',
      'jobId': 'job-one',
      'preparing': true,
    });
    expect(calls.last['action'], 'cancel');
    expect(calls.last['jobId'], 'job-one');
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets(
    'silent refresh replacing the visible job prevents stale cancellation',
    (t) async {
      nativeV2();
      await open(t, 'videos');
      item().addAll(<String, Object>{
        'active': true,
        'jobId': 'job-one',
        'prep': {'stage': '分析'},
      });
      await t.tap(find.text('短片'));
      await t.pump();
      await t.pump(const Duration(milliseconds: 450));
      refreshing = Completer<Map>();
      await t.pump(const Duration(seconds: 1));
      await t.tap(find.text('停止分析'));
      await t.pump();
      item()['jobId'] = 'job-two';
      refreshing!.complete(replies['profile.videos']!);
      await t.pump();
      expect(calls.where((c) => c['action'] == 'cancel'), isEmpty);
      expect(find.text('分析任务已结束，请刷新后重试。'), findsOneWidget);
      await t.pumpWidget(const SizedBox.shrink());
    },
  );

  testWidgets('resume never offers to send another AI request', (t) async {
    nativeV2();
    item()['pendingAnalysis'] = {
      'selected': ['builtin.preparation', 'demo'],
    };
    await open(t, 'videos');
    await tap(t, '短片');
    await t.scrollUntilVisible(find.text('继续分析'), 160);
    expect(
      t
          .widget<FilledButton>(find.widgetWithText(FilledButton, '继续分析'))
          .onPressed,
      isNull,
    );
    expect(calls.every((c) => c['action'] == 'read'), isTrue);
  });

  testWidgets(
    'v2 selection resolves AI dependencies, confirms once and sends only a scoped grant',
    (t) async {
      nativeV2();
      await open(t, 'videos');
      await tap(t, '短片');
      await tap(t, '场景标注');
      await tap(t, '声音分析');
      await tap(t, '画面亮度');
      expect(find.text('所选扩展需要备课轨道'), findsOneWidget);
      await tap(t, '开始分析');
      expect(find.textContaining('Luna · example.com'), findsWidgets);
      await tap(t, '取消');
      expect(calls.last['action'], 'read');
      await tap(t, '开始分析');
      await tap(t, '确认');
      final args = calls.last;
      expect(args['action'], 'analyze');
      expect(
        args['selected'],
        unorderedEquals([
          'builtin.preparation',
          'builtin.audio',
          'builtin.brightness',
          'demo',
        ]),
      );
      expect(args['destination'], 'Luna · example.com');
      expect(args['selectedDigests'], {'demo': 'script-digest'});
      expect(args['asrDir'], contains('phub-asr-'));
      expect(args.containsKey('roleId'), false);
      expect(args.containsKey('asrConfig'), false);
      expect(args.containsKey('plugins'), false);
    },
  );

  testWidgets(
    'v2 preview is lazy, requested one minute at a time, and results can be removed individually',
    (t) async {
      nativeV2();
      item().addAll(<String, Object>{
        'analysis': true,
        'tracks': 1,
        'producers': [
          {'id': 'demo', 'name': '场景标注'},
        ],
      });
      await open(t, 'videos');
      await tap(t, '短片');
      expect(calls.every((c) => c['action'] == 'read'), isTrue);
      await tap(t, '查看轨道');
      expect(calls.last['action'], 'listTracks');
      await tap(t, '片段提示');
      expect(calls.last['action'], 'preview');
      expect(calls.last['producer'], 'demo');
      expect(calls.last['endMs'], 60000);
      expect(calls.last['limit'], 64);
      expect(find.text('远处的灯亮了'), findsOneWidget);
      expect(find.text('下一页'), findsNothing);
      await t.tap(find.byTooltip('下一段'));
      await t.pumpAndSettle();
      expect(calls.last['startMs'], 60000);
      expect(calls.last['endMs'], 61001);
      expect(find.text('远处的灯亮了'), findsNothing);
      expect(find.text('暂无内容'), findsOneWidget);
      expect(find.text('下一页'), findsNothing);
      await tap(t, '关闭');
      await t.scrollUntilVisible(find.byTooltip('删除轨道'), 160);
      await t.tap(find.byTooltip('删除轨道'));
      await t.pumpAndSettle();
      await tap(t, '确认');
      expect(calls.last['action'], 'removeTrack');
      expect(calls.last['producer'], 'demo');
    },
  );

  Future<void> openDenseTrack(WidgetTester t) async {
    nativeV2();
    denseCurve = true;
    item().addAll(<String, Object>{'analysis': true, 'tracks': 1});
    await open(t, 'videos');
    await tap(t, '短片');
    await tap(t, '查看轨道');
    await tap(t, '声轨采样');
  }

  testWidgets(
    'a 120-point minute has two independent pages and a reachable endpoint',
    (t) async {
      await openDenseTrack(t);
      expect(find.text('采样 0'), findsOneWidget);
      expect(find.text('采样 59500'), findsNothing);
      expect(find.text('第 1–64 条'), findsOneWidget);
      await tap(t, '下一页');
      expect(find.text('第 65–120 条'), findsOneWidget);
      expect(find.text('采样 59500'), findsOneWidget);
      expect(find.text('采样 0'), findsNothing);
      expect(calls.last['offset'], 64);
      await t.tap(find.text('上一页'));
      await t.tap(find.text('上一页'));
      await t.pumpAndSettle();
      expect(find.text('采样 0'), findsOneWidget);
      await tap(t, '下一页');
      await t.tap(find.byTooltip('下一段'));
      await t.pumpAndSettle();
      expect(calls.last['endMs'], 60001);
      expect(find.text('采样 60000'), findsOneWidget);
      expect(find.text('上一页'), findsNothing);
      await t.tap(find.byTooltip('上一段'));
      await t.pumpAndSettle();
      expect(find.text('第 1–64 条'), findsOneWidget);
      final pages = calls.where((args) => args['action'] == 'preview');
      expect(pages.map((args) => (args['startMs'], args['offset'] ?? 0)), [
        (0, 0),
        (0, 64),
        (0, 0),
        (0, 64),
        (60000, 0),
        (0, 0),
      ]);
      expect(pages.every((args) => args['limit'] == 64), isTrue);
      await tap(t, '关闭');
    },
  );

  testWidgets(
    'rapid next-page taps cannot append or display a superseded minute',
    (t) async {
      await openDenseTrack(t);
      secondPage = Completer<void>();
      await t.tap(find.text('下一页'));
      await t.tap(find.text('下一页'));
      await t.pump();
      expect(find.text('采样 0'), findsNothing);
      expect(find.byType(LinearProgressIndicator), findsOneWidget);
      await t.tap(find.byTooltip('下一段'));
      await t.pump();
      secondPage!.complete();
      await t.pumpAndSettle();
      final pages = calls.where((args) => args['action'] == 'preview');
      expect(pages.map((args) => (args['startMs'], args['offset'] ?? 0)), [
        (0, 0),
        (0, 64),
        (60000, 0),
      ]);
      expect(find.text('采样 59500'), findsNothing);
      expect(find.text('采样 60000'), findsOneWidget);
      await tap(t, '关闭');
    },
  );

  testWidgets(
    'a full legacy page without a cursor never guesses a continuation',
    (t) async {
      supportsPaging = false;
      await openDenseTrack(t);
      expect(find.text('采样 0'), findsOneWidget);
      expect(find.text('下一页'), findsNothing);
      expect(calls.where((args) => args['action'] == 'preview'), hasLength(1));
      await t.tap(find.byTooltip('下一段'));
      await t.pumpAndSettle();
      expect(find.text('采样 60000'), findsOneWidget);
      await tap(t, '关闭');
    },
  );

  testWidgets(
    'v2 plain playback starts without a grant and changing partners uses the existing session',
    (t) async {
      nativeV2();
      item()['prep'] = {'ready': true, 'lines': 1, 'dialogue': 1};
      await open(t, 'videos');
      await tap(t, '短片');
      await tap(t, '离线播放');
      final openArgs = calls.singleWhere((args) => args['action'] == 'open');
      expect(openArgs.containsKey('destination'), false);
      expect(openArgs.containsKey('roleId'), false);
      await tap(t, '开启 AI 陪看');
      await tap(t, '确认');
      await tap(t, '陪看角色');
      await tap(t, '另一位');
      await tap(t, '切换陪看角色');
      expect(find.textContaining('另一位的设定'), findsOneWidget);
      await tap(t, '确认');
      final watches = calls.where((args) => args['action'] == 'watch');
      expect(watches.map((args) => args['roleId']), ['ying', 'another']);
      expect(watches.last['session']['generation'], 2);
      expect(calls.where((args) => args['action'] == 'open'), hasLength(1));
      await tap(t, '关闭播放器');
      expect(calls.last['action'], 'close');
      expect(find.text('离线播放'), findsOneWidget);
    },
  );

  testWidgets(
    'track-only watch requires native readiness and an installed character',
    (t) async {
      nativeV2();
      item()['watchReady'] = true;
      item()['tracks'] = 1;
      await open(t, 'videos');
      await tap(t, '短片');
      await tap(t, '开启 AI 陪看');
      expect(find.textContaining('小映的设定'), findsOneWidget);
      await tap(t, '取消');
      expect(calls.every((c) => c['action'] == 'read'), isTrue);
    },
  );

  testWidgets(
    'v2 shows the local failure and retries only the selected extension',
    (t) async {
      nativeV2();
      item()['prep'] = {'error': '声音模型校验失败'};
      replies['profile.videos']!.remove('audioModel');
      replies['profile.videos']!['audioCached'] = true;
      await open(t, 'videos');
      await tap(t, '短片');
      expect(find.text('声音模型校验失败'), findsOneWidget);
      await tap(t, '声音分析');
      await tap(t, '重试分析');
      expect(calls.last['action'], 'analyze');
      expect(calls.last['selected'], ['builtin.audio']);
      expect(calls.last.containsKey('asrDir'), false);
      expect(calls.last.containsKey('destination'), false);
    },
  );

  testWidgets(
    'v2 model download needs approval even for a standalone local analysis',
    (t) async {
      nativeV2();
      replies['profile.videos']!.remove('audioModel');
      replies['profile.videos']!['audioCached'] = false;
      await open(t, 'videos');
      await tap(t, '短片');
      await tap(t, '声音分析');
      await tap(t, '开始分析');
      expect(find.textContaining('Hugging Face'), findsWidgets);
      await tap(t, '取消');
      expect(calls.every((call) => call['action'] == 'read'), isTrue);
    },
  );

  testWidgets('v2 single rerun action excludes every unchecked producer', (
    t,
  ) async {
    nativeV2();
    item()['analysis'] = true;
    item()['tracks'] = 1;
    item()['producers'] = [
      {'id': 'builtin.brightness', 'name': '画面亮度'},
    ];
    await open(t, 'videos');
    await tap(t, '短片');
    await tap(t, 'AI 备课');
    await t.scrollUntilVisible(find.byTooltip('重新分析此项'), 160);
    await Scrollable.ensureVisible(
      t.element(find.byTooltip('重新分析此项')),
      alignment: 0.5,
    );
    await t.pumpAndSettle();
    await t.tap(find.byTooltip('重新分析此项'));
    await t.pumpAndSettle();
    await tap(t, '确认');
    expect(calls.last['action'], 'analyze');
    expect(calls.last['selected'], ['builtin.brightness']);
    expect(calls.last['selectedDigests'], isEmpty);
    expect(calls.last.containsKey('destination'), false);
  });
}
