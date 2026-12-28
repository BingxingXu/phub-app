// Run explicitly with a reviewed local package and its build defines.
// The probe is synthetic and never touches a real radio or an account.
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/service_catalog.dart';

void main() {
  test(
    'read a legacy installation, match its model and reject stale data',
    () async {
      const dir = String.fromEnvironment('PHUB_TEST_DEVICE_PACKAGE');
      expect(dir, isNotEmpty);
      final bytes = File('$dir/manifest.json').readAsBytesSync();
      final manifest = jsonDecode(utf8.decode(bytes));
      final payload = <String, String>{
        for (final name in ['device-profile.json', 'api.json', 'service.js'])
          name: base64Encode(File('$dir/$name').readAsBytesSync()),
      };
      final gatt = jsonDecode(
        utf8.decode(base64Decode(payload['device-profile.json']!)),
      )['gatt'];
      final archive = [
        {
          'id': manifest['serviceId'],
          'version': manifest['version'],
          'installation': '1' * 64,
          'title': 'Device service',
          'manifestBytes': base64Encode(bytes),
          'manifest': manifest,
          'payload': payload,
        },
      ];
      final catalog = ServiceCatalog((args) async {
        expect(args['action'], 'read');
        return {
          'origin': 'https://example.test',
          'content': jsonEncode(archive),
        };
      });
      Future<Map> probe() => catalog.devices.handle(
        {'action': 'probeStatus', 'id': 'test'},
        (_) async => {
          'ticket': 'probe',
          'verified': false,
          'modelBytes': utf8.encode(gatt['deviceInformation']['expectedModel']),
          'services': [
            {
              'uuid': gatt['serviceUuid'],
              'characteristics': [
                {'uuid': gatt['writeUuid'], 'properties': 4},
                {'uuid': gatt['notifyUuid'], 'properties': 16},
                if (gatt['readUuid'] != null)
                  {'uuid': gatt['readUuid'], 'properties': 2},
              ],
            },
          ],
        },
      );
      expect((await probe())['verified'], true);
      payload['service.js'] = base64Encode(utf8.encode('changed'));
      expect((await probe())['verified'], false);
    },
  );
}
