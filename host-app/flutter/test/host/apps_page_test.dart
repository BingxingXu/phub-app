import 'dart:async';
import 'dart:ui' as ui;

import 'package:cached_network_image_ce/cached_network_image.dart';
import 'package:phub_desktop/host/services/market_icon_cache.dart';

import 'package:phub_desktop/host/services/local_apps.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/pages/apps_page.dart';
import 'package:phub_desktop/host/bootstrap.dart' show hostTheme;
import 'package:phub_desktop/host/services/business.dart';
import 'package:phub_desktop/host/services/channel.dart' show RecentGame;
import 'package:phub_desktop/host/widgets/host_glass.dart';
import 'package:phub_desktop/host/widgets/app_tile.dart' show EntryIcon;
import 'package:phub_desktop/host/strings.dart';

const commands = MethodChannel('phub/host/v1');
const events = MethodChannel('phub/host/events/v1');
const codec = StandardMethodCodec();

Map<String, Object> entry(
  String id,
  String title,
  String runtime, {
  bool available = true,
}) => {
  'entryId': id,
  'title': title,
  'runtime': runtime,
  'iconKey': runtime,
  'available': available,
  'description': '本地游戏',
  if (!available) 'reason': '此设备不支持此游戏',
};

Map<String, Object> session(String state, int seq) => {
  'entryId': 'ice',
  'sessionId': 'session-1',
  'generation': 2,
  'seq': seq,
  'state': state,
};

class _LocalPickerBusiness extends Business {
  _LocalPickerBusiness({required super.channel});
  int selections = 0;
  LocalEntry? picked;
  LocalEntry? opened;
  @override
  Future<LocalEntry?> installLocalApp() async {
    selections++;
    return picked;
  }

  @override
  Future<void> changeLocalApp(LocalEntry entry, {required bool remove}) async {
    expect(remove, isFalse);
    opened = entry;
  }
}

void main() {
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  late List<Map<String, Object>> data;
  late List<Map<String, Object>> snapshot;
  late List<MethodCall> calls;
  String catalogError = 'auth';
  late bool failCatalog;
  int pageCount = 0;
  List<Map<String, Object>>? visits;
  Completer<void>? opening;

  Future<void> sendEvent(String state, int seq) async {
    await messenger.handlePlatformMessage(
      events.name,
      codec.encodeSuccessEnvelope(session(state, seq)),
      (_) {},
    );
  }

  setUp(() {
    visits = null;
    data = [
      entry('ice', 'ICE-X', 'lynx'),
      entry('web', '喵喵', 'webview'),
      entry('star', '接星星', 'phaser'),
      entry('3d', '小岛', 'godot'),
    ];
    snapshot = [];
    calls = [];
    failCatalog = false;
    catalogError = 'auth';
    opening = null;
    messenger.setMockMethodCallHandler(events, (call) async {
      calls.add(call);
      return null;
    });
    messenger.setMockMethodCallHandler(commands, (call) async {
      calls.add(call);
      switch (call.method) {
        case 'catalog':
          if (failCatalog) {
            throw PlatformException(code: catalogError, message: 'sensitive');
          }
          return data;
        case 'recent':
          if (visits != null) return visits;
          if (pageCount > 0) {
            final args = call.arguments as Map;
            return List.generate(
              pageCount,
              (i) => {
                'entryId': 'ice',
                'handle': 'row-$i',
                'time': 1000 + i,
                'steps': 0,
                'finished': false,
                'label': 'row-$i',
              },
            ).skip(args['offset']).take(args['limit']).toList();
          }
          return [
            for (final label in ['A001', 'B002', 'C003'])
              {
                'entryId': 'ice',
                'handle': 'opaque-$label',
                'label': label,
                'finished': label == 'C003',
                'steps': 3,
                'time': 1000,
              },
          ];
        case 'openRecent':
          return null;
        case 'readReplay':
          return '已完成的对局记录';
        case 'snapshot':
          return snapshot;
        case 'open':
          await opening?.future;
          return {'sessionId': 'session-1', 'generation': 2, 'reused': false};
        case 'back':
          return null;
        case 'close':
        case 'focus':
          return true;
        default:
          throw UnimplementedError(call.method);
      }
    });
  });

  testWidgets('Reviewed desktop icons use the entry without granting removal', (
    t,
  ) async {
    const port = MethodChannel('phub/icons-test/v1');
    final business = Business(channel: port);
    final reads = <bool>[];
    final iconsPending = Completer<void>();
    const url = 'https://example.org/market-icons/ice/1.png';
    final provider = ResizeImage(
      CachedNetworkImageProvider(url, cacheManager: marketIconCache),
      width: 192,
    );
    final imageKey = await provider.obtainKey(ImageConfiguration.empty);
    final recording = ui.PictureRecorder();
    ui.Canvas(recording).drawColor(const Color(0xff645aff), ui.BlendMode.src);
    final picture = recording.endRecording();
    final image = picture.toImageSync(12, 12);
    picture.dispose();
    final cache = PaintingBinding.instance.imageCache;
    cache.putIfAbsent(
      imageKey,
      () => OneFrameImageStreamCompleter(Future.value(ImageInfo(image: image))),
    );
    addTearDown(() => cache.evict(imageKey));
    messenger.setMockMethodCallHandler(port, (call) async {
      if (call.method == 'installedIcons') {
        reads.add(call.arguments['refresh']);
        if (reads.length > 2) await iconsPending.future;
        return {'ice': url};
      }
      return {
        'scope': 'owner',
        'roles': [],
        'name': '访客',
        'model': '',
        'engine': 'local',
        'capabilities': [
          'apps.home',
          'installedIcons',
          'entryIcons',
          'downloads',
        ],
      };
    });
    addTearDown(() {
      business.dispose();
      messenger.setMockMethodCallHandler(port, null);
    });
    await business.refresh();
    await t.pumpWidget(
      MaterialApp(
        home: Scaffold(body: AppsPage(embedded: true, business: business)),
      ),
    );
    await t.pumpAndSettle();
    expect(reads, [false, true]);
    final tiles = t
        .widgetList<EntryIcon>(find.byType(EntryIcon))
        .where((w) => w.entry.id == 'ice');
    expect(tiles, isNotEmpty);
    expect(
      tiles.every((w) => w.iconUrl == url && w.entry.downloadId == null),
      isTrue,
    );
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await t.pump();
    await t.pump(const Duration(milliseconds: 16));
    final tile = find.byType(EntryIcon).first;
    expect(cache.containsKey(imageKey), isTrue);
    expect(
      find.descendant(of: tile, matching: find.byType(Image)),
      findsOneWidget,
    );
    expect(t.widget<EntryIcon>(tile).iconUrl, url);
    iconsPending.complete();
    await t.pumpAndSettle();
    expect(t.widget<EntryIcon>(tile).iconUrl, url);
  });

  testWidgets('Embedded library pages on upward scroll and resets on pull', (
    t,
  ) async {
    pageCount = 18;
    addTearDown(() => pageCount = 0);
    const port = MethodChannel('phub/pages-test/v1');
    final b = _LocalPickerBusiness(channel: port);
    var markets = 0;
    messenger.setMockMethodCallHandler(
      port,
      (call) async => {
        'scope': 'visitor',
        'name': '访客',
        'roles': [],
        'model': '',
        'engine': 'local',
        'capabilities': ['apps.home', 'apps.scan', 'apps.replays', 'downloads'],
      },
    );
    addTearDown(() {
      b.dispose();
      messenger.setMockMethodCallHandler(port, null);
    });
    await b.refresh();
    data.first['downloadId'] = 'download-id';
    await t.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: AppsPage(
            embedded: true,
            business: b,
            onStore: () async {
              markets++;
            },
          ),
        ),
      ),
    );
    await t.pumpAndSettle();
    final downloaded = find.text('已下载');
    final recent = find.text('最近使用');
    expect(t.getTopLeft(downloaded).dx, lessThan(t.getTopLeft(recent).dx));
    expect(t.getTopLeft(downloaded).dy, t.getTopLeft(recent).dy);
    addTearDown(t.view.reset);
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(800, 1100);
    await t.pumpAndSettle();
    expect(t.getTopLeft(downloaded).dy, lessThan(t.getTopLeft(recent).dy));
    t.view.physicalSize = const Size(800, 600);
    await t.pumpAndSettle();
    expect(find.byTooltip('应用市场'), findsOneWidget);
    expect(find.byTooltip('刷新应用'), findsNothing);
    expect(find.byTooltip('扫一扫'), findsNothing);
    await t.longPress(find.text('ICE-X'));
    await t.pump();
    expect(find.byType(BottomSheet), findsNothing);
    expect(find.byTooltip('移除 喵喵'), findsNothing);
    await t.tap(find.byTooltip('移除 ICE-X'));
    await t.pumpAndSettle();
    expect(find.byType(BottomSheet), findsOneWidget);
    await t.tap(find.text('取消'));
    await t.pumpAndSettle();
    final list = find.byType(ListView).last;
    expect(find.byType(ListView), findsNWidgets(2));
    final before = t.getTopLeft(downloaded);
    await t.drag(list, const Offset(0, -1500));
    await t.pumpAndSettle();
    expect(find.text('ICE-X · row-17'), findsOneWidget);
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await t.pumpAndSettle();
    expect(find.text('ICE-X · row-17'), findsOneWidget);
    expect(t.getTopLeft(downloaded), before);
    await t.drag(list, const Offset(0, 1800));
    await t.pumpAndSettle();
    await t.drag(list, const Offset(0, 380));
    await t.pumpAndSettle();
    final offsets = calls
        .where((c) => c.method == 'recent')
        .map((c) => c.arguments['offset']);
    expect(offsets.take(2), [0, 15]);
    expect(offsets.last, 0);
    data.clear();
    await t.drag(list, const Offset(0, 380));
    await t.pumpAndSettle();
    expect(find.text('已下载'), findsOneWidget);
    expect(find.widgetWithText(HomeEmpty, '暂无应用'), findsOneWidget);
    expect(find.widgetWithText(HomeEmpty, '暂无使用记录'), findsOneWidget);
    expect(t.getSize(find.byTooltip('添加应用')), const Size.square(48));
    await t.tap(find.byTooltip('添加应用'));
    await t.pumpAndSettle();
    expect(b.selections, 1);
    expect(find.byType(AlertDialog), findsNothing);
    b.picked = LocalEntry('visitor', '1234', '离线应用', 123);
    await t.tap(find.byTooltip('添加应用'));
    await t.pumpAndSettle();
    expect(find.text('离线应用'), findsOneWidget);
    expect(find.text('安装完成'), findsOneWidget);
    await t.tap(find.text('打开'));
    await t.pumpAndSettle();
    expect(b.opened, same(b.picked));
    expect(markets, 0);
    await t.tap(find.byTooltip('应用市场'));
    await t.pumpAndSettle();
    expect(markets, 1);
    expect(b.selections, 2);
  });

  test(
    'recent progress rejects invalid or mixed data and reads old counters',
    () {
      Map<String, int> read(Map<String, Object> data) => RecentGame({
        'entryId': 'entry',
        'handle': 'id',
        'time': 0,
        'steps': 0,
        'finished': false,
        'progress': data,
      }).progress;
      expect(read({'level': 'unexpected', 'score': -1}), isEmpty);
      expect(read({'current': 3, 'total': 2}), isEmpty);
      expect(read({'percent': 101}), isEmpty);
      expect(read({'percent': 80, 'note': 'private'}), isEmpty);
      expect(read({'level': 4, 'score': 1250}), {'level': 4, 'score': 1250});
    },
  );

  testWidgets(
    'Android recent progress is localized, optional and never changes the open action',
    (t) async {
      const port = MethodChannel('phub/progress-test/v1');
      final business = Business(channel: port);
      messenger.setMockMethodCallHandler(
        port,
        (_) async => {
          'scope': 'owner',
          'roles': [],
          'name': 'Guest',
          'model': '',
          'engine': 'local',
          'capabilities': ['apps.home'],
        },
      );
      addTearDown(() {
        business.dispose();
        messenger.setMockMethodCallHandler(port, null);
      });
      await business.refresh();
      snapshot = [session('background', 2)];
      visits = [
        for (final id in ['3d', 'star', 'ice', 'web'])
          {
            'entryId': id,
            'handle': 'visit-$id',
            'time': 1000,
            'steps': 0,
            'finished': false,
            if (id == '3d') 'progress': {'level': 3, 'wave': 2},
            if (id == 'star') 'progress': {'score': 40, 'ended': 1},
            if (id == 'web') 'progress': {'current': 0, 'total': 12},
          },
      ];
      await t.pumpWidget(
        MaterialApp(
          locale: const Locale('en'),
          localizationsDelegates: const [HostStrings.delegate],
          home: Scaffold(body: AppsPage(embedded: true, business: business)),
        ),
      );
      await t.pumpAndSettle();
      expect(find.text('Level 3 · Wave 2'), findsOneWidget);
      expect(find.text('Score: 40 · Game over'), findsOneWidget);
      expect(find.text('Running in background'), findsOneWidget);
      expect(find.text('Progress 0/12'), findsOneWidget);
      await t.tap(find.text('Score: 40 · Game over'));
      await t.pumpAndSettle();
      expect(
        calls.lastWhere((c) => c.method == 'openRecent').arguments['handle'],
        'visit-star',
      );
      expect(calls.where((c) => c.method == 'readReplay'), isEmpty);
    },
  );

  testWidgets('Hidden game can be restored without opening it', (t) async {
    const port = MethodChannel('phub/restore-test/v1');
    final b = Business(channel: port);
    var hidden = false;
    messenger.setMockMethodCallHandler(port, (call) async {
      if (call.method == 'state') {
        return {
          'scope': 'owner',
          'roles': [],
          'name': '访客',
          'model': '',
          'engine': 'local',
          'capabilities': ['apps.home', 'storedVisits', 'publicReplays'],
        };
      }
      final args = call.arguments as Map;
      if (args['action'] == 'list') {
        return {
          'items': [
            if (!hidden)
              {
                'entryId': 'ice',
                'handle': 'game:sample',
                'label': 'ABCD',
                'time': 1000,
                'steps': 3,
                'finished': true,
              },
          ],
        };
      }
      expect(args['handle'], 'game:sample');
      expect(args['action'], hidden ? 'restore' : 'hide');
      hidden = !hidden;
      return {};
    });
    addTearDown(() {
      b.dispose();
      messenger.setMockMethodCallHandler(port, null);
    });
    await b.refresh();
    await t.pumpWidget(
      MaterialApp(
        home: Scaffold(body: AppsPage(embedded: true, business: b)),
      ),
    );
    await t.pumpAndSettle();
    final row = find.byKey(const ValueKey('game:sample'));
    await t.longPress(row);
    await t.pumpAndSettle();
    await t.tap(find.text('移除'));
    await t.pumpAndSettle();
    expect(row, findsNothing);
    await t.tap(find.text('撤销'));
    await t.pumpAndSettle();
    expect(row, findsOneWidget);
    expect(hidden, isFalse);
  });

  testWidgets('Stored visits survive closed tasks and resolve before launch', (
    t,
  ) async {
    const port = MethodChannel('phub/visits-test/v1');
    final b = Business(channel: port);
    final actions = <String>[];
    var hidden = false;
    messenger.setMockMethodCallHandler(port, (call) async {
      if (call.method == 'state') {
        return {
          'scope': 'owner',
          'roles': [],
          'name': '访客',
          'model': '',
          'engine': 'local',
          'capabilities': ['apps.home', 'storedVisits'],
        };
      }
      expect(call.method, 'visits');
      final args = call.arguments as Map;
      expect(args['scope'], 'owner');
      actions.add(args['action'] as String);
      if (args['action'] == 'list') {
        return {
          'items': [
            if (!hidden)
              {
                'entryId': 'ice',
                'handle': 'saved',
                'progress': {'percent': 47},
                'time': 1000,
                'steps': 0,
                'finished': false,
              },
          ],
        };
      }
      expect(args['handle'], 'saved');
      if (args['action'] == 'hide') hidden = true;
      return {'entryId': 'ice'};
    });
    addTearDown(() {
      b.dispose();
      messenger.setMockMethodCallHandler(port, null);
    });
    await b.refresh();
    await t.pumpWidget(
      MaterialApp(
        home: Scaffold(body: AppsPage(embedded: true, business: b)),
      ),
    );
    await t.pumpAndSettle();
    expect(calls.where((c) => c.method == 'recent'), isEmpty);
    final row = find.byKey(const ValueKey('saved'));
    expect(
      find.descendant(of: row, matching: find.text('进度 47%')),
      findsOneWidget,
    );
    expect(find.descendant(of: row, matching: find.text('打开应用')), findsNothing);
    await t.tap(row);
    await t.pumpAndSettle();
    expect(actions, contains('resolve'));
    expect(
      calls.lastWhere((c) => c.method == 'open').arguments['entryId'],
      'ice',
    );
    await t.longPress(row);
    await t.pumpAndSettle();
    await t.tap(find.text('移除'));
    await t.pumpAndSettle();
    expect(find.text('暂无使用记录'), findsOneWidget);
    await sendEvent('ready', 5);
    await t.pumpAndSettle();
    expect(find.byTooltip('关闭 ICE-X'), findsOneWidget);
  });

  testWidgets(
    'download opens a listing while each recent game has its own target',
    (t) async {
      const port = MethodChannel('phub/feed-test/v1');
      final business = Business(channel: port);
      messenger.setMockMethodCallHandler(
        port,
        (_) async => {
          'scope': 'owner',
          'roles': [],
          'name': '访客',
          'model': '',
          'engine': 'local',
          'capabilities': ['apps.home'],
        },
      );
      addTearDown(() {
        business.dispose();
        messenger.setMockMethodCallHandler(port, null);
      });
      snapshot = [session('background', 2)];
      await business.refresh();
      await t.pumpWidget(
        MaterialApp(
          home: Scaffold(body: AppsPage(embedded: true, business: business)),
        ),
      );
      await t.pumpAndSettle();
      await t.tap(find.text('ICE-X'));
      await t.pumpAndSettle();
      expect(calls.where((c) => c.method == 'open'), isEmpty);
      await t.tap(find.text('打开应用'));
      await t.pumpAndSettle();
      expect(calls.where((c) => c.method == 'open'), hasLength(1));
      expect(calls.where((c) => c.method == 'focus'), isEmpty);
      for (final label in ['B002', 'A001', 'C003']) {
        await t.tap(find.text('ICE-X · $label'));
        await t.pumpAndSettle();
      }
      expect(
        calls
            .where((c) => c.method == 'openRecent')
            .map((c) => c.arguments['handle']),
        ['opaque-B002', 'opaque-A001'],
      );
      expect(find.text('已完成的对局记录'), findsOneWidget);
    },
  );

  tearDown(() {
    messenger.setMockMethodCallHandler(events, null);
    messenger.setMockMethodCallHandler(commands, null);
  });

  testWidgets('open button uses system primary in both appearances', (
    tester,
  ) async {
    for (final brightness in Brightness.values) {
      final theme = hostTheme(
        brightness,
        systemColor: brightness == Brightness.dark ? 0xffffbd98 : 0xffa23900,
      );
      await tester.pumpWidget(
        MaterialApp(theme: theme, home: const AppsPage()),
      );
      await tester.pumpAndSettle();
      final button = find.widgetWithText(FilledButton, '打开').first;
      final fill = tester.widget<Material>(
        find.descendant(of: button, matching: find.byType(Material)).first,
      );
      expect(fill.color, theme.colorScheme.primary);
    }
  });

  Future<void> launch(WidgetTester tester) async {
    await tester.pumpWidget(const MaterialApp(home: AppsPage()));
    await tester.pumpAndSettle();
  }

  testWidgets(
    'Subscribe before snapshot, distinguish same titles, dedupe identical IDs',
    (tester) async {
      data = [
        data.first,
        data.first,
        entry('preview', 'ICE-X', 'webview', available: false),
      ];
      await launch(tester);
      expect(calls.map((c) => c.method), ['listen', 'catalog', 'snapshot']);
      expect(find.text('ICE-X'), findsNWidgets(2));
      expect(find.text('此设备不支持此游戏'), findsOneWidget);
      expect(find.text('打开'), findsOneWidget);
      expect(find.bySemanticsLabel('打开 ICE-X'), findsOneWidget);
      expect(find.bySemanticsLabel('ICE-X'), findsNWidgets(2));
      await tester.tap(find.byTooltip('返回'));
      await tester.pumpAndSettle();
      expect(calls.last.method, 'back');
      await tester.pumpWidget(const SizedBox());
      await tester.pump();
      expect(calls.last.method, 'cancel');
      expect(calls.map((c) => c.method), isNot(contains('close')));
    },
  );

  testWidgets(
    'Debounce launches, reconcile events, and target the exact session',
    (tester) async {
      opening = Completer<void>();
      await launch(tester);
      await tester.tap(find.text('打开').first);
      await tester.tap(find.text('打开').first);
      await tester.pump();
      final open = calls.singleWhere((c) => c.method == 'open');
      expect(open.arguments, {'entryId': 'ice', 'requestId': isNotEmpty});
      await sendEvent('ready', 2);
      opening!.complete();
      await tester.pumpAndSettle();
      expect(find.text('1 个运行中'), findsOneWidget);
      expect(find.bySemanticsLabel('关闭 ICE-X'), findsOneWidget);
      await tester.tap(find.text('继续'));
      await tester.pumpAndSettle();
      await tester.tap(find.byTooltip('关闭 ICE-X'));
      await tester.pumpAndSettle();
      for (final action in ['focus', 'close']) {
        expect(calls.singleWhere((c) => c.method == action).arguments, {
          'sessionId': 'session-1',
          'generation': 2,
        });
      }
      await sendEvent('closed', 3);
      snapshot = [session('ready', 2)];
      await tester.tap(find.byTooltip('刷新应用'));
      await tester.pumpAndSettle();
      expect(find.text('继续'), findsNothing);
      expect(find.text('打开'), findsNWidgets(4));
    },
  );

  testWidgets(
    'Error and empty states can reload without exposing channel details',
    (tester) async {
      failCatalog = true;
      await launch(tester);
      expect(find.text('无法读取应用列表'), findsOneWidget);
      expect(find.textContaining('sensitive'), findsNothing);
      failCatalog = false;
      data.clear();
      await tester.tap(find.text('重试'));
      await tester.pumpAndSettle();
      expect(find.text('暂无可用应用'), findsOneWidget);
      data.add(entry('ice', 'ICE-X', 'lynx'));
      snapshot = [session('background', 4)];
      await tester.tap(find.text('刷新'));
      await tester.pumpAndSettle();
      expect(find.text('继续'), findsOneWidget);
    },
  );

  testWidgets('Reused task is restored when focus emits no new event', (
    tester,
  ) async {
    await launch(tester);
    snapshot = [session('background', 3)];
    await tester.tap(find.text('打开').first);
    await tester.pumpAndSettle();
    expect(find.bySemanticsLabel('继续 ICE-X'), findsOneWidget);
    expect(calls.where((call) => call.method == 'open'), hasLength(1));
  });

  testWidgets('Late rejected launch does not leave a stale account visible', (
    tester,
  ) async {
    await launch(tester);
    opening = Completer<void>();
    await tester.tap(find.text('打开').first);
    await tester.pump();
    data = [entry('new', '本地应用', 'lynx')];
    opening!.completeError(
      PlatformException(code: 'account_changed', message: 'sensitive'),
    );
    await tester.pumpAndSettle();
    expect(find.text('本地应用'), findsOneWidget);
    expect(find.textContaining('账号或应用列表已更新'), findsOneWidget);
    expect(find.textContaining('sensitive'), findsNothing);
    expect(find.text('ICE-X'), findsNothing);
  });

  testWidgets('Only a ready event marks an opening task as running', (
    tester,
  ) async {
    snapshot = [session('opening', 1)];
    await launch(tester);
    expect(find.text('启动中'), findsOneWidget);
    expect(find.textContaining('运行中'), findsNothing);
    await sendEvent('ready', 2);
    await tester.pumpAndSettle();
    expect(find.text('1 个运行中'), findsOneWidget);
    await sendEvent('closing', 3);
    await tester.pumpAndSettle();
    expect(find.text('关闭中'), findsOneWidget);
    expect(find.textContaining('运行中'), findsNothing);
  });

  testWidgets('catalog retry keeps prior rows only for a transient failure', (
    t,
  ) async {
    await launch(t);
    failCatalog = true;
    catalogError = 'failed';
    await t.tap(find.byTooltip('刷新应用'));
    await t.pumpAndSettle();
    expect(find.text('ICE-X'), findsWidgets);
    catalogError = 'account_changed';
    await t.tap(find.byTooltip('刷新应用'));
    await t.pumpAndSettle();
    expect(find.text('ICE-X'), findsNothing);
  });

  testWidgets('Resuming in the middle of the list preserves scroll position', (
    tester,
  ) async {
    data = [for (var i = 0; i < 60; i++) entry('app-$i', '应用 $i', 'lynx')];
    await launch(tester);
    await tester.drag(find.byType(ListView), const Offset(0, -900));
    await tester.pumpAndSettle();
    final scroll = tester
        .state<ScrollableState>(find.byType(Scrollable).first)
        .position;
    final offset = scroll.pixels;
    expect(offset, greaterThan(500));
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();
    expect(scroll.pixels, offset);
    expect(calls.where((c) => c.method == 'catalog'), hasLength(2));
  });

  testWidgets(
    'Legacy and versioned capabilities enforce required features only',
    (tester) async {
      data = [
        {
          ...data.first,
          'required': ['networkGroups'],
          'missingReasons': {'networkGroups': '此版本未开放'},
        },
        {
          ...data[1],
          'capabilities': {'mediaHeaders': 1},
          'required': ['mediaHeaders'],
          'optional': ['splitTracks'],
        },
        {
          ...data[2],
          'required': ['securePersistence'],
          'capabilities': {'securePersistence': 2},
        },
        data.last,
      ];
      await launch(tester);
      expect(find.textContaining('此版本未开放'), findsOneWidget);
      expect(find.textContaining('安全保存登录状态'), findsOneWidget);
      expect(find.textContaining('音视频分轨，可使用基础功能'), findsOneWidget);
      expect(find.text('打开'), findsNWidgets(2));
      expect(find.bySemanticsLabel('打开 喵喵'), findsOneWidget);
    },
  );

  testWidgets(
    'Missing required capability in current session blocks focus but allows close',
    (tester) async {
      data = [
        {
          ...data.first,
          'required': ['networkGroups'],
          'capabilities': {'networkGroups': 1},
        },
      ];
      snapshot = [
        {...session('ready', 3), 'capabilities': <String, int>{}},
      ];
      await launch(tester);
      expect(find.textContaining('网络域组授权'), findsOneWidget);
      expect(find.text('继续'), findsNothing);
      expect(find.byTooltip('关闭 ICE-X'), findsOneWidget);
      await sendEvent('closed', 4);
      await tester.pumpAndSettle();
      expect(find.text('打开'), findsOneWidget);
    },
  );

  testWidgets('Only supported actions appear even when the app list is empty', (
    tester,
  ) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(320, 780);
    tester.platformDispatcher.textScaleFactorTestValue = 2;
    addTearDown(tester.view.reset);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    data = [];
    const port = MethodChannel('phub/apps-test/v1');
    final native = <String>[];
    final business = Business(channel: port);
    final capabilities = [
      'apps.home',
      'apps.replays',
      'apps.scan',
      'apps.market',
    ];
    final scanning = Completer<bool>();
    var stores = 0, downloads = 0;
    messenger.setMockMethodCallHandler(port, (call) async {
      if (call.method == 'state') {
        return {
          'scope': 'visitor',
          'roles': [],
          'name': '访客',
          'model': '',
          'engine': 'local',
          'capabilities': capabilities,
        };
      }
      expect(call.method, 'nativePage');
      expect(call.arguments['scope'], 'visitor');
      native.add(call.arguments['page']);
      if (native.last == 'apps.scan') return scanning.future;
      if (native.last == 'apps.home') {
        throw PlatformException(code: 'offline', message: 'sensitive');
      }
      return true;
    });
    addTearDown(() {
      business.dispose();
      messenger.setMockMethodCallHandler(port, null);
    });
    await business.refresh();
    Future<void> render({bool shared = true}) async {
      await tester.pumpWidget(
        MaterialApp(
          home: AppsPage(
            business: business,
            onStore: shared
                ? () async {
                    stores++;
                  }
                : null,
            onDownloads: shared
                ? () async {
                    downloads++;
                  }
                : null,
          ),
        ),
      );
      await tester.pumpAndSettle();
    }

    await render();
    expect(find.text('暂无可用应用'), findsOneWidget);
    expect(find.text('最近对局'), findsNothing);
    for (final title in ['应用市场', '下载管理', '最近使用']) {
      await tester.ensureVisible(find.text(title));
      await tester.pumpAndSettle();
      await tester.tap(find.text(title));
      await tester.pumpAndSettle();
    }
    expect(stores, 1);
    expect(downloads, 1);
    expect(find.text('网络不可用，请检查连接后重试。'), findsOneWidget);
    expect(find.textContaining('sensitive'), findsNothing);
    expect(native, ['apps.home']);
    final catalogReads = calls.where((c) => c.method == 'catalog').length;
    await tester.tap(find.byTooltip('扫一扫'));
    await tester.tap(find.byTooltip('扫一扫'));
    await tester.pump();
    expect(native.where((name) => name == 'apps.scan'), hasLength(1));
    scanning.complete(true);
    await tester.pumpAndSettle();
    expect(
      calls.where((c) => c.method == 'catalog').length,
      greaterThan(catalogReads),
    );
    await render(shared: false);
    await tester.tap(find.text('应用市场'));
    await tester.pumpAndSettle();
    expect(native.last, 'apps.market');
    capabilities.clear();
    await business.refresh();
    await render(shared: false);
    expect(find.byTooltip('扫一扫'), findsNothing);
    for (final title in ['应用市场', '下载管理', '最近使用', '最近对局']) {
      expect(find.text(title), findsNothing);
    }
    expect(find.byTooltip('网络授权'), findsOneWidget);
    expect(find.byTooltip('刷新应用'), findsOneWidget);
  });

  for (final width in [320.0, 768.0, 1280.0]) {
    testWidgets('Responsive layout at $width with large text and keyboard', (
      tester,
    ) async {
      tester.view.devicePixelRatio = 1;
      tester.view.physicalSize = Size(width, 760);
      tester.view.viewInsets = const FakeViewPadding(bottom: 270);
      tester.platformDispatcher.textScaleFactorTestValue = 2;
      addTearDown(tester.view.reset);
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      snapshot = [session('background', 2)];
      await launch(tester);
      expect(tester.takeException(), isNull);
      await tester.ensureVisible(find.byTooltip('关闭 ICE-X'));
      await tester.pumpAndSettle();
      await tester.tap(find.byTooltip('关闭 ICE-X'));
      await tester.pumpAndSettle();
      expect(calls.last.method, 'close');
    });
  }
}
