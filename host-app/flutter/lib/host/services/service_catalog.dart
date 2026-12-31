import 'dart:convert';
import 'dart:typed_data' show BytesBuilder;
import 'dart:math';

import 'chat_ffi.dart' show serviceReleaseAllowed, servicePlan;
import 'device_profile.dart';
import 'service_worker.dart';
import 'distribution.dart';

import 'package:crypto/crypto.dart';
import 'package:flutter/services.dart';

part 'service_profile.dart';
part 'device_bindings.dart';
part 'bundled_device.dart';

typedef _Json = Map<String, dynamic>;
typedef ServiceTransport = Future<Map> Function(Map<String, Object?> args);

final _uuid = RegExp(
  r'^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$',
);

class ServiceDependency {
  final String id, digest;
  final int api, major;
  const ServiceDependency._(this.id, this.digest, this.api, this.major);

  static ServiceDependency? parse(Map? manifest) {
    if (manifest?['schemaVersion'] != 1) return null;
    final entries = manifest?['dependencies'];
    if (entries is! List || entries.length != 1 || entries.single is! Map) {
      return null;
    }
    final entry = entries.single as Map;
    final id = entry['serviceId'],
        digest = entry['digest'],
        api = entry['apiVersion'],
        range = entry['versionRange'];
    if (id is! String ||
        !_uuid.hasMatch(id) ||
        digest is! String ||
        !RegExp(r'^[a-f0-9]{64}$').hasMatch(digest) ||
        api is! int ||
        api != 1 ||
        range is! String ||
        !RegExp(r'^\^[1-9][0-9]{0,5}\.0\.0$').hasMatch(range)) {
      return null;
    }
    return ServiceDependency._(
      id,
      digest,
      api,
      int.parse(range.substring(1).split('.').first),
    );
  }

  bool matches(Map<String, dynamic> m) =>
      m['serviceId'] == id &&
      m['apiVersion'] == api &&
      m['version'] is String &&
      servicePlan({
            'action': 'select',
            'versions': [m['version']],
            'range': '^$major.0.0',
          })['index'] ==
          0 &&
      !m.containsKey('deviceProfileFile') &&
      (m['files'] as List).any(
        (f) => f['path'] == m['apiFile'] && f['sha256'] == digest,
      );
}

const avatarServiceId = '74e207ce-cac6-4e55-b582-c8648abc5cc9';

Set<String> get _reserved => {
  for (final row in ServicePresentation.all)
    if (row.fields['id'] case final String id) id,
  avatarServiceId,
};
const _admission = {'public', 'allowlist', 'owner-only'};
void _check(bool ok) {
  if (!ok) throw PlatformException(code: 'service_invalid');
}

void _keys(_Json row, String names) {
  final allowed = names.split(' ').toSet();
  _check(row.keys.every(allowed.contains));
}

Uint8List _bytes(Map result) {
  final content = result['content'];
  return content is Uint8List ? content : base64Decode(content as String);
}

_Json _json(Uint8List bytes) => jsonDecode(utf8.decode(bytes)) as _Json;
void _schema(_Json node, int depth) {
  _check(depth <= 8);
  _keys(
    node,
    'type properties required additionalProperties enum items minimum maximum minLength maxLength minItems maxItems',
  );
  _check(
    const {
      null,
      'object',
      'array',
      'number',
      'integer',
      'boolean',
      'null',
      'string',
    }.contains(node['type']),
  );
  _check(
    !node.containsKey('additionalProperties') ||
        node['additionalProperties'] == false,
  );
  for (final key in ['enum', 'required']) {
    _check(((node[key] as List?)?.length ?? 0) <= 64);
  }
  for (final child in (node['properties'] as Map? ?? {}).values) {
    _schema(child as _Json, depth + 1);
  }
  if (node['items'] != null) _schema(node['items'], depth + 1);
}

_Json _api(Uint8List bytes) {
  _check(bytes.length <= 65536);
  final api = _json(bytes);
  _keys(api, 'schemaVersion methods events');
  final methods = api['methods'] as _Json, events = api['events'] as _Json;
  _check(
    api['schemaVersion'] == 1 &&
        methods.isNotEmpty &&
        methods.length <= 64 &&
        events.length <= 64,
  );
  final name = RegExp(r'^[A-Za-z][A-Za-z0-9_]{0,63}$');
  var stop = false;
  for (final entry in methods.entries) {
    final method = entry.value as _Json;
    _keys(method, 'access input output timeoutMs');
    final timeout = method['timeoutMs'] as int? ?? 10000;
    _check(
      name.hasMatch(entry.key) &&
          timeout > 0 &&
          timeout <= 30000 &&
          const {'read', 'control', 'stop'}.contains(method['access']),
    );
    stop |= method['access'] == 'stop';
    for (final key in ['input', 'output']) {
      if (method[key] != null) _schema(method[key], 1);
    }
  }
  _check(stop);
  for (final entry in events.entries) {
    _check(name.hasMatch(entry.key));
    _keys(entry.value, 'payload');
    if (entry.value['payload'] != null) _schema(entry.value['payload'], 1);
  }
  return api;
}

// A damaged package must remain removable without presenting unverified tools.
_Json _installedTools(_Json row) {
  try {
    final m = row['manifest'] as _Json;
    final path = m['apiFile'];
    final file = (m['files'] as List).singleWhere((f) => f['path'] == path);
    final bytes = base64Decode(row['payload'][path]);
    _check(
      bytes.length == file['bytes'] &&
          sha256.convert(bytes).toString() == file['sha256'],
    );
    final api = _api(bytes);
    return {
      'tools': [
        for (final entry in (api['methods'] as _Json).entries)
          {'name': entry.key, 'access': entry.value['access']},
      ],
      'events': (api['events'] as _Json).keys.toList(),
    };
  } catch (_) {
    return {};
  }
}

void _policy(_Json policy) {
  _keys(policy, 'revision state admission validUntil');
  _check(
    (policy['revision'] as int) > 0 &&
        policy['state'] == 'active' &&
        _admission.contains(policy['admission']),
  );
  if (policy['validUntil'] != null) {
    final expiry = policy['validUntil'] as String;
    _check(
      RegExp(r'^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?Z$')
              .hasMatch(expiry) &&
          DateTime.parse(expiry).isAfter(DateTime.now()),
    );
  }
}

// Revalidate against the distribution service at installation and on each open.
void _validate(
  _Json m,
  _Json resolved,
  String root,
  String id,
  bool authenticated, {
  bool installed = false,
}) {
  _check(
    servicePlan({
          'action': 'manifest',
          'keys': m.keys.toList(),
          for (final key in [
            'schemaVersion',
            'artifactType',
            'version',
            'apiVersion',
            'runtime',
          ])
            key: m[key],
        })['code'] ==
        'ok',
  );
  final policy = m['policy'] as _Json;
  _policy(policy);
  _Json identity(_Json row) => {
    for (final key in [
      'serviceId',
      'releaseId',
      'buildId',
      'version',
      'apiVersion',
    ])
      key: row[key],
  };
  _check(
    resolved['version'] is String &&
        serviceReleaseAllowed({
          'expected': {
            ...identity(resolved),
            'admission': resolved['admission'] ?? 'public',
          },
          'actual': {...identity(m), 'admission': policy['admission']},
          'requested': id,
          'range': '^1.0.0',
          'verified': !installed && resolved['admission'] != null,
          'authenticated': authenticated,
          'state': policy['state'],
          'until': policy['validUntil'] == null
              ? null
              : DateTime.parse(policy['validUntil']).millisecondsSinceEpoch,
          'now': DateTime.now().millisecondsSinceEpoch,
        }, installed: installed),
  );
  final profile = m['deviceProfileFile'] as String?;
  if (profile == null) {
    _check(
      !m.containsKey('deviceProfileFile') && !m.containsKey('capabilities'),
    );
  } else {
    _check(profile.endsWith('.json') && profile != m['apiFile']);
    _capabilities(m);
  }
  final files = m['files'] as List;
  _check(files.isNotEmpty && files.length <= 16);
  final sizes = <String, int>{};
  var total = 0;
  final forbidden = RegExp(
    r'\.(apk|dex|so|jar|aar|class|wasm|dylib|dll|exe|zip|tar|gz|tgz|lynx\.bundle|jsbundle)$',
    caseSensitive: false,
  );
  for (final file in files.cast<_Json>()) {
    _keys(file, 'path url sha256 bytes');
    final path = file['path'] as String, size = file['bytes'] as int;
    _check(
      path.length <= 512 &&
          (profile != null || path != 'device-profile.json') &&
          !forbidden.hasMatch(path) &&
          path
              .split('/')
              .every(
                (p) =>
                    p != '.' &&
                    p != '..' &&
                    RegExp(r'^[A-Za-z0-9._-]+$').hasMatch(p),
              ) &&
          !sizes.containsKey(path) &&
          file['url'] == '$root/files/$path' &&
          RegExp(r'^[0-9a-f]{64}$').hasMatch(file['sha256']) &&
          size >= 0 &&
          size <= 2097152,
    );
    sizes[path] = size;
    total += size;
  }
  final entry = m['entrypoint'] as String, api = m['apiFile'] as String;
  _check(
    total <= 2097152 &&
        (profile == null ||
            ((sizes[profile] ?? 0) > 0 && sizes[profile]! <= 65536)) &&
        entry.endsWith('.js') &&
        api.endsWith('.json') &&
        (sizes[entry] ?? 0) > 0 &&
        (sizes[api] ?? 0) > 0 &&
        sizes[api]! <= 65536,
  );
}

/// A confirmation applies once, even if the transport fails after committing.
class ServiceApproval {
  String? _ticket;
  Stopwatch? _age;
  int generation = 0;

  void revoke() {
    generation++;
    _ticket = null;
    _age = null;
  }

  void offer(String ticket) {
    revoke();
    if (ticket.isEmpty) throw PlatformException(code: 'service_invalid');
    _ticket = ticket;
    _age = Stopwatch()..start();
  }

  bool consume(Object? ticket) {
    final valid =
        ticket is String && ticket == _ticket && _age!.elapsed.inSeconds < 120;
    revoke();
    return valid;
  }
}

/// A page is committed only after every row and the continuation are valid.
/// Android retains its opaque, account-bound install handles in the broker.
class ServicePages {
  ServicePages(this.retiredId, {this.scoped = false});
  final String retiredId;
  final bool scoped;
  final _items = <String, _Json>{};
  final _visited = <String>{};
  String? _next;

  void clear() {
    _items.clear();
    _visited.clear();
    _next = null;
  }

  String cursor(String action) {
    if (action == 'catalog') return '';
    _check(action == 'more' && _next != null);
    return _next!;
  }

  Map<String, dynamic> accept(String cursor, Map data) {
    _check(cursor.isEmpty || cursor == _next);
    _check(data['services'] is List);
    final rows = <String, _Json>{};
    for (final row in data['services'] as List) {
      if (row is! Map) throw PlatformException(code: 'service_invalid');
      final key = row['serviceId'];
      if (key == retiredId || _reserved.contains(key)) continue;
      final handle = scoped ? row['handle'] : key;
      final name = row['name'];
      if (key is! String ||
          !_uuid.hasMatch(key) ||
          handle is! String ||
          handle.isEmpty ||
          rows.containsKey(handle) ||
          name is! String ||
          name.trim().isEmpty ||
          name.trim().length > 120 ||
          !_admission.contains(row['visibility'])) {
        throw PlatformException(code: 'service_invalid');
      }
      rows[handle] = {
        'id': handle,
        'title': name.trim(),
        'publisher': row['publisher'] as String?,
        'description': row['description'] as String?,
      };
    }
    final next = data['nextCursor'] as String?;
    _check(next == null || (next.trim().isNotEmpty && next.length <= 512));
    if (cursor.isEmpty) clear();
    _visited.add(cursor);
    _items.addAll(rows);
    _next = _visited.contains(next) ? null : next;
    return {'items': _items.values.toList(), 'more': _next != null};
  }
}

// The archive is written atomically using the account-scoped storage stamp.
// A cancelled or failed replacement leaves the previous snapshot in place.
class _ServiceInstall {
  String phase = 'absent';

  String next(String action) =>
      servicePlan({'phase': phase, 'action': action})['phase'] as String;

  void advance(String action) => phase = next(action);
}

_Json _selectedService(List<_Json> rows) {
  final pinned = rows.lastIndexWhere((r) => r['selected'] == true);
  final selection = servicePlan({
    'action': 'select',
    'versions': rows.map((r) => r['version']).toList(),
    if (pinned >= 0) 'pinned': pinned,
  });
  return rows[selection['index'] as int];
}

class ServiceCatalog {
  ServiceCatalog(
    this.transport, {
    this.dependency,
    String trustedProfile = const String.fromEnvironment(
      'PHUB_BLE_PROFILE_SHA256',
    ),
    String serviceProfiles = const String.fromEnvironment(
      'PHUB_BLE_SERVICE_PROFILES',
    ),
    String retiredDeviceId = const String.fromEnvironment(
      "PHUB_RETIRED_DEVICE_ID",
    ),
    String trustedDeviceManifest = const String.fromEnvironment(
      'PHUB_DEVICE_MANIFEST_SHA256',
    ),
  }) : _profiles = _DeviceProfiles(
         serviceProfiles,
         trustedProfile,
         trustedDeviceManifest,
         retiredDeviceId,
       );
  final ServiceDependency? dependency;
  final _DeviceProfiles _profiles;
  late final devices = DeviceBindings._(this);
  final ServiceTransport transport;
  late final _pages = ServicePages(_profiles.retiredId);
  int _epoch = 0;
  bool _busy = false;
  ({
    String ticket,
    String grant,
    String key,
    _Json manifest,
    String title,
    String? description,
    String? publisher,
  })?
  _offer;

  final _approval = ServiceApproval();
  LocalServiceSession? _active;
  void cancel() {
    _approval.revoke();
    devices.clear();
    _active?.close();
    _active = null;
    _epoch++;
    _offer = null;
    _pages.clear();
  }

  Future<Map<String, dynamic>> call(String action, String? id) async {
    if (action == 'cancel') {
      cancel();
      return {};
    }
    if (_busy) throw PlatformException(code: 'busy');
    _busy = true;
    try {
      return await _execute(action, id);
    } on PlatformException {
      rethrow;
    } catch (_) {
      throw PlatformException(code: 'service_invalid');
    } finally {
      _busy = false;
    }
  }

  Future<_Json> _execute(String action, String? id) async {
    final epoch = _epoch;
    Future<Map> send(
      String op,
      String key, {
      String? grant,
      String? content,
    }) async {
      if (epoch != _epoch) throw PlatformException(code: 'cancelled');
      final result = await transport({
        'action': op,
        'key': key,
        'grant': ?grant,
        'content': ?content,
      });
      if (epoch != _epoch) throw PlatformException(code: 'cancelled');
      return result;
    }

    final offer = _offer;
    if (action != 'list') _offer = null;
    if (action == 'catalog' || action == 'more') {
      final cursor = _pages.cursor(action);
      final data = _json(_bytes(await send('catalog', cursor)));
      return _pages.accept(cursor, data);
    }
    final example = action == 'example';
    final opening = action == 'open' || example;
    final approvedRelease = example ? id : null;
    if (example) {
      _check(approvedRelease != null && _uuid.hasMatch(approvedRelease));
      id = dependency?.id;
    }
    if (action == 'resolve' || opening) {
      if (action == 'resolve') _check(_pages._items.containsKey(id));
      _check(
        id != null &&
            _uuid.hasMatch(id) &&
            id != _profiles.retiredId &&
            !_reserved.contains(id),
      );
      final response = await send('resolve', id!);
      final grant = response['grant'] as String;
      final resolved = _json(_bytes(response));
      final origin = response['origin'] as String;
      final key = '$id/${resolved["releaseId"]}';
      final root = '$origin/distribution/v1/services/$key';
      _check(
        origin.startsWith('https://') &&
            resolved['serviceId'] == id &&
            _uuid.hasMatch(resolved['releaseId']) &&
            _uuid.hasMatch(resolved['buildId']) &&
            resolved['manifestUrl'] == '$root/manifest',
      );
      Future<_Json> manifest(String op) async {
        final bytes = _bytes(await send(op, '$key/manifest', grant: grant));
        _check(bytes.length <= 65536);
        return _json(bytes);
      }

      final first = await manifest('manifest');
      final device = (first['deviceProfileFile'] ?? '') != '';
      if (device && opening) {
        throw PlatformException(code: 'device_service_unsupported');
      }
      final m = device ? first : await manifest('session');
      _check(device || !m.containsKey('deviceProfileFile'));
      _validate(m, resolved, root, id, grant.isNotEmpty);
      if (opening) {
        final raw = (await send('read', ''))['content'] as String;
        final row = _selectedService(
          (jsonDecode(raw) as List)
              .cast<_Json>()
              .where((e) => e['id'] == id)
              .toList(),
        );
        final installed = row['manifest'] as _Json;
        _check(!installed.containsKey('deviceProfileFile'));
        _validate(installed, resolved, root, id, grant.isNotEmpty);
        _check(
          row['version'] == m['version'] &&
              installed['policy']['revision'] <= m['policy']['revision'] &&
              installed['entrypoint'] == m['entrypoint'] &&
              installed['apiFile'] == m['apiFile'],
        );
        final pinned = {
          for (final file in installed['files']) file['path']: file['sha256'],
        };
        _check(pinned.length == m['files'].length);
        late Uint8List code;
        late _Json api;
        for (final file in (m['files'] as List).cast<_Json>()) {
          final path = file['path'];
          final bytes = base64Decode(row['payload'][path]);
          _check(
            pinned[path] == file['sha256'] &&
                bytes.length == file['bytes'] &&
                sha256.convert(bytes).toString() == file['sha256'],
          );
          if (path == m['apiFile']) {
            _api(bytes);
            api = _json(bytes);
          }
          if (path == m['entrypoint']) {
            utf8.decode(bytes);
            code = bytes;
          }
        }
        _policy(m['policy']);
        final until = m['policy']['validUntil'] as String?;
        if (example) {
          _check(
            dependency?.matches(m) == true && m['releaseId'] == approvedRelease,
          );
          final lease = DateTime.now().add(const Duration(minutes: 15));
          final expires = until == null ? lease : DateTime.parse(until);
          final header = utf8.encode(
            jsonEncode({
              'serviceId': id,
              'version': m['version'],
              'apiVersion': m['apiVersion'],
              'api': pinned[m['apiFile']],
              'sha256': pinned[m['entrypoint']],
              'expires': (expires.isBefore(lease) ? expires : lease)
                  .millisecondsSinceEpoch,
            }),
          );
          return {
            'binding':
                (BytesBuilder(copy: false)
                      ..add(header)
                      ..addByte(10)
                      ..add(code))
                    .takeBytes(),
          };
        }
        _check(serviceRuntimeAvailable);
        _active?.close();
        final session = LocalServiceSession(
          api,
          until == null ? null : DateTime.parse(until),
        );
        _active = session;
        await session.start(code, pinned[m['entrypoint']]);
        _check(epoch == _epoch && !session.closed);
        return {'session': session};
      }
      final row = _pages._items[id]!;
      final caps = device ? _capabilities(m) : null;
      final random = Random.secure();
      final ticket = base64UrlEncode(
        List.generate(24, (_) => random.nextInt(256)),
      );
      _approval.offer(ticket);
      _offer = (
        ticket: ticket,
        grant: grant,
        key: key,
        manifest: m,
        title: row['title'] as String,
        description: row['description'] as String?,
        publisher: row['publisher'] as String?,
      );
      return {
        'ticket': ticket,
        'serviceId': id,
        'title': row['title'],
        'publisher': row['publisher'],
        'version': m['version'],
        'apiVersion': 1,
        'device': device,
        'reads': caps?['readUuid'] ?? const <String>[],
        'writes': caps?['writeUuid'] ?? const <String>[],
        'notify': caps?['notifyUuid'] ?? const <String>[],
        'storageOnly': device || !serviceRuntimeAvailable,
      };
    }
    if (!const {
      'install',
      'list',
      'uninstall',
      'enable',
      'disable',
    }.contains(action)) {
      throw PlatformException(code: 'invalid');
    }
    final stored = await send('read', '');
    final raw = stored['content'] as String;
    final archive = raw.isEmpty
        ? <_Json>[]
        : (jsonDecode(raw) as List).cast<_Json>().toList();
    Future<void> save([String? grant]) async {
      final data = jsonEncode(archive);
      if (utf8.encode(data).length > 12 * 1024 * 1024) {
        throw PlatformException(code: 'storage_error');
      }
      _active?.close();
      await send('save', stored['stamp'], grant: grant, content: data);
      devices.clear();
    }

    if (action == 'install') {
      _check(_approval.consume(id) && offer != null && offer.ticket == id);
      final transaction = _ServiceInstall()..advance('download');
      try {
        final m = offer!.manifest;
        _policy(m['policy']);
        final staged = <String, Uint8List>{};
        final payload = <String, String>{};
        for (final file in (m['files'] as List).cast<_Json>()) {
          final path = file['path'] as String;
          final bytes = _bytes(
            await send('file', '${offer.key}/files/$path', grant: offer.grant),
          );
          staged[path] = bytes;
        }
        transaction.advance('verify');
        for (final file in (m['files'] as List).cast<_Json>()) {
          final path = file['path'] as String;
          final bytes = staged[path]!;
          _check(
            bytes.length == file['bytes'] &&
                sha256.convert(bytes).toString() == file['sha256'],
          );
          if (path == m['apiFile']) _api(bytes);
          if (path == m['deviceProfileFile']) _profile(bytes, m);
          if (path == m['entrypoint']) utf8.decode(bytes);
          payload[path] = base64Encode(bytes);
        }
        _policy(m['policy']);
        transaction.advance('authorize');
        for (final old in archive.where((row) => row['id'] == m['serviceId'])) {
          old.remove('selected');
          if (old.containsKey('enabled')) old['enabled'] = false;
        }
        archive.removeWhere(
          (r) => r['id'] == m['serviceId'] && r['version'] == m['version'],
        );
        archive.add({
          'id': m['serviceId'],
          'title': offer.title,
          'selected': true,
          'description': ?offer.description,
          'publisher': ?offer.publisher,
          if (m['deviceProfileFile'] != null) ...{
            'installation': _deviceToken(),
            'enabled': false,
          },
          'version': m['version'],
          'manifest': m,
          'payload': payload,
        });
        transaction.advance('swap');
        final committed = transaction.next('commit');
        await save(offer.grant);
        transaction.phase = committed;
        return {'version': m['version']};
      } catch (_) {
        transaction.advance('abort');
        rethrow;
      }
    }
    if (action == 'enable' || action == 'disable') {
      final versions = archive.where((r) => r['id'] == id).toList();
      _check(versions.isNotEmpty);
      final selected = _selectedService(versions);
      _check(selected['manifest']['deviceProfileFile'] != null);
      if (action == 'enable') {
        _check(
          _driver(selected, stored['origin'] as String, _profiles) != null,
        );
      }
      for (final row in versions) {
        row['enabled'] = action == 'enable' && identical(row, selected);
      }
      await save();
    }
    if (action == 'uninstall') {
      _check(id != null && archive.any((r) => r['id'] == id));
      archive.removeWhere((r) => r['id'] == id);
      await save();
    }
    final rows = <String, _Json>{};
    final groups = <String, List<_Json>>{};
    for (final row in archive) {
      (groups[row['id'] as String] ??= []).add(row);
    }
    for (final versions in groups.values) {
      final row = _selectedService(versions);
      final key = row['id'] as String;
      final device = row['manifest']['deviceProfileFile'] != null;
      final runnable = !device && serviceRuntimeAvailable;
      _Driver? driver;
      if (device && devices.enabled) {
        try {
          driver = _driver(row, stored['origin'] as String, _profiles);
        } catch (_) {
          /* Untrusted packages remain storage-only. */
        }
      }
      rows[key] = {
        'id': key,
        'title': row['title'],
        'version': row['version'],
        'apiVersion': 1,
        'connected': driver != null && row['enabled'] != false,
        if (driver != null) ...{
          'canEnable': true,
          'installation': driver.installation,
        },
        'device': device,
        'storageOnly': !runnable && driver == null,
        ..._installedTools(row),
        'publisher': ?row['publisher'],
        if (key == dependency?.id &&
            dependency?.matches(row['manifest']) == true)
          'exampleRelease': row['manifest']['releaseId'],
        'description':
            row['description'] ??
            (device
                ? (devices.enabled ? '蓝牙设备服务，需要检测匹配的设备。' : '蓝牙设备服务，此平台仅保存服务包。')
                : runnable
                ? '可在本机运行的服务。'
                : '此平台仅保存服务包。'),
      };
    }
    return {'items': rows.values.toList(), 'catalog': true};
  }
}
