import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/business.dart';

void main() {
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  test(
    'Android feature channels preserve the host-issued account scope',
    () async {
      const base = MethodChannel('phub/business/v1');
      final calls = <String>[];
      void mock(
        MethodChannel channel,
        Future<Object?> Function(MethodCall) handler,
      ) {
        messenger.setMockMethodCallHandler(channel, handler);
        addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      }

      mock(base, (call) async {
        if (call.method == 'stopVoice') return true;
        expect(call.method, 'state');
        return {
          'scope': 'guest-test',
          'name': '访客',
          'model': 'local',
          'engine': 'local',
          'roles': [],
          'capabilities': ['flutterPages', 'androidPlugins'],
        };
      });
      final b = Business();
      addTearDown(b.dispose);
      await b.refresh();
      for (final feature in ['network', 'media', 'agent', 'device']) {
        mock(MethodChannel('phub/$feature/v1'), (call) async {
          final data = call.arguments as Map;
          expect(data['scope'], 'guest-test');
          calls.add('$feature/${call.method}/${data["page"]}');
          return {'ok': true};
        });
      }
      for (final page in [
        'network',
        'voice',
        'videos',
        'model',
        'api',
        'lexicon',
      ]) {
        await b.androidCall('hostSettings', {'page': 'profile.$page'});
      }
      await b.androidCall('hostManagement', {'page': 'devices'});
      await b.androidCall('hostRoles', {'page': 'role.create'});
      await expectLater(
        b.androidCall('hostSettings', {
          'scope': 'other',
          'page': 'profile.api',
        }),
        throwsA(isA<PlatformException>()),
      );
      expect(calls, [
        'network/hostSettings/profile.network',
        'media/hostSettings/profile.voice',
        'media/hostSettings/profile.videos',
        'agent/hostSettings/profile.model',
        'agent/hostSettings/profile.api',
        'agent/hostSettings/profile.lexicon',
        'device/hostManagement/devices',
        'agent/hostRoles/role.create',
      ]);
    },
  );
}
