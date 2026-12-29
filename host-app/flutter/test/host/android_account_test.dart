import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/pages/android_account.dart';
import 'package:phub_desktop/host/services/business.dart';

void main() {
  const channel = MethodChannel('phub/business/v1');
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  late Business business;
  late List<Map<String, dynamic>> calls;
  late Future<Map<String, dynamic>> Function(Map<String, dynamic> args) handler;
  late bool signed;
  late bool configured;
  late bool selectivePages;
  late bool cache;
  late String scope;

  setUp(() {
    calls = [];
    signed = false;
    configured = true;
    selectivePages = false;
    cache = false;
    scope = 'owner';
    handler = (args) async => {};
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'state') {
        return {
          'roles': [],
          'scope': scope,
          'signedIn': signed,
          'name': '小雨',
          'engine': 'local',
          'model': 'local',
          'capabilities': [
            if (selectivePages) 'accountPages' else 'flutterPages',
            'profile.account',
            if (!selectivePages) 'webMarket',
            if (cache) 'profileCache',
            if (!signed && configured) 'login',
            if (signed && configured) ...[
              'profile.profile',
              'profile.redeem',
              'profile.auth',
            ],
          ],
        };
      }
      if (call.method == 'stopVoice') return true;
      expect(call.method, 'hostAccount');
      final args = Map<String, dynamic>.from(call.arguments);
      expect(args['scope'], scope);
      calls.add(args);
      if (args['page'] == 'profile.account') {
        return {
          'signedIn': signed,
          'configured': configured,
          'email': 'a@example.org',
        };
      }
      return handler(args);
    });
    business = Business();
  });

  tearDown(() {
    messenger.setMockMethodCallHandler(channel, null);
    business.dispose();
  });

  Future<void> tap(WidgetTester t, String text) async {
    final label = find.text(text);
    await t.ensureVisible(label);
    await t.tap(label);
    await t.pumpAndSettle();
  }

  Future<void> show(WidgetTester t, String page) async {
    await business.refresh();
    await t.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (context) => Scaffold(
            body: TextButton(
              onPressed: () => openAndroidAccount(context, business, page),
              child: const Text('打开'),
            ),
          ),
        ),
      ),
    );
    await tap(t, '打开');
  }

  testWidgets('Market sign-in is managed separately from application grants', (
    t,
  ) async {
    signed = true;
    handler = (args) async => args['action'] == 'marketLogin'
        ? {'marketLogin': args['enabled']}
        : {'grants': [], 'marketLogin': true};
    await show(t, 'profile.auth');
    expect(find.text('内嵌应用市场'), findsOneWidget);
    expect(find.text('暂无已授权的应用。'), findsNothing);
    await t.tap(find.byType(Switch));
    await t.pumpAndSettle();
    expect(calls.last['action'], 'marketLogin');
    expect(calls.last['enabled'], false);
    expect(t.widget<Switch>(find.byType(Switch)).value, isFalse);
  });

  testWidgets(
    'Account settings can revoke one permission or all, scoped to one application',
    (t) async {
      signed = true;
      var granted = ['auth_base', 'auth_user'];
      handler = (args) async {
        expect(args['page'], 'profile.auth');
        if (args['action'] == 'revoke') {
          expect(args['appId'], 'this-app');
          expect(args['scope'], 'owner');
          if (args['permission'] == 'auth_base') {
            granted = [];
          } else {
            granted = ['auth_base'];
          }
        }
        return {
          'grants': [
            if (granted.isNotEmpty)
              {'name': '一号应用', 'appId': 'this-app', 'granted': granted},
            {
              'name': '二号应用',
              'appId': 'other-app',
              'granted': ['auth_base'],
            },
          ],
        };
      };
      await show(t, 'profile.account');
      await tap(t, '应用授权管理');
      expect(find.text('一号应用'), findsOneWidget);
      await tap(t, '头像和昵称');
      await tap(t, '取消');
      expect(calls.where((e) => e['action'] == 'revoke'), isEmpty);
      await tap(t, '头像和昵称');
      await tap(t, '撤销授权');
      expect(calls.last['permission'], 'auth_user');
      expect(find.text('头像和昵称'), findsNothing);
      await t.tap(find.text('撤销全部').first);
      await t.pumpAndSettle();
      await tap(t, '撤销授权');
      expect(calls.last['permission'], 'auth_base');
      expect(find.text('一号应用'), findsNothing);
      expect(find.text('二号应用'), findsOneWidget);
    },
  );

  testWidgets(
    'Selective email pages support signup and recovery without Google',
    (t) async {
      selectivePages = true;
      handler = (args) async => {'google': false};
      await show(t, 'login');
      expect(find.text('注册账号'), findsOneWidget);
      expect(find.text('忘记密码？'), findsOneWidget);
      expect(find.text('使用 Google 登录'), findsNothing);
      await t.enterText(find.byType(TextField).first, 'user@example.org');
      await t.enterText(find.byType(TextField).last, 'example');
      await tap(t, '登录');
      expect(calls.last['action'], 'password');
      expect(calls.last['scope'], scope);
    },
  );

  testWidgets(
    'Guest account without configuration stays in Flutter and hides signed-in controls',
    (t) async {
      configured = false;
      await show(t, 'profile.account');
      expect(find.text('账号管理'), findsOneWidget);
      expect(find.text('访客'), findsOneWidget);
      expect(find.text('登录'), findsNothing);
      expect(find.text('兑换码充值'), findsNothing);
      expect(calls.single['action'], 'read');
      await t.pageBack();
      await t.pumpAndSettle();
      expect(find.text('打开'), findsOneWidget);
    },
  );

  testWidgets('submitting detaches cleared password from accessibility', (t) async {
    final pending = Completer<Map<String, dynamic>>();
    handler = (args) async {
      if (args['action'] == 'read') return {};
      return pending.future;
    };
    await show(t, 'login');
    final fields = find.byType(TextField);
    await t.enterText(fields.first, 'test@example.org');
    await t.enterText(fields.last, 'test secret');
    await t.pumpAndSettle();
    final passwordLabel = find.semantics.byLabel('密码');
    expect(passwordLabel, findsOne);
    await t.tap(find.text('登录'));
    await t.pump();
    expect(calls.last['action'], 'password');
    expect(t.widget<TextField>(fields.last).controller!.text, isEmpty);
    final hidden = passwordLabel.evaluate().isEmpty;
    pending.completeError(PlatformException(code: 'auth_rejected'));
    await t.pumpAndSettle();
    expect(hidden, isTrue);
    expect(passwordLabel, findsOne);
    expect(
      t.widget<TextField>(fields.first).controller!.text,
      'test@example.org',
    );
  });

  testWidgets(
    'Login validates locally and clears the secret on failed password login',
    (t) async {
      handler = (args) async {
        if (args['action'] == 'read') return {'google': true};
        throw PlatformException(
          code: 'auth_rejected',
          message: 'private detail',
        );
      };
      await show(t, 'profile.account');
      await tap(t, '登录');
      expect(find.text('使用 Google 登录'), findsOneWidget);
      await tap(t, '登录');
      expect(find.text('请输入有效邮箱。'), findsOneWidget);
      expect(calls.length, 2);
      final fields = find.byType(TextField);
      await t.enterText(fields.first, '  test@example.org ');
      await t.enterText(fields.last, 'test secret');
      expect(t.widget<TextField>(fields.last).obscureText, isTrue);
      await tap(t, '登录');
      expect(calls.last['email'], 'test@example.org');
      expect(calls.last['action'], 'password');
      expect(t.widget<TextField>(fields.last).controller!.text, isEmpty);
      expect(find.textContaining('无法登录'), findsOneWidget);
      expect(find.textContaining('private detail'), findsNothing);
    },
  );

  testWidgets(
    'Signup and recovery use distinct requests and recovery sends no secret',
    (t) async {
      await show(t, 'login');
      await tap(t, '注册账号');
      final fields = find.byType(TextField);
      await t.enterText(fields.first, 'test@example.org');
      await t.enterText(fields.last, 'test secret');
      await tap(t, '注册');
      expect(calls.last['action'], 'signup');
      expect(calls.last['password'], 'test secret');
      await tap(t, '忘记密码？');
      expect(fields, findsOneWidget);
      await tap(t, '发送重置邮件');
      expect(calls.last, {
        'scope': 'owner',
        'page': 'login',
        'action': 'recover',
        'email': 'test@example.org',
      });
      expect(find.textContaining('查看重置邮件'), findsOneWidget);
    },
  );

  testWidgets(
    'Editing carries revision, conflict requires reloading, cancel logout is inert',
    (t) async {
      signed = true;
      var reads = 0;
      handler = (args) async {
        if (args['action'] == 'read') {
          return {
            'version': 'v${++reads}',
            'name': '小雨',
            'bio': '你好',
            'hasPhoto': true,
          };
        }
        throw PlatformException(code: 'profile_conflict');
      };
      await show(t, 'profile.account');
      await tap(t, '退出登录');
      await tap(t, '取消');
      await tap(t, '编辑资料');
      await t.enterText(find.byType(TextField).first, '新名');
      await tap(t, '移除照片');
      await tap(t, '保存资料');
      expect(calls.last, {
        'scope': 'owner',
        'page': 'profile.profile',
        'action': 'save',
        'name': '新名',
        'bio': '你好',
        'version': 'v1',
        'remove': true,
      });
      expect(find.textContaining('其他设备'), findsOneWidget);
      expect(
        t
            .widget<FilledButton>(find.widgetWithText(FilledButton, '保存资料'))
            .onPressed,
        isNull,
      );
      await tap(t, '重新加载');
      expect(reads, 2);
      expect(
        t.widget<TextField>(find.byType(TextField).first).controller!.text,
        '小雨',
      );
      expect(find.text('移除照片'), findsOneWidget);
    },
  );

  testWidgets(
    'Cached profile can be edited while refreshing without losing its revision',
    (t) async {
      signed = cache = true;
      final pending = Completer<Map<String, dynamic>>();
      handler = (args) async {
        if (args['action'] == 'cached') {
          return {'name': '缓存', 'bio': '', 'version': 'old'};
        }
        if (args['action'] == 'read') return pending.future;
        return args;
      };
      await show(t, 'profile.profile');
      expect(find.text('缓存'), findsOneWidget);
      await t.enterText(find.byType(TextField).first, '用户输入');
      pending.complete({'name': '网络', 'bio': '', 'version': 'new'});
      await t.pumpAndSettle();
      expect(find.text('用户输入'), findsOneWidget);
      await tap(t, '保存资料');
      expect(calls.last['version'], 'old');
    },
  );

  testWidgets('A corrupt snapshot does not prevent refreshing credits', (
    t,
  ) async {
    signed = cache = true;
    handler = (args) async {
      if (args['action'] == 'cached') throw PlatformException(code: 'invalid');
      return {'balance': '17'};
    };
    await show(t, 'profile.redeem');
    expect(find.text('积分余额  17'), findsOneWidget);
  });

  testWidgets(
    'Redemption keeps cached balance, rejects duplicate submissions, clears code only on success',
    (t) async {
      signed = true;
      final pending = Completer<Map<String, dynamic>>();
      handler = (args) async {
        if (args['action'] == 'read') return {'balance': '10', 'stale': true};
        if (args['code'] == 'expired') {
          throw PlatformException(code: 'invalid_code');
        }
        return pending.future;
      };
      await show(t, 'profile.redeem');
      expect(find.textContaining('上次保存'), findsOneWidget);
      final field = find.byType(TextField);
      await t.enterText(field, 'expired');
      await t.pump();
      await tap(t, '兑换');
      expect(find.textContaining('无效'), findsOneWidget);
      expect(t.widget<TextField>(field).controller!.text, 'expired');
      await t.enterText(field, '  valid  ');
      await t.pump();
      await t.tap(find.text('兑换'));
      await t.pump();
      await t.tap(find.text('兑换'));
      expect(calls.length, 3);
      expect(calls.last['code'], 'valid');
      pending.complete({'balance': '20', 'redeemed': true, 'stale': false});
      await t.pumpAndSettle();
      expect(t.widget<TextField>(field).controller!.text, isEmpty);
      expect(find.textContaining('20'), findsOneWidget);
      expect(find.textContaining('上次保存'), findsNothing);
    },
  );
}
