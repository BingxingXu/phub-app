import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/widgets/runtime_overlay.dart';
import 'package:phub_desktop/host/bootstrap.dart';
import 'package:phub_desktop/host/palette.dart';

void main() {
  const channel = MethodChannel('phub/runtime-overlay');
  late List<MethodCall> sent;
  Future<void> boot(WidgetTester tester, {Widget? app}) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    sent = [];
    messenger.setMockMethodCallHandler(channel, (call) async {
      sent.add(call);
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.pumpWidget(app ?? const MaterialApp(home: RuntimeOverlay()));
    expect(sent.first.method, 'ready');
  }

  Future<void> state(WidgetTester tester, Map data) async {
    await tester.binding.defaultBinaryMessenger.handlePlatformMessage(
      channel.name,
      channel.codec.encodeMethodCall(MethodCall('state', data)),
      (_) {},
    );
    await tester.pumpAndSettle();
  }

  testWidgets(
    'host and overlay use neutral surfaces and ignore device accents',
    (tester) async {
      const theme = MethodChannel('phub/theme');
      final messenger = tester.binding.defaultBinaryMessenger;
      var light = 0xff0054d6;
      var appearance = 'light';
      messenger.setMockMethodCallHandler(
        theme,
        (call) async => {
          'light': light,
          'dark': 0xffa6d0ff,
          'appearance': appearance,
        },
      );
      addTearDown(() => messenger.setMockMethodCallHandler(theme, null));
      await tester.pumpWidget(
        HostThemes(
          builder: (l, d, m) => MaterialApp(
            theme: l,
            darkTheme: d,
            themeMode: m,
            home: const SizedBox.shrink(),
          ),
        ),
      );
      await tester.pumpAndSettle();
      MaterialApp app() => tester.widget<MaterialApp>(find.byType(MaterialApp));
      expect(app().theme!.colorScheme.primary, const Color(0xff007aff));
      expect(app().darkTheme!.colorScheme.primary, const Color(0xff0a84ff));
      expect(app().themeMode, ThemeMode.light);
      expect(app().theme!.scaffoldBackgroundColor, const Color(0xfff2f2f7));
      expect(app().theme!.colorScheme.surface, Colors.white);
      expect(app().darkTheme!.scaffoldBackgroundColor, Colors.black);
      expect(app().darkTheme!.colorScheme.surface, const Color(0xff1c1c1e));
      expect(app().theme!.colorScheme.onSurface, Colors.black);
      expect(app().darkTheme!.colorScheme.onSurface, Colors.white);
      expect(
        app().theme!.switchTheme.trackColor?.resolve({WidgetState.selected}),
        const Color(0xff34c759),
      );
      appearance = 'dark';
      light = 0xff126646;
      await messenger.handlePlatformMessage(
        theme.name,
        theme.codec.encodeMethodCall(const MethodCall('changed')),
        (_) {},
      );
      await tester.pumpAndSettle();
      expect(app().theme!.colorScheme.primary, const Color(0xff007aff));
      expect(app().themeMode, ThemeMode.dark);
    },
  );

  test('very pale accent is toned for legibility', () {
    final colors = hostTheme(
      Brightness.light,
      systemColor: 0xffffffcc,
    ).colorScheme;
    expect(colors.primary.computeLuminance(), lessThan(.184));
  });

  for (final brightness in Brightness.values) {
    testWidgets(
      'neutral capsule reserves blue for active buddy in $brightness',
      (t) async {
        final dark = brightness == Brightness.dark;
        final theme = hostTheme(brightness);
        await boot(
          t,
          app: MaterialApp(theme: theme, home: const RuntimeOverlay()),
        );
        t.view.devicePixelRatio = 1;
        addTearDown(t.view.resetDevicePixelRatio);
        for (final active in [false, true, null]) {
          await state(t, {
            'buttons': active == null ? [698, 0, 96, 48] : [650, 0, 144, 48],
            'buddy': active == null ? null : true,
            'active': active,
          });
          final fill = capsuleFill(t);
          expect(fill.a, inExclusiveRange(0, 1));
          expect(fill.withValues(alpha: 1), dark ? Colors.black : Colors.white);
          final icons = IconTheme.of(t.element(find.byType(IconButton).first));
          expect(icons.color, dark ? Colors.white : Colors.black);
          if (active != null) {
            final chip = t.widget<AnimatedContainer>(
              find.descendant(
                of: find.bySemanticsLabel('陪玩'),
                matching: find.byType(AnimatedContainer),
              ),
            );
            expect(
              (chip.decoration as ShapeDecoration).color,
              active ? theme.colorScheme.primary : Colors.transparent,
            );
          }
        }
      },
    );
  }

  testWidgets('explicit blue palette keeps its tinted capsule', (t) async {
    const blue = HostPalette.blue;
    await boot(
      t,
      app: PaletteScope(
        current: blue,
        select: (_) async {},
        child: MaterialApp(
          theme: hostTheme(Brightness.light, systemColor: blue.light),
          home: const RuntimeOverlay(),
        ),
      ),
    );
    await state(t, {
      'buttons': [698, 0, 96, 48],
    });
    final fill = capsuleFill(t);
    expect(fill.b, greaterThan(fill.r));
  });

  testWidgets(
    'companion reply scrolls only on overflow and resets on replacement',
    (t) async {
      await boot(t);
      t.view.devicePixelRatio = 2;
      addTearDown(t.view.resetDevicePixelRatio);
      Future<void> reply(String? text, {int width = 280}) async {
        await t.binding.defaultBinaryMessenger.handlePlatformMessage(
          channel.name,
          channel.codec.encodeMethodCall(
            MethodCall('state', {
              'buttons': [494, 20, 290, 96],
              'buddy': true,
              'active': true,
              if (text != null)
                'reply': {
                  'text': text,
                  'bounds': [24, 20, width, 96],
                },
            }),
          ),
          (_) {},
        );
        await t.pump();
      }

      await reply('加油');
      final short = find.text('加油');
      expect(short, findsOneWidget);
      expect(t.getTopLeft(short).dx, 20);
      expect(t.getCenter(short).dy, closeTo(34, 1));
      expect(t.widget<Text>(short).maxLines, 1);
      await t.pump(const Duration(seconds: 2));
      expect(t.getTopLeft(short).dx, 20);
      final long = '这是一条很长的陪玩回复' * 4;
      await reply(long);
      await t.pump(const Duration(seconds: 1));
      await t.pump();
      await t.pump(const Duration(seconds: 1));
      expect(t.getTopLeft(find.text(long)).dx, lessThan(20));
      await t.tap(find.byTooltip('更多'));
      expect(sent.last.method, 'more');
      await reply('新的消息');
      expect(t.getTopLeft(find.text('新的消息')).dx, 20);
      await reply(long);
      await reply(long, width: 1100);
      await t.pump(const Duration(seconds: 2));
      expect(t.getTopLeft(find.text(long)).dx, 20);
      await reply(null);
      expect(find.text(long), findsNothing);
      expect(find.byTooltip('关闭应用'), findsOneWidget);
    },
  );

  testWidgets('mobile runtime routes tasks and dismisses its modal', (
    tester,
  ) async {
    await boot(tester);
    await state(tester, {
      'session': 'a',
      'title': '示例',
      'actions': [
        {'id': 'tasks', 'label': '任务', 'group': 1},
      ],
    });
    await tester.tap(find.byTooltip('更多'));
    await tester.pumpAndSettle();
    expect(find.text('示例'), findsOneWidget);
    expect(sent.last.arguments['modal'], true);
    await tester.tap(find.text('任务'));
    await tester.pumpAndSettle();
    expect(sent.any((call) => call.method == 'tasks'), isTrue);
    expect(sent.last.arguments['modal'], false);
  });

  testWidgets(
    'Android overlay forwards host-owned switches and sheet identity',
    (tester) async {
      await boot(tester);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.resetDevicePixelRatio);
      final base = {
        'buttons': [650, 0, 144, 48],
        'buddy': true,
        'active': true,
        'label': '陪玩',
      };
      await state(tester, base);
      expect(find.text('陪玩'), findsNothing);
      final cat = find.bySemanticsLabel('陪玩');
      expect(cat, findsOneWidget);
      expect(tester.getCenter(cat).dx, closeTo(674, 1));
      expect(tester.getCenter(find.byTooltip('更多')).dx, closeTo(722, 1));
      await tester.tap(cat);
      expect(sent.last.method, 'buddy');
      await tester.tap(find.byTooltip('更多'));
      expect(sent.last.method, 'more');
      await tester.tap(find.byTooltip('关闭应用'));
      expect(sent.last.method, 'close');
      await state(tester, {...base, 'active': false, 'enabled': false});
      await tester.tap(cat);
      expect(sent.last.method, 'close');
      await state(tester, {
        ...base,
        'buddy': null,
        'buttons': [698, 0, 96, 48],
      });
      expect(cat, findsNothing);
      expect(tester.getCenter(find.byTooltip('更多')).dx, closeTo(722, 1));
      await state(tester, {
        ...base,
        'sheet': {
          'id': 22,
          'title': '角色陪伴',
          'items': [
            {
              'kind': 'toggle',
              'group': 1,
              'id': 8,
              'checked': true,
              'label': '开启陪伴',
            },
            {
              'kind': 'toggle',
              'group': 2,
              'id': 9,
              'enabled': false,
              'label': '语音播报',
            },
          ],
        },
      });
      await tester.tap(find.text('开启陪伴'));
      expect(sent.last.method, 'select');
      expect(sent.last.arguments, {'sheet': 22, 'id': 8});
      await tester.tap(find.text('语音播报'));
      expect(sent.last.arguments['id'], 8);
      await tester.tapAt(const Offset(10, 10));
      expect(sent.last.method, 'dismiss');
      expect(sent.last.arguments, 22);
    },
  );
}

Color capsuleFill(WidgetTester tester) => tester
    .widgetList<Container>(
      find.descendant(
        of: find.byType(RuntimeOverlay),
        matching: find.byType(Container),
      ),
    )
    .map((widget) => widget.decoration)
    .whereType<ShapeDecoration>()
    .first
    .color!;
