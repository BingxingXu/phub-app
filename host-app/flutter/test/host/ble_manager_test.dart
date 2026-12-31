import 'dart:async';

import 'package:permission_handler/permission_handler.dart';
import 'package:phub_desktop/host/services/host_permissions.dart';
import 'package:bluetooth_low_energy/bluetooth_low_energy.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/ble_manager.dart';
import 'package:phub_desktop/host/services/device_profile.dart';

class _Peripheral extends Fake implements Peripheral {
  @override
  final uuid = UUID.fromAddress('AA:BB:CC:DD:EE:FF');
}

class _Radio extends Fake implements CentralManager {
  final events = StreamController<DiscoveredEventArgs>.broadcast(sync: true);
  final peer = _Peripheral();
  final calls = <String>[];
  bool allowed = true;
  @override
  BluetoothLowEnergyState get state => BluetoothLowEnergyState.poweredOn;
  @override
  Stream<BluetoothLowEnergyStateChangedEventArgs> get stateChanged =>
      const Stream.empty();
  @override
  Stream<DiscoveredEventArgs> get discovered => events.stream;
  @override
  Stream<PeripheralConnectionStateChangedEventArgs>
  get connectionStateChanged => const Stream.empty();
  @override
  Future<void> startDiscovery({List<UUID>? serviceUUIDs}) async {
    calls.add('scan');
  }

  @override
  Future<void> stopDiscovery() async {
    calls.add('stop');
  }

  @override
  Future<void> connect(Peripheral peripheral) async {
    calls.add('connect');
  }

  @override
  Future<void> disconnect(Peripheral peripheral) async {
    calls.add('disconnect');
  }

  @override
  Future<List<GATTService>> discoverGATT(Peripheral peripheral) async {
    calls.add('discover');
    return [];
  }

  void emit(String name, int signal) =>
      events.add(DiscoveredEventArgs(peer, signal, Advertisement(name: name)));
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  late _Radio radio;
  late BleManager manager;
  final actions = <String>[];
  Map? record;
  String? cached;
  bool multipleInstances = false;
  Future<Map> store(Map<String, Object?> args) async {
    actions.add(args['action'] as String);
    if (args['action'] == 'bind') expect(args['ticket'], 'native-ticket');
    if (args['action'] == 'probe') {
      return {
        'ticket': 'native-ticket',
        'verified': true,
        'model': 'V1',
        'services': [
          {
            'uuid': 'FF01',
            'characteristics': [
              {'uuid': 'aa', 'properties': 4},
              {'uuid': 'bb', 'properties': 32},
            ],
          },
        ],
        'profiles': [
          for (final (id, model, write, notify) in [
            ('matched', 'V1', 'AA', 'bb'),
            ('wrong-model', 'V2', 'AA', 'bb'),
            ('missing-write', 'V1', 'cc', 'bb'),
            ('wrong-mask', 'V1', 'bb', 'aa'),
          ])
            {
              'id': id,
              'model': model,
              'serviceUuid': 'ff01',
              'writeUuid': write,
              'notifyUuid': notify,
              'title': 'Device',
              'version': '1.0.0',
            },
        ],
      };
    }
    return {
      if (cached != null) 'names': {'AA:BB:CC:DD:EE:FF': cached},
      if (args['checkInstances'] == true)
        'multipleInstances': multipleInstances,
      'items': [?record],
    };
  }

  setUp(() {
    actions.clear();
    record = null;
    cached = null;
    radio = _Radio();
    manager = BleManager(
      store,
      android: true,
      central: radio,
      permission: () async {
        if (!radio.allowed) throw PlatformException(code: 'permission_denied');
      },
    );
  });
  tearDown(() async {
    manager.dispose();
    await radio.events.close();
  });
  test(
    'bookmarks use the shared name policy and hide radio addresses',
    () async {
      record = {
        'id': 'bookmark',
        'title': 'A\n\u202eB',
        'radio': 'AA:BB:CC:DD:EE:FF',
      };
      final item = ((await manager.snapshot())['items'] as List).single;
      expect(item['title'], 'AB');
      expect(item.containsKey('radio'), false);
      expect(item['remembered'], true);
    },
  );

  test('late radio records cannot repopulate a closed owner', () async {
    manager.dispose();
    final pending = Completer<Map>();
    manager = BleManager((_) => pending.future, android: false, central: radio);
    final read = manager.snapshot();
    manager.dispose();
    pending.complete({'items': []});
    await expectLater(read, throwsA(isA<PlatformException>()));
  });

  test(
    'Android binding uses the latest probe and one matched service only',
    () async {
      final job = await manager.call({'action': 'probe', 'id': 'a'});
      expect(job['probing'], true);
      await Future<void>.delayed(Duration.zero);
      final snapshot = await manager.call({
        'action': 'probeStatus',
        'id': 'a',
        'probe': job['probe'],
      });
      expect(snapshot['ticket'], isNot('native-ticket'));
      expect((snapshot['matches'] as List).map((row) => row['id']), [
        'matched',
      ]);
      expect(snapshot.containsKey('profiles'), isFalse);
      final bind = {
        'action': 'bind',
        'id': 'a',
        'ticket': snapshot['ticket'],
        'binding': 'matched',
      };
      for (final extra in [
        {'binding': 'foreign'},
        {'id': 'b'},
      ]) {
        await expectLater(
          manager.call({...bind, ...extra}),
          throwsA(isA<PlatformException>()),
        );
      }
      await manager.call(bind);
      await expectLater(manager.call(bind), throwsA(isA<PlatformException>()));
      expect(actions.where((a) => a == 'bind'), hasLength(1));
    },
  );
  test(
    'candidate order is stable and ambiguous installation handles cannot bind',
    () async {
      final snapshot = await store({'action': 'probe'});
      final base = (snapshot['profiles'] as List).first as Map;
      snapshot['profiles'] = [
        for (final (id, version) in [
          ('x', '1.0.0'),
          ('new', '1.10.0'),
          ('old', '1.2.0'),
          ('x', '1.0.1'),
        ])
          {...base, 'id': id, 'version': version},
      ];
      expect(matchingDevices(snapshot).map((row) => row['id']), ['new', 'old']);
    },
  );
  test(
    'a stale cancellation cannot discard a newer probe, but unbind revokes it',
    () async {
      final old = await manager.call({'action': 'probe', 'id': 'a'});
      final next = await manager.call({'action': 'probe', 'id': 'a'});
      await Future<void>.delayed(Duration.zero);
      await manager.call({
        'action': 'cancelProbe',
        'id': 'a',
        'probe': old['probe'],
      });
      expect(actions, isNot(contains('cancelProbe')));
      final check = {
        'action': 'probeStatus',
        'id': 'a',
        'probe': next['probe'],
      };
      expect((await manager.call(check))['ticket'], isNotNull);
      await manager.call({'action': 'unbind', 'id': 'a'});
      await expectLater(manager.call(check), throwsA(isA<PlatformException>()));
    },
  );
  test('Android permission groups change with API 31', () {
    expect(HostPermissions.androidBluetooth(30), [
      Permission.locationWhenInUse,
    ]);
    expect(HostPermissions.androidBluetooth(31), [
      Permission.bluetoothScan,
      Permission.bluetoothConnect,
    ]);
  });
  test(
    'anonymous peer uses short identity then cache then real advertisement',
    () async {
      await manager.call({'action': 'scan'});
      radio.emit('', -70);
      Future<String> title() async =>
          (await manager.snapshot())['nearby'].single['title'];
      expect(await title(), 'BLE · DDEEFF');
      cached = 'Headphones';
      expect(await title(), 'Headphones');
      radio.emit('Sensor', -63);
      radio.emit('', -64);
      expect(await title(), 'Sensor');
    },
  );
  test('multiple Mac instances warn only on an empty requested scan', () async {
    manager.dispose();
    manager = BleManager(
      store,
      android: false,
      central: radio,
      permission: () async {},
    );
    multipleInstances = true;
    expect((await manager.snapshot())['status'], isEmpty);
    await manager.call({'action': 'scan'});
    expect((await manager.snapshot())['status'], contains('多个 PHub'));
    radio.emit('Sensor', -42);
    expect((await manager.snapshot())['status'], isNot(contains('多个 PHub')));
    multipleInstances = false;
  });
  testWidgets('scan stops after 15 seconds and can be restarted', (
    tester,
  ) async {
    await manager.call({'action': 'scan'});
    await tester.pump(const Duration(seconds: 16));
    expect((await manager.snapshot())['scanning'], false);
    await manager.call({'action': 'scan'});
    await manager.call({'action': 'close'});
    expect(radio.calls, ['scan', 'stop', 'scan', 'stop']);
  });
  test('owner teardown rejects stale commands and stops discovery', () async {
    final old = manager;
    await old.call({'action': 'scan'});
    old.dispose();
    manager = BleManager(
      store,
      android: true,
      central: radio,
      permission: () async {
        if (!radio.allowed) throw PlatformException(code: 'permission_denied');
      },
    );
    radio.emit('Expired', -55);
    expect((await manager.snapshot())['nearby'], isEmpty);
    await expectLater(
      old.call({'action': 'list'}),
      throwsA(isA<PlatformException>()),
    );
    expect(radio.calls, ['scan', 'stop']);
  });

  test(
    'inventory reads are passive, permission denial never starts scan',
    () async {
      await manager.snapshot();
      expect(radio.calls, isEmpty);
      radio.allowed = false;
      await expectLater(
        manager.call({'action': 'scan'}),
        throwsA(
          isA<PlatformException>().having(
            (e) => e.code,
            'code',
            'permission_denied',
          ),
        ),
      );
      expect(radio.calls, isEmpty);
    },
  );
  test('duplicate advertisements update signal, keep the longer name and hide addresses', () async {
    await manager.call({'action': 'scan'});
    radio.emit('Test sensor', -60);
    radio.emit('Test', -46);
    final list = await manager.call({'action': 'stop'});
    radio.emit('Out of session', -36);
    expect(list['nearby'].single['title'], 'Test sensor');
    expect(list['nearby'].single['description'], '#DDEEFF · -46 dBm');
    expect(list.toString(), isNot(contains('AA:BB')));
    expect(radio.calls, ['scan', 'stop']);
  });
  test('manual Android links hold an exclusive native reservation', () async {
    record = {'radio': 'AA:BB:CC:DD:EE:FF', 'id': 'device', 'title': 'Saved'};
    await manager.call({'action': 'scan'});
    radio.emit('Nearby', -60);
    final snapshot = await manager.snapshot();
    expect(snapshot['nearby'], isEmpty);
    expect(snapshot['items'].single.containsKey('radio'), false);
    final result = await manager.call({'action': 'connect', 'id': 'device'});
    expect(result['items'].single['connected'], true);
    await manager.call({'action': 'disconnect', 'id': 'device'});
    expect(actions, containsAllInOrder(['reserve', 'release']));
    expect(radio.calls, ['scan', 'stop', 'connect', 'disconnect']);
  });
  test(
    'a portable probe disconnects and its confirmation is single-use',
    () async {
      manager.dispose();
      manager = BleManager(
        store,
        android: false,
        central: radio,
        permission: () async {
          if (!radio.allowed) {
            throw PlatformException(code: 'permission_denied');
          }
        },
      );
      await manager.call({'action': 'scan'});
      radio.emit('Test', -62);
      final id = (await manager.snapshot())['items'].single['id'];
      final job = await manager.call({'action': 'probe', 'id': id});
      await Future<void>.delayed(Duration.zero);
      final result = await manager.call({
        'action': 'probeStatus',
        'id': id,
        'probe': job['probe'],
      });
      expect(result['verified'], false);
      expect(radio.calls, [
        'scan',
        'stop',
        'connect',
        'discover',
        'disconnect',
      ]);
      final bind = {
        'action': 'bind',
        'id': id,
        'ticket': result['ticket'],
        'name': 'Saved',
      };
      await manager.call(bind);
      await expectLater(manager.call(bind), throwsA(isA<PlatformException>()));
      expect(actions.where((a) => a == 'radioSave'), hasLength(1));
    },
  );
}
