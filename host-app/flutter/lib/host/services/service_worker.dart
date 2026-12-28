import 'dart:async';
import 'dart:convert';
import 'dart:ffi';
import 'dart:io';
import 'dart:isolate';

import 'package:ffi/ffi.dart';
import 'package:flutter/foundation.dart';

typedef _Json = Map<String, dynamic>;
typedef _Bytes = Pointer<Uint8>;
typedef _Handle = Pointer<Void>;

class _Native {
  static _Native? probe() {
    try {
      return _Native(
        Platform.isWindows
            ? DynamicLibrary.executable()
            : DynamicLibrary.process(),
      );
    } catch (_) {
      return null;
    }
  }

  _Native(DynamicLibrary lib)
    : open = lib
          .lookupFunction<
            _Handle Function(_Bytes, Size, Pointer<Utf8>),
            _Handle Function(_Bytes, int, Pointer<Utf8>)
          >('phub_service_open'),
      step = lib
          .lookupFunction<
            Size Function(_Handle, _Bytes, Size, _Bytes, Size),
            int Function(_Handle, _Bytes, int, _Bytes, int)
          >('phub_service_step'),
      close = lib
          .lookupFunction<Void Function(_Handle), void Function(_Handle)>(
            'phub_service_close',
          );

  final _Handle Function(_Bytes, int, Pointer<Utf8>) open;
  final int Function(_Handle, _Bytes, int, _Bytes, int) step;
  final void Function(_Handle) close;
}

final serviceRuntimeAvailable = _Native.probe() != null;

// The guest and every response are untrusted, including event payloads.
bool matchesServiceSchema(Map? schema, Object? value, [int depth = 1]) {
  if (depth > 8) return false;
  final s = schema ?? const {};
  if (s['enum'] != null && !(s['enum'] as List).contains(value)) return false;
  if (!(switch (s['type']) {
    null => true,
    'null' => value == null,
    'boolean' => value is bool,
    'integer' =>
      value is num && value.isFinite && value.truncateToDouble() == value,
    'number' => value is num,
    'string' => value is String,
    'array' => value is List,
    'object' => value is Map,
    _ => false,
  })) {
    return false;
  }
  bool within(num n, String min, String max) =>
      n.isFinite &&
      (s[min] == null || n >= s[min]) &&
      (s[max] == null || n <= s[max]);
  if (value is num) return within(value, 'minimum', 'maximum');
  if (value is String) return within(value.length, 'minLength', 'maxLength');
  if (value is List) {
    return within(value.length, 'minItems', 'maxItems') &&
        value.every((v) => matchesServiceSchema(s['items'], v, depth + 1));
  }
  if (value is Map) {
    final fields = s['properties'] as Map? ?? const {};
    return (s['required'] as List? ?? const []).every(value.containsKey) &&
        value.keys.every(
          (key) =>
              key is String &&
              (s['additionalProperties'] != false || fields.containsKey(key)) &&
              matchesServiceSchema(fields[key], value[key], depth + 1),
        );
  }
  return value == null || value is bool;
}

// One isolate owns the handle. Never send pointers or account credentials
// across the port. On cancellation any outstanding native step finishes under
// its own fuel budget before the worker drops the store.
void _serve((SendPort, Uint8List, String) config) async {
  final (parent, code, digest) = config;
  final inbox = ReceivePort();
  final native = _Native.probe()!;
  final clock = Stopwatch()..start();
  final buffer = calloc<Uint8>(65536);
  final output = calloc<Uint8>(65536);
  _Handle handle = nullptr;
  _Json step(Map command) {
    final bytes = utf8.encode(
      jsonEncode({...command, 'now': clock.elapsedMilliseconds}),
    );
    if (bytes.length > 65536) throw const FormatException();
    buffer.asTypedList(bytes.length).setAll(0, bytes);
    final n = native.step(handle, buffer, bytes.length, output, 65536);
    if (n <= 0 || n > 65536) throw const FormatException();
    return jsonDecode(utf8.decode(output.asTypedList(n))) as _Json;
  }

  try {
    parent.send(inbox.sendPort);
    handle = using((arena) {
      final src = arena<Uint8>(code.length);
      src.asTypedList(code.length).setAll(0, code);
      return native.open(
        src,
        code.length,
        digest.toNativeUtf8(allocator: arena),
      );
    });
    if (handle == nullptr) return;
    await for (final command in inbox) {
      if (command == null) break;
      parent.send(step(command as Map));
    }
    step({'op': 'close'});
  } catch (_) {
    // Exit is the only error signal. Never relay guest exceptions.
  } finally {
    if (handle != nullptr) native.close(handle);
    calloc.free(buffer);
    calloc.free(output);
    inbox.close();
  }
}

class LocalServiceSession extends ChangeNotifier {
  LocalServiceSession(this._api, this._expiry);

  final _Json _api;
  final DateTime? _expiry;
  final _port = ReceivePort();
  final _clock = Stopwatch();
  final _ready = Completer<void>();
  final events = <String>[];
  SendPort? _worker;
  Timer? _poll, _timeout, _lease;
  bool _closed = false, _polling = false;
  int _request = 0, _sequence = 0;
  String? _method;
  bool get closed => _closed;
  bool get busy => _timeout != null || _polling;
  String? result;
  Map get methods => _api['methods'];
  bool get _expired => _expiry != null && !_expiry.isAfter(DateTime.now());

  Future<void> start(Uint8List code, String digest) async {
    _port.listen(_receive);
    _clock.start();
    _timeout = Timer(const Duration(seconds: 10), close);
    _lease = Timer.periodic(const Duration(seconds: 1), (_) {
      if (_expired || _clock.elapsed.inMinutes >= 15) close();
    });
    try {
      await Isolate.spawn(
        _serve,
        (_port.sendPort, code, digest),
        onExit: _port.sendPort,
        onError: _port.sendPort,
      );
    } catch (_) {
      close();
      _port.close();
      rethrow;
    }
    await _ready.future;
    if (_closed) throw const FormatException();
  }

  void _receive(dynamic message) {
    if (message is SendPort) {
      _worker = message;
      if (_closed || _expired) {
        message.send(null);
        _port.close();
        close();
      } else {
        message.send({'op': 'start'});
      }
      return;
    }
    if (message is! _Json || _closed || _expired) {
      _port.close();
      close();
      return;
    }
    try {
      for (final event in (message['events'] as List).cast<_Json>()) {
        final name = event['name'] as String;
        final declaration = _api['events'][name] as _Json;
        if (event['seq'] != ++_sequence ||
            !matchesServiceSchema(declaration['payload'], event['data'])) {
          throw const FormatException();
        }
        events.insert(0, '$name  ${jsonEncode(event['data'])}');
        if (events.length > 10) events.removeLast();
      }
      _polling = false;
      final pending = message['pending'] as bool;
      if (!pending) {
        if (_method != null) {
          if (!matchesServiceSchema(
            methods[_method]['output'],
            message['result'],
          )) {
            throw const FormatException();
          }
          result = '$_method  ${jsonEncode(message['result'])}';
          _method = null;
        }
        _timeout?.cancel();
        _timeout = null;
        if (!_ready.isCompleted) _ready.complete();
      }
      if (pending || message['timers'] == true) {
        _poll = Timer(const Duration(milliseconds: 100), () {
          if (_expired) {
            close();
            return;
          }
          _polling = true;
          notifyListeners();
          _worker?.send({'op': 'poll'});
        });
      }
      notifyListeners();
    } catch (_) {
      close();
    }
  }

  bool invoke(String name, Object? params) {
    if (_closed || busy || !_ready.isCompleted || _expired) return false;
    final method = methods[name] as _Json?;
    if (method == null || !matchesServiceSchema(method['input'], params)) {
      return false;
    }
    final ms = method['timeoutMs'] as int? ?? 10000;
    final command = {
      'op': 'invoke',
      'method': name,
      'params': params,
      'requestId': (++_request).toString(),
      'sessionId': 'local',
      'deadlineMs': _clock.elapsedMilliseconds + ms,
    };
    if (utf8.encode(jsonEncode(command)).length > 65000) return false;
    _poll?.cancel();
    _method = name;
    _timeout = Timer(Duration(milliseconds: ms), close);
    _worker!.send(command);
    notifyListeners();
    return true;
  }

  void close() {
    if (_closed) return;
    _closed = true;
    _poll?.cancel();
    _timeout?.cancel();
    _lease?.cancel();
    _worker?.send(null);
    if (_worker != null) _port.close();
    if (!_ready.isCompleted) _ready.complete();
    events.clear();
    result = null;
    notifyListeners();
  }
}
