import 'dart:io';
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/pages/android_roles.dart';
import 'package:phub_desktop/host/services/host_state.dart';

void main() {
  testWidgets(
    'inbox and chat share portraits through refresh but never across accounts',
    (tester) async {
      const channel = MethodChannel('phub/business/v1');
      final messenger = tester.binding.defaultBinaryMessenger;
      var owner = 'one';
      final reads = <String>[];
      messenger.setMockMethodCallHandler(channel, (call) async {
        switch (call.method) {
          case 'state':
            return {
              'scope': owner,
              'name': 'Guest',
              'model': 'local',
              'engine': 'local',
              'roles': [
                {'id': 'r', 'name': 'R'},
              ],
              'capabilities': ['flutterPages', 'rolePortrait'],
            };
          case 'history':
            return [];
          case 'hostRoles':
            final args = call.arguments as Map;
            reads.add('${args['scope']}:${args['page']}');
            return {
              'photo': await File('test/fixtures/icon.png').readAsBytes(),
            };
          default:
            return null;
        }
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      final container = ProviderContainer();
      addTearDown(container.dispose);
      final b = container.read(businessProvider);
      await tester.pump();
      Widget portrait(double size) => AndroidRolePortrait(
        roleId: 'r',
        size: size,
        fallback: const Text('empty'),
      );
      await tester.pumpWidget(
        UncontrolledProviderScope(
          container: container,
          child: MaterialApp(home: Row(children: [portrait(40), portrait(32)])),
        ),
      );
      await tester.pumpAndSettle();
      expect(reads, ['one:roles']);
      await b.refresh();
      await tester.pumpAndSettle();
      expect(reads, ['one:roles']);
      owner = 'two';
      await b.refresh();
      await tester.pumpAndSettle();
      expect(reads, ['one:roles', 'two:roles']);
    },
  );
}
