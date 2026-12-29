import 'dart:io';
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:liquid_glass_widgets/liquid_glass_widgets.dart';
import 'package:phub_desktop/main.dart';
import 'package:phub_desktop/runner.dart';

class _Window extends Session {
  _Window(super.app);

  final calls = <String>[];

  @override
  int? pid;

  @override
  bool get running => pid != null;

  @override
  Future<void> open() async {
    calls.add(running ? 'focus' : 'open');
    pid = 4021;
    error = null;
    notifyListeners();
  }

  @override
  Future<void> close() async {
    calls.add('close');
    pid = null;
    notifyListeners();
  }
}

void main() {
  setUpAll(() => MiniApp.load(Directory('test/fixtures')));
  testWidgets('Only the games build includes the native game', (tester) async {
    await tester.pumpWidget(Desktop(createSessions(includeGames: false)));
    expect(find.text('ICE-X'), findsOneWidget);
    expect(find.text('LibreTV'), findsOneWidget);
    expect(find.text('接星星'), findsNothing);
    expect(find.byType(GlassButton), findsNWidgets(2));
    await tester.pumpWidget(Desktop(createSessions(includeGames: true)));
    expect(find.text('接星星'), findsOneWidget);
    expect(find.byType(GlassButton), findsNWidgets(3));
  });

  testWidgets(
    'Open, focus and close the selected window, reporting each native event',
    (tester) async {
      final game = _Window(
        MiniApp.values.singleWhere((a) => a.id == 'phaser-stars'),
      );
      await tester.pumpWidget(
        Desktop([...createSessions(includeGames: false), game]),
      );
      await tester.tap(find.byKey(const ValueKey('open-phaser-stars')));
      await tester.pumpAndSettle();
      expect(find.text('1 个窗口运行中'), findsOneWidget);
      expect(find.textContaining('PID 4021'), findsOneWidget);
      game.onLine('PHUB loaded');
      game.onLine('PHUB bridge gameIntro');
      await tester.pump();
      expect(find.textContaining('首帧已显示'), findsNothing);
      expect(find.textContaining('已回调'), findsNothing);
      game.onLine('PHUB firstScreen');
      await tester.pump();
      expect(find.textContaining('首帧已显示'), findsOneWidget);
      expect(find.textContaining('已回调'), findsNothing);
      game.onLine('PHUB bridge snapshot');
      await tester.pump();
      expect(find.textContaining('已回调'), findsOneWidget);
      await tester.tap(find.text('显示窗口'));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const ValueKey('close-phaser-stars')));
      await tester.pumpAndSettle();
      expect(game.calls, ['open', 'focus', 'close']);
      expect(find.text('0 个窗口运行中'), findsOneWidget);
      expect(find.text('已关闭 · 首帧已显示 · 已回调'), findsOneWidget);
      expect(find.textContaining('PID'), findsNothing);
      expect(find.text('打开'), findsNWidgets(3));
    },
  );

  testWidgets('Failed launch can be retried with the keyboard', (tester) async {
    final app = _Window(MiniApp.values.singleWhere((a) => a.id == 'ice-x'))
      ..onLine('PHUB error missing-bundle');
    await tester.pumpWidget(Desktop([app]));
    expect(find.textContaining('missing-bundle'), findsOneWidget);
    expect(find.text('重试'), findsOneWidget);
    await tester.sendKeyEvent(LogicalKeyboardKey.tab);
    await tester.pumpAndSettle();
    await tester.sendKeyEvent(LogicalKeyboardKey.enter);
    await tester.pumpAndSettle();
    expect(app.calls, ['open']);
    expect(find.textContaining('missing-bundle'), findsNothing);
  });

  testWidgets('Narrow windows keep every action accessible by scrolling', (
    tester,
  ) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(320, 480);
    addTearDown(tester.view.resetDevicePixelRatio);
    addTearDown(tester.view.resetPhysicalSize);
    final sessions = MiniApp.values.map(_Window.new).toList();
    for (final session in sessions) {
      await session.open();
    }
    await tester.pumpWidget(Desktop(sessions));
    final closeGame = find.byKey(const ValueKey('close-phaser-stars'));
    await tester.ensureVisible(closeGame);
    await tester.pumpAndSettle();
    await tester.tap(closeGame);
    await tester.pumpAndSettle();
    expect(sessions.last.running, isFalse);
    expect(find.text('${sessions.length - 1} 个窗口运行中'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });
}
