part of 'service_catalog.dart';

// Never treat the advertised name as a model or a verified identity.
String? probeModel(Object? bytes) {
  if (bytes is! List ||
      bytes.isEmpty ||
      bytes.length > 128 ||
      bytes.any((v) => v is! int || v < 0 || v > 255)) {
    return null;
  }
  try {
    final text = utf8
        .decode(bytes.cast<int>())
        .replaceAll(RegExp(r'^[\x00 ]+|[\x00 ]+$'), '');
    if (text.isEmpty ||
        RegExp(
          r'[\x00-\x1f\x7f-\x9f\u2028-\u202e\u2066-\u2069]',
        ).hasMatch(text)) {
      return null;
    }
    return text;
  } on FormatException {
    return null;
  }
}

String _deviceToken() {
  final random = Random.secure();
  return sha256
      .convert(List.generate(32, (_) => random.nextInt(256)))
      .toString();
}

typedef _Driver = ({
  String installation,
  String name,
  String version,
  _Json gatt,
  String model,
});

// A scoped build never falls back to the old profile-only rule for market
// services. A malformed registry disables association, including partial rows.
class _DeviceProfiles {
  final String manifestPin;
  final String retiredId;
  _DeviceProfiles(
    String input,
    String legacy,
    this.manifestPin,
    this.retiredId,
  ) {
    if (input.length > 65536) return;
    if (input.isNotEmpty) {
      final entries = input.split(',');
      final pins = <String>{};
      for (final entry in entries) {
        final fields = entry.split(':');
        if (fields.length != 2 ||
            !_uuid.hasMatch(fields.first) ||
            !_digest.hasMatch(fields.last) ||
            !pins.add(entry)) {
          return;
        }
      }
      _pins = pins;
    }
    if (_digest.hasMatch(legacy)) _legacy = legacy;
  }

  static final _digest = RegExp(r'^[a-f0-9]{64}$');
  Set<String> _pins = const {};
  String? _legacy;

  bool get enabled => _pins.isNotEmpty || _legacy != null;

  bool accepts(String id, String digest) =>
      _pins.contains('$id:$digest') ||
      ((_pins.isEmpty || id == retiredId) && digest == _legacy);
}

_Driver? _driver(_Json row, String origin, _DeviceProfiles profiles) {
  final manifest = row['manifest'] as _Json;
  final profile = manifest['deviceProfileFile'];
  if (profile == null) return null;
  final id = row['id'] as String;
  if (id == profiles.retiredId) {
    final pinned = _pinnedManifest(
      row['manifestBytes'],
      profiles.manifestPin,
      profiles.retiredId,
    );
    _check(jsonEncode(pinned) == jsonEncode(manifest));
    origin = 'https://apk.invalid';
  }
  final key = row['installation'] as String;
  final name = row['title'] as String;
  _check(
    _uuid.hasMatch(id) &&
        !_reserved.contains(id) &&
        name.isNotEmpty &&
        name.length <= 120 &&
        RegExp(r'^[a-f0-9]{64}$').hasMatch(key) &&
        _uuid.hasMatch(manifest['releaseId']) &&
        _uuid.hasMatch(manifest['buildId']),
  );
  _validate(manifest, {
    'serviceId': id,
    'version': row['version'],
    'apiVersion': 1,
    'releaseId': manifest['releaseId'],
    'buildId': manifest['buildId'],
    'admission': manifest['policy']['admission'],
  }, '$origin/distribution/v1/services/$id/${manifest["releaseId"]}');
  late _Json gatt;
  for (final file in (manifest['files'] as List).cast<_Json>()) {
    final path = file['path'];
    final bytes = base64Decode(row['payload'][path]);
    _check(
      bytes.length == file['bytes'] &&
          sha256.convert(bytes).toString() == file['sha256'],
    );
    if (path == manifest['apiFile']) _api(bytes);
    if (path == manifest['entrypoint']) utf8.decode(bytes);
    if (path == profile) {
      // The pin comes from the host build, never the package or peripheral.
      if (!profiles.accepts(id, file['sha256'])) return null;
      _profile(bytes, manifest);
      gatt = _json(bytes)['gatt'];
    }
  }
  final info = gatt['deviceInformation'] as _Json;
  final expected = info['expectedModel'] as String;
  _check(
    expected.isNotEmpty &&
        expected.length <= 128 &&
        (info['serviceUuid'] as String).toLowerCase() ==
            '0000180a-0000-1000-8000-00805f9b34fb' &&
        (info['modelNumberUuid'] as String).toLowerCase() ==
            '00002a24-0000-1000-8000-00805f9b34fb',
  );
  // Cover all immutable release metadata as well as the random install nonce.
  final digest = sha256
      .convert(utf8.encode(jsonEncode([key, id, name, manifest])))
      .toString();
  return (
    installation: digest,
    name: name,
    version: row['version'] as String,
    gatt: gatt,
    model: expected,
  );
}

bool _matches(_Driver driver, Map probe) {
  if (probeModel(probe['modelBytes']) != driver.model) return false;
  final gatt = driver.gatt;
  final services = (probe['services'] as List).cast<Map>();
  final service = services
      .where((s) => s['uuid'] == gatt['serviceUuid'].toLowerCase())
      .firstOrNull;
  if (service == null) return false;
  final chars = (service['characteristics'] as List).cast<Map>();
  bool supports(String field, int mask) {
    final id = (gatt[field] as String).toLowerCase();
    final item = chars.where((c) => c['uuid'] == id).firstOrNull;
    return item != null && (item['properties'] as int) & mask != 0;
  }

  return supports('writeUuid', 0x04 | 0x08) &&
      supports('notifyUuid', 0x10 | 0x20) &&
      (gatt['readUuid'] == null || supports('readUuid', 0x02));
}

// Only the trusted Flutter shell sees options. The native side retains the
// actual device identifier and consumes the expiring probe ticket on commit.
class DeviceBindings {
  DeviceBindings._(this._catalog);
  final ServiceCatalog _catalog;
  int _generation = 0;
  ({String ticket, String handle, Map<String, String> choices})? _pending;
  Map<String, _Driver>? _labels;
  bool get enabled => _catalog._profiles.enabled;

  void clear() {
    _generation++;
    _pending = null;
    _labels = null;
  }

  Future<List<_Driver>> _read() async {
    final generation = _generation;
    final raw = await _catalog.transport({'action': 'read', 'key': ''});
    if (generation != _generation) throw PlatformException(code: 'cancelled');
    final origin = raw['origin'] as String;
    _check(origin.startsWith('https://'));
    final content = raw['content'] as String;
    final drivers = <_Json, _Driver>{};
    final rows = content.isEmpty
        ? <_Json>[]
        : (jsonDecode(content) as List).reversed.whereType<_Json>().toList();
    for (final row in rows) {
      try {
        final driver = _driver(row, origin, _catalog._profiles);
        if (driver != null) drivers[row] = driver;
      } catch (_) {
        // One invalid or obsolete installation cannot identify a device.
      }
    }
    // Keep labels for existing bindings even when new probes prefer the market service.
    _labels = {for (final d in drivers.values) d.installation: d};
    final hidden = _supersededDevice(
      rows,
      drivers,
      _catalog._profiles.retiredId,
    );
    if (hidden != null) drivers.remove(hidden);
    drivers.removeWhere((row, _) => row['enabled'] == false);
    return drivers.values.toList();
  }

  Future<void> decorate(List<Map> rows) async {
    if (!enabled ||
        !rows.any(
          (row) => row['installation'] is String && row['installation'] != '',
        )) {
      return;
    }
    if (_labels == null) {
      try {
        await _read();
      } catch (_) {
        return;
      }
    }
    for (final row in rows) {
      final label = _labels?[row['installation']];
      if (label != null) {
        row['linkedService'] = '${label.name} v${label.version}';
      }
    }
  }

  Future<Map> handle(Map<String, Object?> args, ServiceTransport native) async {
    final action = args['action'];
    if (action == 'detail') {
      _pending = null;
      final generation = ++_generation;
      final snapshot = await native({'page': 'devices', 'action': 'list'});
      final rows = (snapshot['items'] as List? ?? const []).cast<Map>();
      final row = rows
          .where((r) => r['remembered'] == true && r['id'] == args['id'])
          .firstOrNull;
      if (row == null) throw PlatformException(code: 'unavailable');
      if (enabled &&
          row['installation'] is String &&
          row['installation'] != '') {
        _labels = null;
        await decorate([row]);
      }
      if (generation != _generation) throw PlatformException(code: 'cancelled');
      final driver = _labels?[row['installation']];
      return {
        'name': row['title'],
        'transport': 'BLE',
        'connected': row['connected'] == true,
        'pending': row['pending'] == true,
        'canProbe':
            row['available'] == true &&
            row['pending'] != true &&
            row['connected'] != true,
        if (driver != null) ...{
          'service': driver.name,
          'version': driver.version,
          'model': driver.model,
          'apiVersion': 1,
        },
      };
    }
    if (action == 'bind' && args.containsKey('binding')) {
      final pending = _pending;
      _pending = null;
      final expected = pending?.choices[args['binding']];
      if (pending == null ||
          expected == null ||
          pending.ticket != args['ticket'] ||
          pending.handle != args['id'] ||
          _catalog._busy) {
        throw PlatformException(code: 'probe_expired');
      }
      _catalog._busy = true;
      final generation = _generation;
      try {
        final installed = await _read();
        if (generation != _generation ||
            !installed.any((d) => d.installation == expected)) {
          throw PlatformException(code: 'probe_expired');
        }
        return await native({...args, 'binding': expected});
      } finally {
        _catalog._busy = false;
      }
    }
    if (action != 'list' && action != 'probeStatus') {
      _pending = null;
      _generation++;
    }
    final generation = _generation;
    final result = await native(args);
    if (!enabled || generation != _generation) return result;
    if (result['items'] is List) {
      await decorate((result['items'] as List).cast<Map>());
    }
    if (action != 'probeStatus' || result['ticket'] is! String) return result;
    _pending = null;
    final matches = <_Json>[];
    final choices = <String, String>{};
    try {
      for (final driver in await _read()) {
        if (!_matches(driver, result)) continue;
        final option = _deviceToken();
        choices[option] = driver.installation;
        matches.add({
          'id': option,
          'title': driver.name,
          'version': driver.version,
        });
      }
    } catch (_) {
      return result;
    }
    if (matches.isEmpty || generation != _generation) return result;
    _pending = (
      ticket: result['ticket'] as String,
      handle: args['id'] as String,
      choices: choices,
    );
    return {
      ...result,
      'verified': true,
      'recognition': '型号与服务配置匹配',
      'matches': matches,
    };
  }
}
