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
