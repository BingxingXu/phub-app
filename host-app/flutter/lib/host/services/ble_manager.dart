import 'dart:async';
import 'dart:io';

import 'device_profile.dart';
import 'host_permissions.dart';

import 'dart:math';

import 'package:bluetooth_low_energy/bluetooth_low_energy.dart' as ble;
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

typedef RadioCall = Future<Map> Function(Map<String, Object?> request);

String _token() {
  final random = Random.secure();
  return List.generate(
    16,
    (_) => random.nextInt(256).toRadixString(16).padLeft(2, '0'),
  ).join();
}

String _cleanName(String? value) {
  final name =
      value
          ?.replaceAll(
            RegExp(r'[\x00-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069]'),
            '',
          )
          .trim() ??
      '';
  return String.fromCharCodes(name.runes.take(60));
}

class _Peer {
  _Peer(this.device, this.name, this.rssi);
  final ble.Peripheral device;
  String name;
  int rssi;
  final handle = _token();
}

/// Account-owned BLE central. Keep OS identifiers inside the transport and
/// return only row handles to widgets. No radio access on inventory reads.
class BleManager with WidgetsBindingObserver {
  BleManager(
    this.native, {
    required this.android,
    ble.CentralManager? central,
    this._permission,
  }) : _provided = central;
  final Future<void> Function()? _permission;
  final RadioCall native;
  final bool android;
  final ble.CentralManager? _provided;
  ble.CentralManager? _radio;
  final _subscriptions = <StreamSubscription>[];
  final _seen = <String, _Peer>{};
  final _keys = <String, String>{};
  final _devices = <String, String>{};
  final _names = <String, String>{};
  final _connected = <String>{};
  final _pending = <String>{};
  final _reserved = <String, String>{};
  Timer? _timer;
  bool _requestedScan = false;
  bool _closed = false, _scanning = false;
  int _epoch = 0;
  String? _ticket, _candidate;
  Set<String> _bindings = {};
  final _ticketAge = Stopwatch();
  String? _proof;
  Map? _probe;
  String? _probeId;
  String? _failure;
  void _check(int epoch) {
    if (_closed || epoch != _epoch) throw PlatformException(code: 'cancelled');
  }

  Future<Map> _send(String action, [Map<String, Object?> extra = const {}]) =>
      native({'page': 'devices', 'action': action, ...extra});

  Future<void> _ready() async {
    if (_closed) throw PlatformException(code: 'cancelled');
    if (_permission != null) {
      await _permission();
    } else {
      await HostPermissions.bluetooth(
        () async => (await _send('radioPlatform'))['sdk'] as int,
      );
    }
    if (_closed) throw PlatformException(code: 'cancelled');
    if (_radio == null) {
      final radio = _radio = _provided ?? ble.CentralManager();
      WidgetsBinding.instance.addObserver(this);
      _subscriptions.add(
        radio.discovered.listen((event) {
          if (!_scanning || _closed) return;
          final key = event.peripheral.uuid.toString();
          String name = '';
          try {
            name = _cleanName(event.advertisement.name);
          } on UnsupportedError {
            /* Optional on Windows. */
          }

          final previous = _seen[key];
          if (previous == null) {
            if (_seen.length < 200) {
              _seen[key] = _Peer(event.peripheral, name, event.rssi);
            }
          } else {
            previous.rssi = event.rssi;
            if (name.length > previous.name.length) previous.name = name;
          }
        }),
      );
      _subscriptions.add(
        radio.connectionStateChanged.listen((event) {
          final key = event.peripheral.uuid.toString();
          if (event.state == ble.ConnectionState.disconnected) {
            _connected.remove(key);
            if (!_pending.contains(key)) unawaited(_release(key));
          }
        }),
      );
      _subscriptions.add(
        radio.stateChanged.listen((e) {
          if (e.state == ble.BluetoothLowEnergyState.poweredOff ||
              e.state == ble.BluetoothLowEnergyState.unauthorized) {
            _pause();
          }
        }),
      );
    }
    final radio = _radio!;
    if (radio.state == ble.BluetoothLowEnergyState.unknown) {
      await radio.stateChanged
          .firstWhere((e) => e.state != ble.BluetoothLowEnergyState.unknown)
          // On macOS the first central waits for the system permission dialog.
          // Start the separate 15-second discovery timer only after approval.
          .timeout(
            Platform.isMacOS
                ? const Duration(minutes: 2)
                : const Duration(seconds: 15),
          );
    }
    if (radio.state == ble.BluetoothLowEnergyState.unauthorized) {
      throw PlatformException(code: 'permission_denied');
    }
    if (radio.state != ble.BluetoothLowEnergyState.poweredOn) {
      throw PlatformException(code: 'bluetooth_off');
    }
  }

  Future<void> _stop() async {
    _timer?.cancel();
    if (!_scanning) return;
    _scanning = false;
    await _radio!.stopDiscovery();
  }

  Future<void> _scan() async {
    final epoch = _epoch;
    await _ready();
    await _stop();
    _check(epoch);
    _keys.clear();
    _seen.removeWhere(
      (k, _) => !_connected.contains(k) && !_pending.contains(k),
    );
    _requestedScan = true;
    _scanning = true;
    try {
      await _radio!.startDiscovery().timeout(const Duration(seconds: 8));
      if (_closed || !_scanning || epoch != _epoch) {
        await _radio!.stopDiscovery();
        return;
      }
      _timer = Timer(
        const Duration(seconds: 15),
        () => unawaited(_stop().catchError((_) {})),
      );
    } catch (_) {
      _scanning = false;
      rethrow;
    }
  }

  String _address(String uuid) {
    final node = uuid.split('-').last;
    if (android) {
      return RegExp('..')
          .allMatches(node)
          .map((m) => m[0]!)
          .join(':')
          .toUpperCase();
    }
    return int.parse(node, radix: 16).toString();
  }

  Future<Map<String, dynamic>> snapshot() async {
    final peers = _seen.keys.toList();
    final records = await _send('radioRecords', {
      'peers': peers,
      if (!android && _requestedScan && peers.isEmpty) 'checkInstances': true,
      if (android)
        'unnamed': [
          for (final key in peers)
            if (_seen[key]!.name.isEmpty) _address(key),
        ],
    });
    if (_closed) throw PlatformException(code: 'account_changed');
    final rows = (records['items'] as List).cast<Map>();
    final saved = {for (final r in rows) (android ? r['radio'] : r['id']): r};
    final list = <Map>[], nearby = <Map>[];
    final devices = <String, String>{}, names = <String, String>{};
    void add(String? uuid, Map? row) {
      final peer = _seen[uuid];
      final id = (row?['id'] ?? peer!.handle) as String;
      if (uuid != null) devices[id] = uuid;
      final connected = _connected.contains(uuid) || row?['connected'] == true;
      final pending = _pending.contains(uuid);
      // A saved Android device can be busy in the broker before this Flutter
      // session has discovered it. Live radio observations take precedence.
      final state = connected
          ? 'connected'
          : pending
          ? 'connecting'
          : switch (row?['connectionState']) {
              'connecting' => 'connecting',
              'disconnecting' => 'disconnecting',
              'failed' => 'failed',
              _ => 'disconnected',
            };
      final suffix = uuid?.split('-').last.substring(6).toUpperCase();
      final cached = android && uuid != null
          ? _cleanName(records['names']?[_address(uuid)] as String?)
          : '';
      final broadcast = peer?.name ?? '';
      final label = broadcast.isNotEmpty ? broadcast : cached;
      final title = _cleanName(row?['title'] as String?);
      final name = title.isNotEmpty && title != '蓝牙设备'
          ? title
          : label.isNotEmpty
          ? label
          : 'BLE · ${suffix ?? id.substring(0, min(6, id.length))}';
      names[id] = name;
      final item = <String, dynamic>{
        if (row != null) ...Map<String, dynamic>.from(row)..remove('radio'),
        'id': id,
        'title': name,
        'remembered': row != null,
        'available': peer != null,
        'reconnectable': row != null,
        'connected': connected,
        'pending': state == 'connecting' || state == 'disconnecting',
        'connectionState': state,
        'description': switch (state) {
          'connected' => '已连接',
          'connecting' => '正在连接',
          'disconnecting' => '正在断开',
          'failed' => '连接失败',
          _ =>
            peer == null
                ? '未连接'
                : label.isNotEmpty
                ? '#$suffix · ${peer.rssi} dBm'
                : '${peer.rssi} dBm',
        },
      };
      (android && row == null ? nearby : list).add(item);
    }

    for (final uuid in peers) {
      final key = records['keys']?[uuid] as String? ?? _address(uuid);
      _keys[uuid] = key;
      add(uuid, saved.remove(key));
    }
    for (final row in rows) {
      if (saved.containsKey(android ? row['radio'] : row['id'])) add(null, row);
    }
    _devices
      ..clear()
      ..addAll(devices);
    _names
      ..clear()
      ..addAll(names);
    return {
      'items': list,
      'nearby': nearby,
      'scanning': _scanning,
      'status': peers.isEmpty && records['multipleInstances'] == true
          ? '正在运行多个 PHub 实例。请退出其他实例后重新扫描。'
          : _scanning
          ? '正在搜索附近设备…'
          : '',
    };
  }

  Future<void> _release(String uuid) async {
    final address = _reserved.remove(uuid);
    if (address != null) {
      try {
        await _send('release', {'radio': address});
      } catch (_) {
        /* Native engine teardown also releases its reservations. */
      }
    }
  }

  Future<void> _disconnect(String uuid) async {
    final peer = _seen[uuid];
    if (peer == null) return;
    try {
      await _radio!.disconnect(peer.device).timeout(const Duration(seconds: 6));
    } finally {
      _connected.remove(uuid);
      await _release(uuid);
    }
  }

  Future<void> _connect(String id) async {
    final epoch = _epoch;
    if (!_names.containsKey(id)) throw PlatformException(code: 'unavailable');
    if (!_devices.containsKey(id)) {
      await _scan();
      while (_scanning && !_devices.containsKey(id)) {
        await Future<void>.delayed(const Duration(milliseconds: 400));
        _check(epoch);
        await snapshot();
      }
    } else {
      await _ready();
    }
    await _stop();
    _check(epoch);
    final uuid = _devices[id];
    if (uuid == null) throw PlatformException(code: 'unavailable');
    if (_connected.contains(uuid) || !_pending.add(uuid)) {
      throw PlatformException(code: 'busy');
    }
    final device = _seen[uuid]!.device;
    try {
      if (android) {
        final address = _address(uuid);
        await _send('reserve', {'radio': address});
        _reserved[uuid] = address;
      }
      _check(epoch);
      try {
        await _radio!.connect(device).timeout(const Duration(seconds: 15));
        _check(epoch);
        _connected.add(uuid);
      } catch (_) {
        await _disconnect(uuid);
        rethrow;
      }
    } catch (_) {
      await _release(uuid);
      rethrow;
    } finally {
      _pending.remove(uuid);
    }
  }

  Future<Map> _inspect(String id) async {
    final uuid = _devices[id];
    if (uuid == null || _connected.contains(uuid)) {
      throw PlatformException(code: 'busy');
    }
    await _connect(id);
    try {
      final device = _seen[uuid]!.device;
      final services = await _radio!
          .discoverGATT(device)
          .timeout(const Duration(seconds: 10));
      if (services.length > 64) throw PlatformException(code: 'probe_failed');
      final rows = <Map>[];
      var total = 0;
      List<int> model = [];
      for (final service in services) {
        total += service.characteristics.length;
        if (total > 512) throw PlatformException(code: 'probe_failed');
        final chars = <Map>[];
        for (final c in service.characteristics) {
          var mask = 0;
          for (final p in c.properties) {
            mask |= switch (p) {
              ble.GATTCharacteristicProperty.read => 2,
              ble.GATTCharacteristicProperty.writeWithoutResponse => 4,
              ble.GATTCharacteristicProperty.write => 8,
              ble.GATTCharacteristicProperty.notify => 16,
              ble.GATTCharacteristicProperty.indicate => 32,
            };
          }
          chars.add({'uuid': c.uuid.toString(), 'properties': mask});
          if (service.uuid.toString() ==
                  '0000180a-0000-1000-8000-00805f9b34fb' &&
              c.uuid.toString() == '00002a24-0000-1000-8000-00805f9b34fb' &&
              mask & 2 != 0 &&
              model.isEmpty) {
            final bytes = await _radio!
                .readCharacteristic(device, c)
                .timeout(const Duration(seconds: 5));
            if (bytes.length <= 128) model = bytes;
          }
        }
        rows.add({'uuid': service.uuid.toString(), 'characteristics': chars});
      }
      return {
        'name': _names[id],
        'modelBytes': model,
        'services': rows,
        'verified': false,
        'recognition': '已完成只读检测',
      };
    } finally {
      await _disconnect(uuid);
    }
  }

  Future<Map> _mutate(Map<String, Object?> args) async {
    final result = await native(args);
    if (_closed) throw PlatformException(code: 'account_changed');
    return {...result, ...await snapshot()};
  }

  void _clearProbe() {
    _ticketAge.stop();
    _probeId = _ticket = _proof = _candidate = _failure = null;
    _probe = null;
    _bindings = {};
  }

  Future<Map> call(Map<String, Object?> args) async {
    if (_closed) throw PlatformException(code: 'account_changed');
    final action = args['action'];
    final id = args['id'] as String? ?? '';
    final uuid = _devices[id];
    if (android && (action == 'probe' || action == 'bind')) await _ready();
    switch (action) {
      case 'scan':
        await _scan();
      case 'close':
        _requestedScan = false;
        _epoch++;
        _clearProbe();
        await _stop();
        return {};
      case 'stop':
        await _stop();
      case 'connect':
        await _connect(id);
      case 'disconnect':
        if (uuid != null &&
            (_connected.contains(uuid) || _pending.contains(uuid))) {
          await _disconnect(uuid);
        } else if (android) {
          return _mutate(args);
        }
      case 'unbind':
      case 'forget':
        _clearProbe();
        if (uuid != null && _connected.contains(uuid)) await _disconnect(uuid);
        if (android) return _mutate(args);
        await _send('radioForget', {'key': id});
      case 'probe':
        await _stop();
        _clearProbe();
        _candidate = id;
        final token = _probeId = _token();
        final inspection = android
            ? native({
                ...args,
                if (uuid != null && args['nearby'] == true) ...{
                  'radio': _address(uuid),
                  'label': _names[id],
                },
              })
            : _inspect(id);
        unawaited(
          inspection
              .then<void>((value) {
                if (token != _probeId || _closed) return;
                final snapshot = Map.of(value);
                if (android) {
                  final proof = snapshot.remove('ticket');
                  if (proof is! String || proof.isEmpty) {
                    throw PlatformException(code: 'probe_failed');
                  }
                  _proof = proof;
                  final options = matchingDevices(snapshot);
                  snapshot.remove('profiles');
                  snapshot['matches'] = options;
                  _bindings = options.map((m) => m['id'] as String).toSet();
                }
                _ticketAge
                  ..reset()
                  ..start();
                _ticket = _token();
                _probe = {...snapshot, 'ticket': _ticket};
              })
              .catchError((Object error) {
                if (token == _probeId) {
                  _failure = error is PlatformException
                      ? error.code
                      : 'probe_failed';
                }
              }),
        );
        return {'probe': token, 'probing': true};
      case 'probeStatus':
        if (_probeId == null || _probeId != args['probe'] || _candidate != id) {
          throw PlatformException(code: 'probe_expired');
        }
        if (_ticket != null &&
            !deviceTicketCurrent(_ticketAge.elapsedMilliseconds, true)) {
          throw PlatformException(code: 'probe_expired');
        }
        return _probe ??
            (_failure == null ? {'probing': true} : {'failure': _failure});
      case 'cancelProbe':
        if (_probeId != null && args['probe'] == _probeId && id == _candidate) {
          final pending = _probe == null;
          _clearProbe();
          if (android) return native(args);
          if (uuid != null && _connected.contains(uuid) && pending) {
            await _disconnect(uuid);
          }
        }
        return {};
      case 'remember':
      case 'bind':
        final proof = _proof;
        if ((!android && uuid == null) ||
            (action == 'bind' &&
                !deviceTicketCurrent(
                  _ticketAge.elapsedMilliseconds,
                  _ticket != null &&
                      args['ticket'] == _ticket &&
                      id == _candidate &&
                      (!android ||
                          proof != null &&
                              (args['binding'] == null ||
                                  _bindings.contains(args['binding']))),
                ))) {
          throw PlatformException(code: 'probe_expired');
        }
        _clearProbe();
        if (android) {
          return _mutate({...args, if (action == 'bind') 'ticket': proof});
        }
        await _send('radioSave', {
          'key': _keys[uuid],
          'peers': [uuid],
          'name': args['name'] ?? _names[id],
          if (action == 'bind') 'binding': ?args['binding'],
        });
      case 'detail':
        final data = await native(args);
        return {...data, if (_connected.contains(uuid)) 'connected': true};
      case 'list':
        break;
      default:
        return native(args);
    }
    return snapshot();
  }

  void _pause() {
    _epoch++;
    _clearProbe();
    unawaited(_stop().catchError((_) {}));
    for (final key in _connected.toList()) {
      unawaited(_disconnect(key).catchError((_) {}));
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.hidden ||
        state == AppLifecycleState.paused ||
        state == AppLifecycleState.detached) {
      _pause();
    }
  }

  void dispose() {
    _closed = true;
    _pause();
    WidgetsBinding.instance.removeObserver(this);
    for (final sub in _subscriptions) {
      unawaited(sub.cancel());
    }
  }
}
