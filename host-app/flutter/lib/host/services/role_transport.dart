@DefaultAsset('package:phub_desktop/host/services/rig_image.dart')
library;

import 'dart:async';
import 'dart:convert';
import 'dart:ffi';
import 'dart:typed_data';

import 'package:ffi/ffi.dart';
import 'package:flutter/services.dart' show PlatformException;
import 'package:flutter/foundation.dart' show debugPrint, kDebugMode;
import 'package:http/http.dart' as http;

import 'chat_ffi.dart';
import 'local_model.dart';
import 'rig_skill.dart';

@Native<IntPtr Function(Pointer<Uint8>, Size, Pointer<Uint8>, Size)>(
  symbol: 'phub_provider',
)
external int _provider(
  Pointer<Uint8> input,
  int length,
  Pointer<Uint8> output,
  int capacity,
);

Map _wire(Map message) => using((arena) {
  final bytes = utf8.encode(jsonEncode(message));
  if (bytes.length > 32 << 20) throw const RigFailure('reply_limit');
  final input = arena<Uint8>(bytes.length);
  input.asTypedList(bytes.length).setAll(0, bytes);
  final capacity = bytes.length * 2 + 1024;
  final output = arena<Uint8>(capacity);
  final n = _provider(input, bytes.length, output, capacity);
  if (n <= 0 || n > capacity) throw const RigFailure('model');
  final result = jsonDecode(utf8.decode(output.asTypedList(n))) as Map;
  if (result['error'] case final String error) throw RigFailure(error);
  return result;
});

/// One cancellable transport per turn. Only the trusted credential accessor
/// sees the requested provider. Model output cannot choose a URL or headers.
class RoleTransport {
  static String? defaultLabel(List<Map> choices) {
    if (choices.isEmpty) return null;
    final id = _wire({
      'op': 'chatChoice',
      'ids': choices.map((row) => row['id']).whereType<String>().toList(),
    })['default'];
    if (id is! String) return null;
    final label = choices.where((row) => row['id'] == id).firstOrNull?['label'];
    return label is String && label.trim().isNotEmpty ? label : id;
  }

  RoleTransport({http.Client? client}) : _client = client ?? http.Client();
  final http.Client _client;
  bool _closed = false;
  void close() {
    if (!_closed) _client.close();
    _closed = true;
  }

  Future<Map> generate({
    required String engine,
    required Map input,
    required Future<Map> Function(bool) access,
    required void Function(String) delta,
    Uint8List? jpeg,
  }) {
    _checkActive();
    final route = _wire({'op': 'route', 'route': engine});
    if (route['local'] == true) {
      return local(input, () => access(false), jpeg, delta);
    }
    return complete(
      input: input,
      access: access,
      delta: delta,
      jpeg: jpeg,
      cloud: route['route'] == 'cloud',
    );
  }

  Future<Map> local(
    Map input,
    Future<Map> Function() access,
    Uint8List? jpeg,
    void Function(String) delta,
  ) async {
    final provider = await access();
    if (_closed) throw PlatformException(code: 'cancelled');
    return runLocalModel(provider, input, jpeg, delta, () => _closed);
  }

  Future<Map> complete({
    required Map input,
    required Future<Map> Function(bool refresh) access,
    required void Function(String) delta,
    Uint8List? jpeg,
    required bool cloud,
  }) => _complete(input, access, delta, jpeg, cloud).timeout(
    const Duration(seconds: 120),
    onTimeout: () {
      close();
      throw const RigFailure('timeout');
    },
  );

  void _checkActive() {
    if (_closed) throw PlatformException(code: 'cancelled');
  }

  Future<Map> _complete(
    Map input,
    Future<Map> Function(bool) access,
    void Function(String) delta,
    Uint8List? jpeg,
    bool cloud,
  ) async {
    (Uri, String)? target;
    for (var attempt = 0; attempt < 2; attempt++) {
      _checkActive();
      final provider = await access(attempt > 0);
      _checkActive();
      final url = Uri.parse(provider['url'] as String);
      final key = provider['key'] as String;
      final model = provider['model'] as String;
      if (url.scheme != 'https' ||
          url.host.isEmpty ||
          url.userInfo.isNotEmpty ||
          url.hasQuery ||
          url.hasFragment ||
          key.length > 8192 ||
          !RegExp(r'^[!-~]+$').hasMatch(key) ||
          model.trim().isEmpty) {
        throw const RigFailure('invalid_endpoint');
      }
      // A 401 can rotate a key, never the destination of an approved turn.
      target ??= (url, model);
      if (target != (url, model)) throw PlatformException(code: 'cancelled');
      final req = http.Request('POST', url)
        ..followRedirects = false
        ..headers.addAll({
          'Authorization': 'Bearer $key',
          'Content-Type': 'application/json',
          'Accept': 'text/event-stream',
        })
        ..bodyBytes = utf8.encode(
          jsonEncode(
            _wire({
              'op': 'request',
              'route': cloud ? 'cloud' : 'custom',
              'model': model,
              'stream': true,
              'system': input['system'],
              'history': input['history'],
              'input': input['modelText'],
              if (jpeg != null) 'jpeg': base64Encode(jpeg),
            })['body'],
          ),
        );
      final reply = await _client.send(req);
      if (_closed || reply.statusCode != 200) {
        await reply.stream.listen(null).cancel();
        _checkActive();
        final status = reply.statusCode;
        if (!_closed &&
            _wire({
                  'op': 'route',
                  'route': cloud ? 'cloud' : 'custom',
                  'status': status,
                  'attempt': attempt,
                })['refresh'] ==
                true) {
          continue;
        }
        try {
          _wire({'op': 'response', 'status': status});
        } on RigFailure catch (e) {
          throw PlatformException(code: e.code);
        }
        throw const RigFailure('model');
      }
      try {
        final text = await decodeReply(reply.stream, (piece) {
          _checkActive();
          delta(piece);
        });
        _checkActive();
        return {'text': text};
      } on TimeoutException {
        throw const RigFailure('timeout');
      } on http.ClientException {
        _checkActive();
        throw const RigFailure('incomplete_reply');
      }
    }
    throw const RigFailure('unauthorized');
  }

  static Future<String> decodeReply(
    Stream<List<int>> bytes,
    void Function(String) delta,
  ) async {
    final answer = StringBuffer(), plain = StringBuffer();
    var count = 0, sse = false, finished = false;
    final lines = bytes
        .timeout(const Duration(seconds: 90))
        .map<List<int>>((chunk) {
          count += chunk.length;
          if (count > 2 << 20) throw const RigFailure('reply_limit');
          return chunk;
        })
        .transform(utf8.decoder)
        .transform(const LineSplitter());
    await for (final line in lines) {
      final frame = _wire({'op': 'delta', 'body': line});
      if (frame['sse'] != true) {
        if (!sse && !line.startsWith(':') && !line.startsWith('event:')) {
          plain.writeln(line);
        }
        continue;
      }
      sse = true;
      final piece = frame['delta'] as String;
      if (piece.isNotEmpty) {
        answer.write(piece);
        delta(piece);
      }
      if (frame['done'] == true) finished = true;
      if (frame['end'] == true) break;
    }
    if (!sse) {
      return _wire({
            'op': 'response',
            'status': 200,
            'body': plain.toString(),
          })['text']
          as String;
    }
    if (!finished || answer.toString().trim().isEmpty) {
      if (kDebugMode) {
        debugPrint(
          'Role stream bytes=$count finished=$finished chars=${answer.length}',
        );
      }
      throw RigFailure(finished ? 'empty_reply' : 'incomplete_reply');
    }
    return answer.toString();
  }

  Future<String?> search(String? endpoint, String text) async {
    if (endpoint == null || endpoint.isEmpty) return null;
    final base = Uri.tryParse(endpoint);
    if (base == null ||
        base.scheme != 'https' ||
        base.host.isEmpty ||
        base.userInfo.isNotEmpty ||
        base.hasQuery ||
        base.hasFragment) {
      return null;
    }
    final args = {
      'op': 'search',
      'enabled': true,
      'text': text,
      'kind': 'chat',
    };
    final query = await chatData(args);
    if (query == null || _closed) return null;
    Map? results;
    try {
      final url = base.replace(
        queryParameters: {'q': query as String, 'format': 'json'},
      );
      final reply = await _client
          .send(http.Request('GET', url)..followRedirects = false)
          .timeout(const Duration(seconds: 5));
      if (reply.statusCode == 200) {
        final body = BytesBuilder();
        await for (final part in reply.stream.timeout(
          const Duration(seconds: 5),
        )) {
          body.add(part);
          if (body.length > 1 << 20) throw const FormatException();
        }
        results = jsonDecode(utf8.decode(body.takeBytes())) as Map;
      } else {
        await reply.stream.listen(null).cancel();
      }
    } catch (_) {
      /* Shared Rust policy supplies the unavailable-result notice. */
    }
    return (await chatData({...args, 'reply': results}) as Map)['context']
        as String;
  }
}
