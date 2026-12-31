@DefaultAsset('package:phub_desktop/host/services/rig_image.dart')
library;

import 'dart:convert';
import 'dart:ffi';
import 'dart:isolate';

import 'package:ffi/ffi.dart';

@Native<Pointer<Utf8> Function(Pointer<Utf8>, Size)>(symbol: 'phub_chat_data')
external Pointer<Utf8> _data(Pointer<Utf8> input, int length);
@Native<Void Function(Pointer<Utf8>)>(symbol: 'phub_chat_free')
external void _free(Pointer<Utf8> output);

Object? _exchange(Map<String, Object?> input) => using((arena) {
  final bytes = jsonEncode(input).toNativeUtf8(allocator: arena);
  final out = _data(bytes, bytes.length);
  if (out == nullptr) throw const FormatException('Chat storage failed');
  try {
    return jsonDecode(out.toDartString());
  } finally {
    _free(out);
  }
});

Future<Object?> chatData(Map<String, Object?> input) =>
    Isolate.run(() => _exchange(input));

/// Match a slash command or verify a single receipt against the bundled
/// command descriptors. Both operations are pure and need no worker isolate.
Map? counterDecision(Map<String, Object?> input) =>
    _exchange({...input, 'op': 'counter'}) as Map?;

/// No file data or account credentials enter a service transition.
Map servicePlan(Map<String, Object?> input) {
  final reply = _exchange({...input, 'op': 'servicePlan'});
  if (reply is! Map || reply.containsKey('error')) {
    throw const FormatException('Invalid service transition');
  }
  return reply;
}

/// Only release metadata and authorization flags cross the boundary.
bool serviceReleaseAllowed(
  Map<String, Object?> input, {
  required bool installed,
}) =>
    (_exchange({
      ...input,
      'op': installed ? 'serviceSnapshot' : 'serviceRelease',
    }) as Map?)?['code'] ==
    'ok';

/// Receives only the dependency list and journal, never the media or credentials.
Map? videoCheckpoint(Map<String, Object?> input) =>
    _exchange({...input, 'op': 'videoCheckpoint'}) as Map?;

/// Pure, bounded validation on save. No database or IO on the UI isolate.
Map normalizeRoleEdit({
  required String name,
  required String prompt,
  required String scenario,
  required String greeting,
  required String original,
  required String originalScenario,
}) => _exchange({
  'op': 'roleEdit',
  'name': name,
  'prompt': prompt,
  'scenario': scenario,
  'greeting': greeting,
  'original': original,
  'originalScenario': originalScenario,
}) as Map;
