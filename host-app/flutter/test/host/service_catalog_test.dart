import 'dart:convert';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/service_catalog.dart';

import 'package:phub_desktop/host/services/service_worker.dart';

void main() {
  test('service pages reject duplicates and cycles without discarding the last good page', () {
    final pages = ServicePages('', scoped: true);
    Map row(int index) => {
      'serviceId': '12345678-abcd-4321-b123-12345678900$index',
      'name': ' Item $index ',
      'visibility': 'public',
      'handle': 'scoped-$index',
    };
    Map data(int n, String next) => {
      'services': [row(n)],
      'nextCursor': next,
    };
    expect(pages.accept('', data(1, 'a'))['items'].single['title'], 'Item 1');
    expect(pages.cursor('more'), 'a');
    expect(
      () => pages.accept('a', {
        'services': [row(2), row(2)],
      }),
      throwsA(isA<PlatformException>()),
    );
    expect(pages.cursor('more'), 'a');
    expect(pages.accept('a', data(2, 'b'))['items'].last['id'], 'scoped-2');
    expect(pages.accept('b', data(3, 'a'))['more'], false);
    expect(() => pages.cursor('more'), throwsA(isA<PlatformException>()));
    pages.clear();
    expect(
      () => pages.accept('b', data(4, 'c')),
      throwsA(isA<PlatformException>()),
    );
  });

  test('Service messages enforce required, bounded and nested fields', () {
    const schema = {
      'type': 'object',
      'required': ['values'],
      'additionalProperties': false,
      'properties': {
        'values': {
          'type': 'array',
          'maxItems': 2,
          'items': {'type': 'integer', 'minimum': 0, 'maximum': 10},
        },
      },
    };
    expect(
      matchesServiceSchema(schema, {
        'values': [0, 10],
      }),
      isTrue,
    );
    for (final invalid in [
      {},
      {
        'values': [11],
      },
      {
        'values': [1.2],
      },
      {
        'values': [1, 2, 3],
      },
      {'values': [], 'extra': 1},
    ]) {
      expect(matchesServiceSchema(schema, invalid), isFalse);
    }
  });
  const id = '11111111-1111-4111-8111-111111111112';
  const release = '22222222-2222-4222-8222-222222222222';
  const origin = 'https://example.test';
  const root = '$origin/distribution/v1/services/$id/$release';
  const identity = {
    'serviceId': id,
    'releaseId': release,
    'buildId': '33333333-3333-4333-8333-333333333333',
    'version': '1.0.1',
    'apiVersion': 1,
  };
  final files = {
    'main.js': utf8.encode('void 0'),
    'api.json': utf8.encode(
      jsonEncode({
        'schemaVersion': 1,
        'methods': {
          'stop': {'access': 'stop'},
        },
        'events': {},
      }),
    ),
  };
  void profile({
    int value = 0,
    String write = release,
    Map<String, dynamic>? expectations,
  }) {
    files['profile.json'] = utf8.encode(
      jsonEncode({
        'schemaVersion': 1,
        'profileId': 'xor8-command-v1',
        'profileVersion': 1,
        'gatt': {
          'serviceUuid': id,
          'writeUuid': write,
          'notifyUuid': identity['buildId'],
          'writeType': 'with-response',
          'deviceInformation': {
            'serviceUuid': '0000180a-0000-1000-8000-00805f9b34fb',
            'modelNumberUuid': '00002a24-0000-1000-8000-00805f9b34fb',
            'expectedModel': 'Example model',
          },
        },
        'frame': {
          'header': 1,
          'channelControl': 2,
          'appSource': 3,
          'maxFrameBytes': 255,
          'bcc': 'xor8-over-all-preceding-bytes',
          'lengthIncludesHeaderAndBcc': true,
        },
        'allowlist': [
          {'cmd': 1, 'kind': 'read', 'name': 'getState', 'payloadLength': 0},
          {
            'cmd': 2,
            'kind': 'control',
            'name': 'output',
            'payloadLength': 1,
            'valueRange': {'min': 0, 'max': 1},
          },
        ],
        'stop': {
          'strategy': 'zero',
          'maxDurationMs': 5000,
          'onFailure': 'stop_unconfirmed',
          'frames': [
            {'cmd': 2, 'value': value, 'meaning': 'off'},
          ],
          'verify': {
            'cmd': 1,
            'expect': expectations ?? {'output': 0, 'motor_2': 0},
          },
        },
      }),
    );
  }

  late ServiceCatalog catalog;
  late String stored;
  late bool corrupt, external, device;
  late int downloads;
  setUp(() async {
    files.remove('profile.json');
    corrupt = external = device = false;
    downloads = 0;
    stored = '';
    catalog = ServiceCatalog(
      (args) async {
        final key = args['key'] as String;
        Map json(Object value) => {
          'content': utf8.encode(jsonEncode(value)),
          'origin': origin,
          'grant': 'bound',
        };
        switch (args['action']) {
          case 'read':
            return {'stamp': 'initial', 'content': stored, 'origin': origin};
          case 'save':
            expect(key, 'initial');
            stored = args['content'] as String;
            return {};
          case 'catalog':
            return json({
              'services': [
                {
                  'serviceId': id,
                  'name': 'Example',
                  'description': '服务介绍',
                  'visibility': 'public',
                },
              ],
            });
          case 'resolve':
            return json({...identity, 'manifestUrl': '$root/manifest'});
          case 'manifest':
          case 'session':
            if (args['action'] == 'manifest' && !device) return json({});
            if (device) expect(args['action'], 'manifest');
            return json({
              ...identity,
              'schemaVersion': 1,
              'artifactType': 'miniservice',
              'runtime': {
                'abi': 'phub-service-js-v1',
                'minHostServiceProtocol': 1,
                'minAndroidApi': 29,
              },
              'policy': {
                'revision': 1,
                'state': 'active',
                'admission': 'public',
              },
              if (device) ...{
                'deviceProfileFile': 'profile.json',
                'capabilities': {
                  'ble': {
                    'serviceUuids': [id],
                    'writeUuids': [release],
                    'notifyUuids': [identity['buildId']],
                    'readUuids': [],
                  },
                },
              },
              'entrypoint': 'main.js',
              'apiFile': 'api.json',
              'files': [
                for (final name in files.keys)
                  {
                    'path': name,
                    'url': external
                        ? 'https://other.test/$name'
                        : '$root/files/$name',
                    'bytes': files[name]!.length,
                    'sha256': sha256.convert(files[name]!).toString(),
                  },
              ],
            });
          case 'file':
            expect(args['grant'], 'bound');
            downloads++;
            return {
              'content': corrupt
                  ? utf8.encode('void 1')
                  : files[key.split('/').last]!,
            };
          default:
            throw StateError(key);
        }
      },
      dependency: ServiceDependency.parse({
        'schemaVersion': 1,
        'dependencies': [
          {
            'serviceId': id,
            'apiVersion': 1,
            'versionRange': '^1.0.0',
            'digest': '3a97f3e3dec339e2530662f04009e204c796605221c737dd55671f416083be08',
            'methods': ['getState', 'stop'],
            'events': ['stateChanged'],
          },
        ],
      }),
    );
    await catalog.call('catalog', null);
  });
  final rejected = throwsA(isA<PlatformException>());
  test(
    'Only the declared API and confirmed release may back the example page',
    () async {
      final prev = files['api.json']!;
      addTearDown(() {
        files['api.json'] = prev;
      });
      Future<void> install() async {
        final offer = await catalog.call('resolve', id);
        await catalog.call('install', offer['ticket']);
      }

      await install();
      await expectLater(catalog.call('example', release), rejected);
      files['api.json'] = await File(
        '../../shared/fixtures/android/example-service/api.json',
      ).readAsBytes();
      await install();
      final item = (await catalog.call('list', null))['items'].single;
      expect(item['exampleRelease'], release);
      await expectLater(catalog.call('example', id), rejected);
      final frame =
          (await catalog.call('example', release))['binding'] as Uint8List;
      final sep = frame.indexOf(10);
      final meta = jsonDecode(utf8.decode(frame.sublist(0, sep)));
      expect(meta['version'], identity['version']);
      expect(meta['api'], sha256.convert(files['api.json']!).toString());
      expect(frame.sublist(sep + 1), files['main.js']);
      final archive = jsonDecode(stored);
      archive.last['payload']['main.js'] = base64Encode([1]);
      stored = jsonEncode(archive);
      await expectLater(catalog.call('example', release), rejected);
    },
  );
  group('Device service associations', () {
    late ServiceCatalog host;
    late String model;
    late int write;
    late List<String> committed;
    const probe = {'action': 'probeStatus', 'id': 'item', 'probe': 'scan'};
    Future<Map> native(Map<String, Object?> args) async {
      if (args['action'] == 'bind') {
        committed.add(args['binding'] as String);
        return {};
      }
      return {
        'ticket': 'ticket',
        'verified': false,
        'modelBytes': utf8.encode(model),
        'services': [
          {
            'uuid': id,
            'characteristics': [
              {'uuid': release, 'properties': write},
              {'uuid': identity['buildId'], 'properties': 0x20},
            ],
          },
        ],
      };
    }

    Future<Map<String, Object?>> choose() async {
      final result = await host.devices.handle(probe, native);
      expect(result['verified'], true);
      return {
        'action': 'bind',
        'ticket': 'ticket',
        'id': 'item',
        'binding': (result['matches'] as List).single['id'],
      };
    }

    setUp(() async {
      model = 'Example model';
      write = 8;
      committed = [];
      device = true;
      profile();
      final ready = await catalog.call('resolve', id);
      await catalog.call('install', ready['ticket']);
      host = ServiceCatalog(
        catalog.transport,
        trustedProfile: sha256.convert(files['profile.json']!).toString(),
      );
      expect((await host.devices.handle(probe, native))['verified'], false);
      await host.call('enable', id);
    });
    test('disable persists and invalidates pending bindings', () async {
      final pending = await choose();
      await host.call('disable', id);
      expect(
        (await host.call('list', null))['items'].single['connected'],
        false,
      );
      await expectLater(host.devices.handle(pending, native), rejected);
      expect((await host.devices.handle(probe, native))['verified'], false);
      await host.call('enable', id);
      expect(
        (await host.call('list', null))['items'].single['connected'],
        true,
      );
      await choose();
      expect(committed, isEmpty);
    });
    test(
      'reviewed BLE profiles are scoped to a service and checked again on bind',
      () async {
        const other = '44444444-4444-4444-8444-444444444444';
        final hash = sha256.convert(files['profile.json']!).toString();
        final entries = jsonDecode(stored) as List;
        final copy = jsonDecode(jsonEncode(entries.single));
        copy['id'] = other;
        copy['title'] = 'Other';
        copy['manifest']['serviceId'] = other;
        for (final file in copy['manifest']['files']) {
          file['url'] = (file['url'] as String).replaceFirst(
            '/services/$id/',
            '/services/$other/',
          );
        }
        stored = jsonEncode([...entries, copy]);
        ServiceCatalog reviewed(String pins) => ServiceCatalog(
          catalog.transport,
          trustedProfile: hash,
          serviceProfiles: pins,
        );
        host = reviewed('$id:$hash');
        final single = await choose();
        stored = jsonEncode([copy]);
        await expectLater(host.devices.handle(single, native), rejected);
        expect(committed, isEmpty);
        stored = jsonEncode([...entries, copy]);
        host = reviewed('$id:$hash,$other:$hash');
        final result = await host.devices.handle(probe, native);
        final rows = (result['matches'] as List).cast<Map>();
        expect(
          rows.map((r) => r['title']),
          unorderedEquals(['Example', 'Other']),
        );
        expect(rows[0]['id'], isNot(rows[1]['id']));
        for (final bad in [
          '$id:$hash,',
          '$id:$hash,$id:$hash',
          'bad:$hash',
          '$id:short',
          '$id:${"0" * 64}',
        ]) {
          final result = await reviewed(bad).devices.handle(probe, native);
          expect(result['verified'], false, reason: bad);
        }
      },
    );
    const legacy = 'b38b5fd3-60be-485a-96bb-36ef5366ec21';
    ({Map row, String pin, List<int> bytes}) legacyFixture() {
      final row = (jsonDecode(stored) as List).single;
      row['id'] = legacy;
      final manifest = row['manifest'];
      manifest['serviceId'] = legacy;
      manifest['deviceProfileFile'] = 'device-profile.json';
      row['payload']['device-profile.json'] = row['payload'].remove(
        'profile.json',
      );
      for (final file in manifest['files']) {
        if (file['path'] == 'profile.json') {
          file['path'] = 'device-profile.json';
        }
        file['url'] =
            'https://apk.invalid/distribution/v1/services/$legacy/$release/files/${file["path"]}';
      }
      final bytes = utf8.encode(jsonEncode(manifest));
      final pin = sha256.convert(bytes).toString();
      row['manifestBytes'] = base64Encode(bytes);
      return (row: row, pin: pin, bytes: bytes);
    }

    test(
      'only a unique verified replacement hides a legacy pairing option',
      () async {
        final market = (jsonDecode(stored) as List).single;
        final (:row, :pin, bytes: _) = legacyFixture();
        row['title'] = 'Legacy';
        final hash = sha256.convert(files['profile.json']!).toString();
        host = ServiceCatalog(
          catalog.transport,
          retiredDeviceId: legacy,
          trustedDeviceManifest: pin,
          trustedProfile: '',
          serviceProfiles: '$legacy:$hash,$id:$hash',
        );
        Future<List> titles() async {
          final result = await host.devices.handle(probe, native);
          return [for (final item in result['matches']) item['title']];
        }

        stored = jsonEncode([row]);
        await host.devices.handle(await choose(), native);
        final oldBinding = {'installation': committed.single};
        stored = jsonEncode([row, market]);
        expect(await titles(), ['Example']);
        await host.devices.decorate([oldBinding]);
        expect(oldBinding['linkedService'], 'Legacy v1.0.1');
        final broken = jsonDecode(jsonEncode(market));
        broken['payload']['main.js'] = base64Encode([1]);
        stored = jsonEncode([broken, row]);
        expect(await titles(), ['Legacy']);
        final selection = await choose();
        stored = jsonEncode([market, row]);
        await expectLater(host.devices.handle(selection, native), rejected);
        expect(committed, hasLength(1));
        stored = jsonEncode([market, row, broken]);
        expect(await titles(), unorderedEquals(['Legacy', 'Example']));

        // Same GATT profile, distinct API bytes. Both remain selectable.
        final api = [...files['api.json']!, 32];
        market['payload']['api.json'] = base64Encode(api);
        final entry = (market['manifest']['files'] as List).singleWhere(
          (f) => f['path'] == 'api.json',
        );
        entry['bytes'] = api.length;
        entry['sha256'] = sha256.convert(api).toString();
        stored = jsonEncode([market, row]);
        expect(await titles(), unorderedEquals(['Legacy', 'Example']));
      },
    );
    test(
      'legacy records require both the original manifest and reviewed profile',
      () async {
        final digest = sha256.convert(files['profile.json']!).toString();
        final (:row, :pin, :bytes) = legacyFixture();
        stored = jsonEncode([row]);
        ServiceCatalog reviewed(String manifestPin, String hash) =>
            ServiceCatalog(
              catalog.transport,
              retiredDeviceId: legacy,
              trustedDeviceManifest: manifestPin,
              trustedProfile: '',
              serviceProfiles: '$legacy:$hash',
            );
        host = reviewed(pin, digest);
        final selection = await choose();
        for (final invalid in [
          reviewed('', digest),
          reviewed(digest, digest),
          reviewed(pin, pin),
        ]) {
          expect(
            (await invalid.devices.handle(probe, native))['verified'],
            false,
          );
        }
        row['manifestBytes'] = base64Encode([...bytes, 32]);
        stored = jsonEncode([row]);
        await expectLater(host.devices.handle(selection, native), rejected);
        expect(committed, isEmpty);
      },
    );
    test('requires a build pin, model and same-service properties', () async {
      expect(
        (await ServiceCatalog(
          catalog.transport,
          trustedProfile: '',
        ).devices.handle(probe, native))['verified'],
        false,
      );
      write = 2;
      expect((await host.devices.handle(probe, native))['verified'], false);
      write = 4;
      model = 'Other';
      expect((await host.devices.handle(probe, native))['verified'], false);
      expect(committed, isEmpty);
    });
    test(
      'confirmation consumes one scoped option and resolves the saved label',
      () async {
        final selection = await choose();
        await host.devices.handle(selection, native);
        expect(committed.single, isNot(selection['binding']));
        await expectLater(host.devices.handle(selection, native), rejected);
        final row = <String, dynamic>{'installation': committed.single};
        await host.devices.decorate([row]);
        expect(row['linkedService'], 'Example v1.0.1');
        final detail = await host.devices.handle(
          {'action': 'detail', 'id': 'item'},
          (args) async {
            expect(args['action'], 'list');
            return {
              'items': [
                <String, dynamic>{
                  'installation': committed.single,
                  'title': 'Radio',
                  'id': 'item',
                  'remembered': true,
                  'available': true,
                },
              ],
            };
          },
        );
        expect(detail['service'], 'Example');
        expect(detail['canProbe'], true);
        expect(detail['model'], 'Example model');
        await host.call('uninstall', id);
        final after = <String, dynamic>{'installation': committed.single};
        await host.devices.decorate([after]);
        expect(after.containsKey('linkedService'), false);
      },
    );
    test(
      'rejects switched tickets, changed installations and cancelled scopes',
      () async {
        final wrong = await choose();
        await expectLater(
          host.devices.handle({...wrong, 'ticket': 'other'}, native),
          rejected,
        );
        final stale = await choose();
        host.cancel();
        await expectLater(host.devices.handle(stale, native), rejected);
        final changed = await choose();
        final rows = jsonDecode(stored);
        rows[0]['payload']['main.js'] = 'eA==';
        stored = jsonEncode(rows);
        await expectLater(host.devices.handle(changed, native), rejected);
        expect(committed, isEmpty);
      },
    );
  });
  test(
    'review does not download, one confirmation saves one verified package',
    () async {
      final ready = await catalog.call('resolve', id);
      expect(downloads, 0);
      expect(ready['storageOnly'], !serviceRuntimeAvailable);
      await catalog.call('install', ready['ticket']);
      expect(downloads, 2);
      final items = (await catalog.call('list', null))['items'] as List;
      expect(items, hasLength(1));
      expect(items.single['description'], '服务介绍');
      expect(items.single['tools'], isNotEmpty);
      await expectLater(
        catalog.call('bundled', null),
        throwsA(isA<PlatformException>()),
      );
      await expectLater(catalog.call('install', ready['ticket']), rejected);
      expect((await catalog.call('uninstall', id))['items'], isEmpty);
      expect(stored, '[]');
    },
  );
  test('opening an installed package checks device policy again', () async {
    final ready = await catalog.call('resolve', id);
    await catalog.call('install', ready['ticket']);
    device = true;
    await expectLater(
      catalog.call('open', id),
      throwsA(
        isA<PlatformException>().having(
          (e) => e.code,
          'code',
          'device_service_unsupported',
        ),
      ),
    );
    expect(downloads, 2);
  });

  test(
    'device service discloses capabilities before install and stays isolated',
    () async {
      device = true;
      profile();
      final ready = await catalog.call('resolve', id);
      expect(ready['device'], true);
      expect(ready['writes'], [release]);
      expect(ready['storageOnly'], true);
      expect(downloads, 0);
      await catalog.call('install', ready['ticket']);
      expect(downloads, 3);
      final row = ((await catalog.call('list', null))['items'] as List).single;
      expect(row['storageOnly'], true);
      await expectLater(catalog.call('open', id), rejected);
    },
  );
  test(
    'mismatched characteristics and nonzero control stops fail installation',
    () async {
      device = true;
      for (final fields in <Map<String, dynamic>>[
        {},
        {'stopped': 0},
        {'output': '0'},
        {'gear': 0, 'heat': 0, 'extra': 1},
      ]) {
        profile(expectations: fields);
        final ticket = await catalog.call('resolve', id);
        await expectLater(catalog.call('install', ticket['ticket']), rejected);
        expect(stored, isEmpty);
      }
      profile(write: id);
      var ready = await catalog.call('resolve', id);
      await expectLater(catalog.call('install', ready['ticket']), rejected);
      expect(stored, isEmpty);
      profile(value: 1);
      ready = await catalog.call('resolve', id);
      await expectLater(catalog.call('install', ready['ticket']), rejected);
      expect(stored, isEmpty);
    },
  );
  test(
    'foreign paths and missing device profiles cannot produce tickets',
    () async {
      external = true;
      await expectLater(catalog.call('resolve', id), rejected);
      external = false;
      device = true;
      await expectLater(catalog.call('resolve', id), rejected);
      expect(downloads, 0);
    },
  );
  test(
    'failed verification and cancellation never write the archive',
    () async {
      final first = await catalog.call('resolve', id);
      corrupt = true;
      await expectLater(catalog.call('install', first['ticket']), rejected);
      corrupt = false;
      await expectLater(catalog.call('install', first['ticket']), rejected);
      final next = await catalog.call('resolve', id);
      catalog.cancel();
      await expectLater(catalog.call('install', next['ticket']), rejected);
      expect(stored, isEmpty);
    },
  );
}
