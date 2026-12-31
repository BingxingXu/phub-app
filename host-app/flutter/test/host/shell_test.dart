import 'dart:async';

import 'dart:io';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:liquid_glass_widgets/liquid_glass_widgets.dart'
    show AdaptiveLiquidGlassLayer, GlassPerformanceMonitor, GlassTabBar;
import 'package:phub_desktop/host/bootstrap.dart';
import 'package:phub_desktop/host/palette.dart';
import 'package:path_provider_platform_interface/path_provider_platform_interface.dart';

import 'package:flutter_riverpod/flutter_riverpod.dart' show ProviderScope;
import 'package:phub_desktop/host/services/host_state.dart'
    show businessProvider;

import 'model_fixture.dart';

class _ThemeDirectory extends PathProviderPlatform {
  final root = Directory.systemTemp.createTempSync('phub-theme-');
  @override
  Future<String> getApplicationSupportPath() async => root.path;
}

void main() {
  late FixtureHandler handle;
  final binding = TestWidgetsFlutterBinding.ensureInitialized();
  final messenger = binding.defaultBinaryMessenger;
  const business = MethodChannel('phub/business/v1');
  const host = MethodChannel('phub/host/v1');
  const events = MethodChannel('phub/host/events/v1');
  late Completer<bool> serviceWindow;
  late List<MethodCall> turns;
  late bool serviceOpened;
  final replays = <Completer<bool>>[];
  var replayEnabled = false;
  var stops = 0;
  final reads = <String>[];
  var images = false;
  int? serviceReads;
  String? language;
  String? serviceError;
  setUp(() {
    reads.clear();
    images = false;
    serviceError = null;
    replayEnabled = false;
    replays.clear();
    stops = 0;
    serviceReads = null;
    language = null;
    serviceWindow = Completer<bool>();
    turns = [];
    serviceOpened = false;
    handle = (call) async {
      if (call.method == 'hostManagement' &&
          call.arguments['action'] == 'radioRecords') {
        expect(call.arguments['page'], 'devices');
        reads.add('radioRecords');
        return {'items': []};
      }
      reads.add(call.method);
      return switch (call.method) {
        'state' => {
          'scope': 'a',
          'language': language ?? 'zh',
          'name': '访客',
          'model': '测试模型',
          'engine': 'local',
          'localReady': true,
          'capabilities': [
            'market',
            if (language != null) ...['hostPreferences', 'profile.language'],
            'login',
            'voice',
            if (replayEnabled) 'replayVoice',
            'services',
            'deviceList',
            if (images) 'pickChatImage',
            if (serviceReads != null) 'serviceList',
            'devices',
            'downloads',
            'permissions',
            'roles',
            'settings',
          ],
          'roles': [
            {'id': 'phub.builtin.xiaopi', 'name': '小皮'},
          ],
          'privateServices': [
            {
              'id': 'score',
              'command': '/score',
              'reply': '当前分数是 {0} 分。',
              'minimum': 0,
              'maximum': 99,
            },
          ],
        },
        'hostSettings' => () {
          expect(call.arguments['page'], 'profile.language');
          if (call.arguments['action'] == 'set') {
            language = call.arguments['value'];
          }
          return {'value': language};
        }(),
        'history' => [
          if (replayEnabled) {'role': 'assistant', 'text': '已保存'},
        ],
        'speakText' => (replays..add(Completer<bool>())).last.future,
        'stopVoice' => () {
          stops++;
          return true;
        }(),
        'pickChatImage' => {
          'token': 'photo',
          'bytes': File('test/fixtures/icon.png').readAsBytesSync(),
        },
        'services' => () {
          serviceReads = serviceReads! + 1;
          return [
            {
              'id': 'phub.video',
              'title': '视频服务 · Video Service',
              'builtIn': true,
            },
            {'id': 'custom', 'title': '下载'},
          ];
        }(),
        'nativePage' when call.arguments['page'] == 'services' => () {
          serviceOpened = true;
          if (serviceError != null) {
            throw PlatformException(code: serviceError!);
          }
          return serviceWindow.future;
        }(),
        'readCounter' => () {
          turns.add(call);
          return {'value': 7, 'answer': '7'};
        }(),
        'fixtureGenerate' => () {
          turns.add(call);
          if (serviceError != null) {
            throw PlatformException(code: serviceError!);
          }
          return {'text': '当前分数是 7 分。', 'temporary': true};
        }(),
        'market' => [
          {'id': 'demo', 'title': '测试游戏', 'available': true},
        ],
        'downloads' => [],
        _ => true,
      };
    };
    messenger.setMockMethodCallHandler(business, handle);
    messenger.setMockMethodCallHandler(host, (call) async {
      reads.add(call.method);
      return switch (call.method) {
        'catalog' => [
          {
            'entryId': '1',
            'title': 'ICE-X',
            'description': '本地',
            'runtime': 'lynx',
            'iconKey': 'lynx',
            'available': true,
          },
        ],
        _ => [],
      };
    });
    messenger.setMockMethodCallHandler(events, (_) async => null);
  });
  tearDown(() {
    for (final c in [host, events, business]) {
      messenger.setMockMethodCallHandler(c, null);
    }
  });
  testWidgets('shell renders attachment changes without relying on resume', (
    t,
  ) async {
    images = true;
    await t.pumpWidget(withModelFixture(HostApp(), handle));
    await t.pumpAndSettle();
    await t.tap(find.byTooltip('添加图片'));
    await t.pumpAndSettle();
    expect(find.byTooltip('移除图片'), findsOneWidget);
    await t.tap(find.byTooltip('移除图片'));
    await t.pumpAndSettle();
    expect(find.byTooltip('移除图片'), findsNothing);
    expect(reads, contains('discardChatImage'));
  });

  testWidgets('resume on profile defers hidden tab reads until visible', (
    t,
  ) async {
    await t.pumpWidget(withModelFixture(HostApp(), handle));
    await t.pumpAndSettle();
    Future<void> tab(String name) async {
      await t.tapAt(t.getCenter(find.bySemanticsLabel(name).first));
      await t.pumpAndSettle();
    }

    for (final name in ['应用', '设备', '我的']) {
      await tab(name);
    }
    reads.clear();
    for (final state in [
      AppLifecycleState.inactive,
      AppLifecycleState.hidden,
      AppLifecycleState.paused,
      AppLifecycleState.hidden,
      AppLifecycleState.inactive,
      AppLifecycleState.resumed,
    ]) {
      binding.handleAppLifecycleStateChanged(state);
    }
    await t.pumpAndSettle();
    expect(
      reads.where(
        ['history', 'catalog', 'snapshot', 'grants', 'radioRecords'].contains,
      ),
      isEmpty,
    );
    expect(reads.where((m) => m == 'state'), hasLength(1));
    expect(reads.where((m) => m == 'stopVoice'), hasLength(1));
    await tab('应用');
    expect(reads.where((m) => m == 'catalog'), hasLength(1));
    await tab('设备');
    expect(reads.where((m) => m == 'radioRecords'), hasLength(1));
    await tab('应用');
    expect(reads.where((m) => m == 'catalog'), hasLength(1));
    await tab('聊天');
    expect(reads.where((m) => m == 'history'), hasLength(1));
  });

  testWidgets(
    'leaving chat or hiding the host stops playback and ignores late failures',
    (t) async {
      replayEnabled = true;
      await t.pumpWidget(withModelFixture(HostApp(), handle));
      await t.pumpAndSettle();
      final play = find.byTooltip('朗读这条回复');
      final stop = find.byTooltip('停止朗读');
      await t.tap(play);
      await t.pumpAndSettle();
      expect(stop, findsOneWidget);
      await t.tapAt(t.getCenter(find.bySemanticsLabel('应用').first));
      await t.pumpAndSettle();
      expect(stops, 1);
      await binding.handlePopRoute();
      await t.pumpAndSettle();
      await t.tap(play);
      await t.pumpAndSettle();
      replays.first.completeError(PlatformException(code: 'busy'));
      await t.pumpAndSettle();
      expect(stop, findsOneWidget);
      binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
      binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
      await t.pumpAndSettle();
      expect(stops, 2);
      binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
      binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      replays.last.complete(false);
      await t.pumpAndSettle();
      expect(play, findsOneWidget);
      expect(find.textContaining('当前任务正在运行'), findsNothing);
      await t.pumpWidget(const SizedBox());
    },
  );
  testWidgets('foreground and one-shot score denials explain recovery', (
    t,
  ) async {
    await t.pumpWidget(withModelFixture(HostApp(), handle));
    await t.pumpAndSettle();
    await t.tapAt(t.getCenter(find.bySemanticsLabel('设备').first));
    await t.pumpAndSettle();
    serviceError = 'foreground_required';
    await t.tap(find.text('管理服务'));
    await t.pumpAndSettle();
    expect(find.textContaining('将 PHub 切回前台'), findsOneWidget);
    await binding.handlePopRoute();
    await t.pumpAndSettle();
    serviceError = null;
    await t.enterText(find.byKey(const ValueKey('chat-input')), '/score');
    await t.pumpAndSettle();
    await t.tap(find.byTooltip('发送'));
    await t.pumpAndSettle();
    expect(find.textContaining('允许小皮读取一次'), findsOneWidget);
    expect(find.text('请先登录或重新授权。'), findsNothing);
    await t.pumpWidget(const SizedBox());
  });
  testWidgets('chat remains usable while native service window is open', (
    t,
  ) async {
    await t.binding.setSurfaceSize(const Size(1200, 760));
    addTearDown(() => t.binding.setSurfaceSize(null));
    await t.pumpWidget(withModelFixture(HostApp(), handle));
    await t.pumpAndSettle();
    await t.tapAt(t.getCenter(find.bySemanticsLabel('设备').first));
    await t.pumpAndSettle();
    await t.tap(find.text('管理服务'));
    await t.pumpAndSettle();
    expect(serviceOpened, isTrue);
    expect(serviceWindow.isCompleted, isFalse);
    ProviderScope.containerOf(
      t.element(find.byType(HostApp)),
      listen: false,
    ).read(businessProvider).score = {
      'serviceId': 'score',
      'session': 'window1',
      'actions': <String>[],
      'sequence': 1,
      'reading': true,
    };
    await binding.handlePopRoute();
    await t.pumpAndSettle();
    await t.enterText(find.byKey(const ValueKey('chat-input')), '/score');
    await t.pumpAndSettle();
    await t.tap(find.byTooltip('发送'));
    await t.pumpAndSettle();
    expect(turns.single.method, 'readCounter');
    expect(turns.single.arguments, containsPair('scope', 'a'));
    expect(turns.single.arguments, containsPair('role', 'phub.builtin.xiaopi'));
    expect(turns.single.arguments, containsPair('session', 'window1'));
    expect(turns.single.arguments, isNot(contains('text')));
    expect(find.text('当前分数是 7 分。'), findsOneWidget);
    serviceWindow.complete(true);
    await t.pumpAndSettle();
    expect(t.takeException(), isNull);
    await t.pumpWidget(const SizedBox());
    await t.pumpWidget(withModelFixture(HostApp(), handle));
    await t.pumpAndSettle();
    expect(find.text('当前分数是 7 分。'), findsNothing);
    await t.pumpWidget(const SizedBox());
  });

  testWidgets(
    'Android draws behind the gesture bar and follows theme changes',
    (t) async {
      final modes = <Object?>[];
      messenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
        if (call.method == 'SystemChrome.setEnabledSystemUIMode') {
          modes.add(call.arguments);
        }
        return null;
      });
      t.view.devicePixelRatio = 1;
      t.view.physicalSize = const Size(390, 800);
      t.view.padding = t.view.viewPadding = const FakeViewPadding(
        top: 32,
        bottom: 24,
      );
      t.platformDispatcher.platformBrightnessTestValue = Brightness.dark;
      addTearDown(() {
        messenger.setMockMethodCallHandler(SystemChannels.platform, null);
        GlassPerformanceMonitor.stop();
        t.view.reset();
        t.platformDispatcher.clearPlatformBrightnessTestValue();
      });
      await initializeHost();
      await t.pumpWidget(withModelFixture(HostApp(), handle));
      await t.pumpAndSettle();
      expect(modes, [SystemUiMode.edgeToEdge.toString()]);
      await t.tapAt(t.getCenter(find.bySemanticsLabel('设备').first));
      await t.pumpAndSettle();
      // The scroll viewport itself must extend under both bars, not just the scaffold.
      const screen = Rect.fromLTWH(0, 0, 390, 800);
      expect(t.getRect(find.byType(ListView).first), screen);
      expect(t.getTopLeft(find.text('设备').first).dy, greaterThanOrEqualTo(32));
      expect(
        t.getBottomLeft(find.byType(GlassTabBar)).dy,
        lessThanOrEqualTo(776),
      );
      await t.tapAt(t.getCenter(find.bySemanticsLabel('我的').first));
      await t.pumpAndSettle();
      expect(t.getRect(find.byType(ListView).first), screen);
      await t.tap(find.text('主题'));
      await t.pumpAndSettle();
      expect(t.getBottomLeft(find.byType(ListView).first).dy, screen.bottom);
      await binding.handlePopRoute();
      await t.pumpAndSettle();
      binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
      binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await t.pumpAndSettle();
      expect(modes, List.filled(2, SystemUiMode.edgeToEdge.toString()));
      for (final mode in [Brightness.dark, Brightness.light]) {
        t.platformDispatcher.platformBrightnessTestValue = mode;
        await t.pumpAndSettle();
        final style = SystemChrome.latestStyle!;
        expect(style.statusBarColor, Colors.transparent);
        expect(style.systemStatusBarContrastEnforced, isFalse);
        expect(style.systemNavigationBarColor, Colors.transparent);
        expect(style.systemNavigationBarDividerColor, Colors.transparent);
        expect(style.systemNavigationBarContrastEnforced, isFalse);
        expect(
          style.systemNavigationBarIconBrightness,
          mode == Brightness.dark ? Brightness.light : Brightness.dark,
        );
      }
      await t.pumpWidget(const SizedBox());
    },
  );

  testWidgets(
    'dark tab bar keeps a dark backdrop while returning from settings',
    (t) async {
      language = 'zh';
      t.view.devicePixelRatio = 1;
      t.view.physicalSize = const Size(390, 800);
      t.platformDispatcher.platformBrightnessTestValue = Brightness.dark;
      addTearDown(t.view.reset);
      addTearDown(t.platformDispatcher.clearPlatformBrightnessTestValue);
      await t.pumpWidget(withModelFixture(HostApp(), handle));
      await t.pumpAndSettle();
      await t.tapAt(t.getCenter(find.bySemanticsLabel('我的').first));
      await t.pumpAndSettle();
      await t.tap(find.text('语言'));
      await t.pumpAndSettle();
      expect(find.text('界面语言'), findsOneWidget);

      final bar = find.byType(GlassTabBar);
      final layer = find.descendant(
        of: bar,
        matching: find.byType(AdaptiveLiquidGlassLayer),
      );
      await binding.handlePopRoute();
      await t.pump();
      var fadeFrames = 0;
      // During a partial fade Impeller cannot sample the page behind the bar.
      for (var frame = 0; frame < 32; frame++) {
        await t.pump(const Duration(milliseconds: 16));
        final fading = t
            .widgetList<FadeTransition>(
              find.ancestor(of: bar, matching: find.byType(FadeTransition)),
            )
            .any((fade) => fade.opacity.value > 0 && fade.opacity.value < 1);
        if (!fading) continue;
        fadeFrames++;
        final theme = Theme.of(t.element(bar));
        expect(theme.brightness, Brightness.dark);
        final settings = t
            .widget<AdaptiveLiquidGlassLayer>(layer.first)
            .settings!;
        expect(
          settings.platformViewFallbackColor,
          theme.scaffoldBackgroundColor,
        );
      }
      expect(fadeFrames, greaterThan(0));
      await t.pumpAndSettle();
      expect(
        t.widget<GlassTabBar>(bar).settings!.glassColor,
        Colors.transparent,
      );
      expect(find.text('语言'), findsOneWidget);
    },
  );

  test(
    'legacy palette and invalid settings use neutral, explicit purple stays',
    () async {
      final previous = PathProviderPlatform.instance;
      final storage = _ThemeDirectory();
      PathProviderPlatform.instance = storage;
      addTearDown(() {
        PathProviderPlatform.instance = previous;
        storage.root.deleteSync(recursive: true);
      });
      final file = File('${storage.root.path}/host-palette');
      for (final key in ['system', 'unknown', 'purple']) {
        file.writeAsStringSync(key);
        expect(
          (await HostPalette.read()).label,
          key == 'purple' ? '鸢尾紫' : '无主题色',
        );
      }
    },
  );

  testWidgets('Theme below Language updates the shell and survives restart', (
    t,
  ) async {
    final previous = PathProviderPlatform.instance;
    final storage = _ThemeDirectory();
    PathProviderPlatform.instance = storage;
    const channel = MethodChannel('phub/theme');
    messenger.setMockMethodCallHandler(
      channel,
      (_) async => {'light': 0xff006644, 'dark': 0xff7ae6c2},
    );
    language = 'zh';
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(390, 800);
    addTearDown(() {
      PathProviderPlatform.instance = previous;
      storage.root.deleteSync(recursive: true);
      messenger.setMockMethodCallHandler(channel, null);
      t.view.reset();
      t.platformDispatcher.clearPlatformBrightnessTestValue();
    });
    Future<void> start(String label) async {
      await t.pumpWidget(withModelFixture(HostApp(), handle));
      await t.pumpAndSettle();
      await t.tapAt(t.getCenter(find.bySemanticsLabel(label).first));
      await t.pumpAndSettle();
    }

    Future<void> choose(String label) async {
      await t.ensureVisible(find.text(label));
      await t.tap(find.text(label));
      await t.pumpAndSettle();
    }

    ThemeData theme() => Theme.of(t.element(find.byType(Scaffold).last));
    await start('我的');
    expect(find.text('主题'), findsOneWidget);
    expect(
      t.getTopLeft(find.text('主题')).dy,
      greaterThan(t.getTopLeft(find.text('语言')).dy),
    );
    expect(find.text('无主题色'), findsOneWidget);
    expect(theme().colorScheme.primary, const Color(0xff007aff));
    await choose('主题');
    expect(find.text('跟随系统'), findsNothing);
    await choose('鸢尾紫');
    expect(theme().colorScheme.primary, const Color(0xff7929a8));
    final purple = theme();
    final accents = <Color>{purple.colorScheme.primary};
    for (final label in ['冰川青', '松林绿', '琥珀橙', '玫瑰红', '海湾蓝']) {
      await choose(label);
      accents.add(theme().colorScheme.primary);
    }
    expect(accents, hasLength(6));
    final blue = theme();
    expect(blue.scaffoldBackgroundColor, isNot(purple.scaffoldBackgroundColor));
    expect(blue.colorScheme.surface, isNot(purple.colorScheme.surface));
    await binding.handlePopRoute();
    await t.pumpAndSettle();
    expect(find.text('海湾蓝'), findsOneWidget);
    expect(
      t.widget<GlassTabBar>(find.byType(GlassTabBar)).selectedIconColor,
      blue.colorScheme.primary,
    );
    await t.pumpWidget(const SizedBox());
    language = 'en';
    await start('Me');
    expect(find.text('Blue'), findsOneWidget);
    expect(theme().colorScheme.primary, blue.colorScheme.primary);
    messenger.setMockMethodCallHandler(channel, (_) async => {});
    await messenger.handlePlatformMessage(
      channel.name,
      channel.codec.encodeMethodCall(const MethodCall('changed')),
      (_) {},
    );
    await t.pumpAndSettle();
    await choose('Theme');
    expect(find.text('No Theme Color'), findsOneWidget);
    expect(find.text('System default'), findsNothing);
    t.platformDispatcher.platformBrightnessTestValue = Brightness.dark;
    await t.pumpAndSettle();
    expect(theme().brightness, Brightness.dark);
    expect(theme().colorScheme.primary, const Color(0xff92c8ff));
    await choose('No Theme Color');
    expect(await HostPalette.read(), HostPalette.neutral);
    expect(theme().colorScheme.primary, const Color(0xff0a84ff));
    await t.pumpWidget(const SizedBox());
    messenger.setMockMethodCallHandler(
      channel,
      (_) async => {'dark': 0xffffb87d},
    );
    await start('Me');
    expect(find.text('No Theme Color'), findsOneWidget);
    expect(theme().colorScheme.primary, const Color(0xff0a84ff));
    await choose('Theme');
    storage.root.deleteSync(recursive: true);
    File(storage.root.path).createSync();
    try {
      await choose('Rose');
      expect(find.text("Couldn't save. Try again later."), findsOneWidget);
      expect(theme().colorScheme.primary, const Color(0xff0a84ff));
    } finally {
      File(storage.root.path).deleteSync();
      storage.root.createSync();
    }
    await t.pumpWidget(const SizedBox());
  });

  testWidgets(
    'language changes update the open page and previously visited tabs',
    (t) async {
      language = 'zh';
      serviceReads = 0;
      t.view.devicePixelRatio = 1;
      t.view.physicalSize = const Size(390, 800);
      addTearDown(t.view.reset);
      await t.pumpWidget(withModelFixture(HostApp(), handle));
      await t.pumpAndSettle();
      Future<void> tab(String label) async {
        await t.tapAt(t.getCenter(find.bySemanticsLabel(label).first));
        await t.pumpAndSettle();
      }

      await tab('设备');
      expect(find.text('已安装的服务'), findsOneWidget);
      await tab('我的');
      await t.tap(find.text('语言'));
      await t.pumpAndSettle();
      await t.tap(find.text('English'));
      await t.pumpAndSettle();
      expect(language, 'en');
      expect(find.text('Language'), findsOneWidget);
      await binding.handlePopRoute();
      await t.pumpAndSettle();
      expect(find.text('Language'), findsOneWidget);
      await tab('Devices');
      expect(find.text('Installed services'), findsOneWidget);
      expect(find.text('Video Service'), findsOneWidget);
      expect(find.text('下载'), findsOneWidget);
      expect(serviceReads, 1);
      await tab('Apps');
      expect(find.byTooltip('App market'), findsOneWidget);
      await tab('Chats');
      expect(find.bySemanticsLabel('Chats'), findsWidgets);
      await tab('Me');
      await t.tap(find.text('Language'));
      await t.pumpAndSettle();
      await t.tap(find.text('简体中文'));
      await t.pumpAndSettle();
      expect(find.text('界面语言'), findsOneWidget);
      await binding.handlePopRoute();
      await t.pumpAndSettle();
      expect(find.bySemanticsLabel('设备'), findsWidgets);
    },
  );

  testWidgets(
    'system language tracks platform locale changes on a small phone',
    (t) async {
      language = '';
      serviceReads = 0;
      t.view.devicePixelRatio = 1;
      t.view.physicalSize = const Size(320, 640);
      addTearDown(t.view.reset);
      addTearDown(t.platformDispatcher.clearLocalesTestValue);
      t.platformDispatcher.localesTestValue = const [Locale('en', 'US')];
      await t.pumpWidget(withModelFixture(HostApp(), handle));
      await t.pumpAndSettle();
      expect(find.bySemanticsLabel('Devices'), findsWidgets);
      await t.tapAt(t.getCenter(find.bySemanticsLabel('Devices').first));
      await t.pumpAndSettle();
      expect(find.text('Installed services'), findsOneWidget);
      t.platformDispatcher.localesTestValue = const [Locale('zh', 'CN')];
      await t.pumpAndSettle();
      expect(find.text('已安装的服务'), findsOneWidget);
    },
  );

  testWidgets('direct chat keeps send above the floating phone tabs', (
    t,
  ) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(390, 800);
    addTearDown(t.view.reset);
    await t.pumpWidget(withModelFixture(HostApp(), handle));
    await t.pumpAndSettle();
    final send = find.byKey(const ValueKey('chat-send'));
    expect(
      t.getBottomLeft(send).dy,
      lessThanOrEqualTo(t.getTopLeft(find.byType(GlassTabBar)).dy),
    );
    expect(send.hitTestable(), findsOneWidget);
  });

  testWidgets('phone tabs reuse the installed service list', (t) async {
    serviceReads = 0;
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(390, 800);
    addTearDown(t.view.reset);
    await t.pumpWidget(withModelFixture(HostApp(), handle));
    await t.pumpAndSettle();
    for (final tab in ['设备', '应用', '设备']) {
      await t.tapAt(t.getCenter(find.bySemanticsLabel(tab).first));
      await t.pumpAndSettle();
    }
    expect(find.text('视频服务'), findsOneWidget);
    expect(serviceReads, 1);
  });

  testWidgets('dragging the glass indicator navigates to the next tab', (
    t,
  ) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(390, 800);
    addTearDown(t.view.reset);
    await t.pumpWidget(withModelFixture(HostApp(), handle));
    await t.pumpAndSettle();
    final start = t.getCenter(find.bySemanticsLabel('聊天').first);
    final end = t.getCenter(find.bySemanticsLabel('应用').first);
    await t.timedDragFrom(
      start,
      end - start,
      const Duration(milliseconds: 850),
    );
    await t.pumpAndSettle();
    expect(find.text('ICE-X'), findsOneWidget);
  });

  for (final width in [320.0, 768.0, 1280.0]) {
    testWidgets('shared shell navigation, market, back and large type $width', (
      t,
    ) async {
      t.view.devicePixelRatio = 1;
      t.view.physicalSize = Size(width, 720);
      t.platformDispatcher.textScaleFactorTestValue = width < 1000 ? 2.0 : 1.0;
      void checkIcons(String page) {
        final icons = t.widgetList<Icon>(find.byType(Icon));
        expect(icons, isNotEmpty, reason: page);
        for (final icon in icons) {
          if (icon.icon == null) continue;
          expect(
            icon.icon!.fontFamily,
            CupertinoIcons.iconFont,
            reason: '$page ${icon.icon}',
          );
          expect(icon.icon!.fontPackage, CupertinoIcons.iconFontPackage);
        }
      }

      addTearDown(() {
        t.view.resetDevicePixelRatio();
        t.view.resetPhysicalSize();
        t.platformDispatcher.clearTextScaleFactorTestValue();
      });
      await t.pumpWidget(withModelFixture(HostApp(), handle));
      await t.pumpAndSettle();
      expect(find.byKey(const ValueKey('chat-input')), findsOneWidget);
      checkIcons('聊天');
      Future<void> tab(String title) async {
        await t.tapAt(t.getCenter(find.bySemanticsLabel(title).first));
        await t.pumpAndSettle();
        expect(t.takeException(), isNull);
        checkIcons(title);
      }

      await tab('应用');
      expect(find.text('ICE-X'), findsOneWidget);
      await t.tap(find.byTooltip('应用市场'));
      await t.pumpAndSettle();
      expect(find.text('测试游戏'), findsOneWidget);
      checkIcons('应用市场');
      await binding.handlePopRoute();
      await t.pumpAndSettle();
      await tab('设备');
      expect(find.text('设备'), findsWidgets);
      await tab('我的');
      expect(find.text('对话模型'), findsOneWidget);
      await binding.handlePopRoute();
      await t.pumpAndSettle();
      expect(find.byKey(const ValueKey('chat-input')), findsOneWidget);
      expect(t.takeException(), isNull);
      await t.pumpWidget(const SizedBox());
    });
  }
}
