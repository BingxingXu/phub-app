part of 'service_catalog.dart';

// Mirrors HostServiceDeviceProfileParser. A profile is installation metadata,
// never permission to connect to a peripheral or dispatch a write.
const _bleFields = ['serviceUuid', 'readUuid', 'writeUuid', 'notifyUuid'];

Map<String, List<String>> _capabilities(_Json m) {
  final caps = m['capabilities'] as _Json;
  _keys(caps, 'ble');
  final ble = caps['ble'] as _Json;
  _keys(ble, 'serviceUuids readUuids writeUuids notifyUuids');
  final result = <String, List<String>>{};
  for (final key in _bleFields) {
    final values = (ble['${key}s'] as List).cast<String>();
    _check(values.length <= 16);
    final ids = values.map((id) => id.toLowerCase()).toSet();
    _check(ids.every(_uuid.hasMatch));
    result[key] = ids.toList();
  }
  return result;
}

void _profile(Uint8List bytes, _Json manifest) {
  _check(bytes.isNotEmpty && bytes.length <= 65536);
  final profile = _json(bytes);
  _keys(
    profile,
    'schemaVersion profileId profileVersion device gatt frame allowlist forbidden responses stop stateFreshness',
  );
  _check(
    profile['schemaVersion'] == 1 &&
        profile['profileId'] == 'xor8-command-v1' &&
        (profile['profileVersion'] as int) > 0,
  );
  final caps = _capabilities(manifest);
  final gatt = profile['gatt'] as _Json;
  _keys(
    gatt,
    'serviceUuid writeUuid notifyUuid readUuid writeType uuidNote deviceInformation',
  );
  for (final field in _bleFields) {
    final declared = caps[field]!;
    if (field == 'readUuid' && !gatt.containsKey(field)) {
      _check(declared.isEmpty);
      continue;
    }
    final id = (gatt[field] as String).toLowerCase();
    _check(_uuid.hasMatch(id) && (declared.isEmpty || declared.contains(id)));
  }
  _check(
    const {'without-response', 'with-response'}.contains(gatt['writeType']),
  );
  bool byte(Object? n) => n is int && n >= 0 && n <= 255;
  bool label(Object? v) => v is String && v.isNotEmpty && v.length <= 120;
  final frame = profile['frame'] as _Json;
  _keys(
    frame,
    'header channelControl lengthIncludesHeaderAndBcc bcc appSource maxFrameBytes note',
  );
  _check(
    byte(frame['header']) &&
        byte(frame['channelControl']) &&
        byte(frame['appSource']) &&
        byte(frame['maxFrameBytes']) &&
        frame['maxFrameBytes'] > 0 &&
        frame['bcc'] == 'xor8-over-all-preceding-bytes' &&
        frame['lengthIncludesHeaderAndBcc'] == true,
  );

  final allow = (profile['allowlist'] as List).cast<_Json>();
  _check(allow.length <= 64);
  final commands = <int, _Json>{};
  for (final row in allow) {
    _keys(
      row,
      'cmd name kind payloadLength valueRange source allowed note payload',
    );
    final cmd = row['cmd'] as int;
    _check(
      byte(cmd) &&
          !commands.containsKey(cmd) &&
          byte(row['payloadLength']) &&
          RegExp(r'^[A-Za-z][A-Za-z0-9-]{0,63}$').hasMatch(row['name']) &&
          const {'read', 'control', 'stop'}.contains(row['kind']),
    );
    if (row['valueRange'] != null) {
      final range = row['valueRange'] as _Json;
      final min = range['min'] as int, max = range['max'] as int;
      _check(min >= 0 && min <= max && max <= 65535);
    }
    commands[cmd] = row;
  }

  final stop = profile['stop'] as _Json;
  _keys(stop, 'strategy frames verify maxDurationMs onFailure note');
  final duration = stop['maxDurationMs'] as int;
  final frames = (stop['frames'] as List).cast<_Json>();
  _check(
    label(stop['strategy']) &&
        frames.isNotEmpty &&
        frames.length <= 8 &&
        duration > 0 &&
        duration <= 5000 &&
        stop['onFailure'] == 'stop_unconfirmed',
  );
  for (final row in frames) {
    _keys(row, 'cmd value meaning');
    final command = commands[row['cmd']];
    _check(
      byte(row['cmd']) &&
          byte(row['value']) &&
          label(row['meaning']) &&
          command != null &&
          command['allowed'] != false &&
          (command['kind'] == 'stop' ||
              (command['kind'] == 'control' &&
                  row['value'] == 0 &&
                  command['valueRange']?['min'] == 0)),
    );
  }
  final verify = stop['verify'] as _Json;
  _keys(verify, 'cmd expect requiresValidHeartbeat');
  final expected = verify['expect'] as _Json;
  final fieldName = RegExp(r'^[A-Za-z][A-Za-z0-9_-]{0,63}$');
  final cmd = verify['cmd'];
  final responses = profile['responses'] as _Json? ?? const {};
  _check(
    byte(cmd) &&
        (commands[cmd]?['kind'] == 'read' ||
            responses.values.any((r) => r is Map && r['cmd'] == cmd)) &&
        (!verify.containsKey('requiresValidHeartbeat') ||
            verify['requiresValidHeartbeat'] is bool) &&
        expected.isNotEmpty &&
        expected.length <= 64 &&
        expected.entries.every(
          (e) =>
              fieldName.hasMatch(e.key) &&
              e.key != 'stopped' &&
              e.value is int &&
              e.value == 0,
        ),
  );
}
