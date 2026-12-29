import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/pages/android_scanner.dart';
import 'package:phub_desktop/host/services/business.dart';

void main() {
  const channel = MethodChannel('phub/business/v1');
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  late Business business;
  late List<Map<String, dynamic>> calls;
  late String outcome;
  late bool nativeFrames;

  setUp(() {
    calls = [];
    outcome = 'opened';
    nativeFrames = false;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'state') {
        return {
          'scope': 'owner',
          'name': '访客',
          'roles': [],
          'engine': 'local',
          'model': 'local',
          'capabilities': [
            if (nativeFrames) 'scanFrames' else 'flutterPages',
            'apps.scan',
            'login',
          ],
        };
      }
      if (call.method == 'stopVoice') return true;
      final args = Map<String, dynamic>.from(call.arguments);
      expect(args['scope'], 'owner');
      calls.add(args);
      if (call.method == 'verifyLaunch') {
        expect(args['id'], 'ice-x');
        return true;
      }
      if (call.method == 'hostAccount') {
        if (args['action'] == 'read') return {'google': true};
        throw PlatformException(code: 'cancelled');
      }
      expect(call.method, 'hostScanner');
      expect(args.keys.toSet(), {'scope', 'action'});
      if (args['action'] == 'stop') return {};
      expect(args['action'], 'album');
      if (outcome == 'wrong_origin') {
        throw PlatformException(code: outcome, message: 'sensitive detail');
      }
      return {'state': outcome, if (outcome == 'verified') 'id': 'ice-x'};
    });
    business = Business();
  });

  tearDown(() {
    messenger.setMockMethodCallHandler(channel, null);
    business.dispose();
  });

  Future<void> tap(WidgetTester t, String label) async {
    final button = find.text(label);
    await t.ensureVisible(button);
    await t.tap(button);
    await t.pumpAndSettle();
  }

  Future<void> show(WidgetTester t) async {
    await business.refresh();
    await t.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (context) => Scaffold(
            body: TextButton(
              onPressed: () => openAndroidScanner(context, business),
              child: const Text('打开'),
            ),
          ),
        ),
      ),
    );
    await tap(t, '打开');
    expect(find.text('扫一扫'), findsOneWidget);
    expect(calls, isEmpty);
  }

  testWidgets(
    'scoped native scan verifies the bundled entry before opening it',
    (t) async {
      nativeFrames = true;
      outcome = 'verified';
      const host = MethodChannel('phub/host/v1');
      var opens = 0;
      messenger.setMockMethodCallHandler(host, (call) async {
        expect(call.method, 'open');
        expect(calls.last, {'scope': 'owner', 'id': 'ice-x'});
        expect(call.arguments['entryId'], 'ice-x');
        expect(call.arguments.keys.toSet(), {'entryId', 'requestId'});
        opens++;
        return {'sessionId': 'one', 'generation': 1, 'reused': false};
      });
      addTearDown(() => messenger.setMockMethodCallHandler(host, null));
      await show(t);
      await tap(t, '选择二维码图片');
      expect(opens, 1);
      expect(calls.last['action'], 'stop');
      expect(find.text('扫一扫'), findsNothing);
    },
  );

  testWidgets(
    'Opening does not access camera. Album failure is redacted and retry closes scanner.',
    (t) async {
      await show(t);
      outcome = 'wrong_origin';
      await tap(t, '从相册选择');
      expect(find.textContaining('其他工作台'), findsOneWidget);
      expect(find.textContaining('sensitive detail'), findsNothing);
      outcome = 'opened';
      await tap(t, '从相册选择');
      expect(find.text('扫一扫'), findsNothing);
      expect(calls.map((args) => args['action']), ['album', 'album', 'stop']);
    },
  );

  testWidgets(
    'Preview requires a scoped login. Cancelling cannot resume an old scan.',
    (t) async {
      await show(t);
      outcome = 'login';
      await tap(t, '从相册选择');
      expect(find.text('登录 PHub'), findsOneWidget);
      await tap(t, '使用 Google 登录');
      expect(calls.last, {
        'page': 'login',
        'action': 'google',
        'scope': 'owner',
        'resumeScan': true,
      });
      await t.pageBack();
      await t.pumpAndSettle();
      expect(calls.last['action'], 'stop');
      expect(find.text('扫一扫'), findsOneWidget);
      await t.pageBack();
      await t.pumpAndSettle();
      expect(find.text('打开'), findsOneWidget);
    },
  );
}
