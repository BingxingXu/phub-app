@DefaultAsset('package:phub_desktop/host/services/rig_image.dart')
library;

import 'dart:async';
import 'dart:convert';
import 'dart:ffi';
import 'dart:isolate';

import 'package:ffi/ffi.dart';

@Native<Pointer<Void> Function(Pointer<Uint8>, Size)>(
  symbol: 'phub_skill_start',
)
external Pointer<Void> _start(Pointer<Uint8> data, int length);
@Native<
  IntPtr Function(Pointer<Void>, Pointer<Uint8>, Size, Pointer<Uint8>, Size)
>(symbol: 'phub_skill_step')
external int _step(
  Pointer<Void> session,
  Pointer<Uint8> data,
  int length,
  Pointer<Uint8> output,
  int capacity,
);
@Native<Void Function(Pointer<Void>)>(symbol: 'phub_skill_free')
external void _free(Pointer<Void> session);

typedef RigJson = Map<String, dynamic>;
typedef RigRead = FutureOr<String?> Function(String id, String path);

class RigTool {
  const RigTool(this.description, this.schema, this.call);
  final String description;
  final RigJson schema;
  // Handlers are registered by the host, and must validate arguments and
  // current authorization again before any side effect.
  final FutureOr<Object?> Function(RigJson args) call;
}

// Only IDs and relative Markdown keys cross the boundary. File data is
// fetched by Rig, lazily, from the provider bound to this particular launch.
class RigSkill {
  const RigSkill(this.id, this.files);
  final String id;
  final Map<String, String> files;
  String? read(String skill, String path) => skill == id ? files[path] : null;
  factory RigSkill.parse(Object? v) {
    if (v is! RigJson ||
        v.length != 2 ||
        v['id'] is! String ||
        v['files'] is! RigJson) {
      throw const FormatException();
    }
    final files = v['files'] as RigJson;
    if (files.length > 32 ||
        files['SKILL.md'] is! String ||
        files.values.any((s) => s is! String)) {
      throw const FormatException();
    }
    return RigSkill(v['id'], Map<String, String>.from(files));
  }
}

const _limit = 512 * 1024;
RigJson _advance(int handle, RigJson? reply) => using((arena) {
  final data = reply == null ? <int>[] : utf8.encode(jsonEncode(reply));
  if (data.length > _limit) throw const FormatException();
  final input = arena<Uint8>(data.length + 1);
  input.asTypedList(data.length).setAll(0, data);
  final output = arena<Uint8>(_limit);
  final n = _step(
    Pointer.fromAddress(handle),
    input,
    data.length,
    output,
    _limit,
  );
  if (n <= 0 || n > _limit) throw const FormatException();
  return jsonDecode(utf8.decode(output.asTypedList(n))) as RigJson;
});
Future<RigJson> _next(int handle, RigJson? reply) =>
    Isolate.run(() => _advance(handle, reply));

class RigFailure implements Exception {
  const RigFailure(this.code);
  final String code;
  @override
  String toString() => 'RigFailure($code)';
}

class RigCancellation {
  final _stop = Completer<void>();
  bool get cancelled => _stop.isCompleted;
  Future<void> get stopped => _stop.future;
  void cancel() {
    if (!cancelled) _stop.complete();
  }

  void check() {
    if (cancelled) throw const RigFailure('cancelled');
  }

  Future<T> wait<T>(FutureOr<T> action) {
    check();
    return Future.any<T>([
      Future<T>.value(action),
      stopped.then<T>((_) => throw const RigFailure('cancelled')),
    ]);
  }
}

typedef RigStream = Stream<String> Function(RigJson body);
typedef RigProgress = void Function(RigJson event);

/// Run a single Rig agent with a scoped file provider and a trusted tool registry.
/// Neither model credentials nor the registry can be supplied by the skill.
Future<String> runRigSkill({
  required String id,
  required String prompt,
  required RigRead read,
  required Future<RigJson> Function(RigJson body) model,
  required Map<String, RigTool> tools,
  RigStream? stream,
  List<List<String>> history = const [],
  RigCancellation? cancellation,
  RigProgress? progress,
  String? roleSystem,
  ({String name, RigJson args})? contextTool,
}) async {
  final stop = cancellation ?? RigCancellation();
  stop.check();
  StreamIterator<String>? sse;
  final registry = Map<String, RigTool>.unmodifiable(tools);
  final handle = using((arena) {
    final data = utf8.encode(
      jsonEncode({
        'mode': 'skill',
        'skill': id,
        'prompt': prompt,
        'stream': stream != null,
        'history': history,
      }),
    );
    if (data.length > _limit) throw const FormatException();
    final input = arena<Uint8>(data.length);
    input.asTypedList(data.length).setAll(0, data);
    return _start(input, data.length);
  });
  if (handle == nullptr) throw const FormatException();
  try {
    RigJson? reply;
    while (true) {
      // Never release a handle until its single in-flight FFI call has returned.
      stop.check();
      final event = await _next(handle.address, reply);
      stop.check();
      if (event.containsKey('skill') && event['skill'] != id) {
        throw const FormatException();
      }
      switch (event['op']) {
        case 'skill_read':
          progress?.call({'type': 'read', 'path': event['path']});
          final text = await stop.wait(read(id, event['path']));
          if (text == null) throw const FormatException('Missing skill file');
          reply = {'text': text};
        case 'tools_list':
          if (roleSystem != null) progress?.call({'type': 'discovery'});
          reply = {
            'roleSystem': ?roleSystem,
            if (contextTool != null)
              'contextTool': {
                'name': contextTool.name,
                'args': contextTool.args,
              },
            'tools': [
              for (final e in registry.entries)
                {
                  'name': e.key,
                  'description': e.value.description,
                  'inputSchema': e.value.schema,
                },
            ],
          };
        case 'model':
          progress?.call({'type': 'model'});
          if (stream == null) {
            reply = await stop.wait(model(event['body']));
          } else {
            await sse?.cancel();
            sse = StreamIterator(stream(event['body']));
            reply = {};
          }
        case 'next':
          if (sse == null) throw const RigFailure('stream');
          reply = await stop.wait(sse.moveNext()) ? {'sse': sse.current} : {};
        case 'delta':
          progress?.call({'type': 'delta', 'text': event['text']});
          reply = {'continue': !stop.cancelled};
        case 'tool':
          final tool = registry[event['name']];
          if (tool == null) throw const FormatException('Unauthorized tool');
          progress?.call({
            'type': 'tool',
            'name': event['name'],
            'phase': 'start',
          });
          stop.check();
          final result = await stop.wait(tool.call(event['args']));
          progress?.call({
            'type': 'tool',
            'name': event['name'],
            'phase': 'end',
          });
          reply = {'result': result};
        case 'done':
          if (event['value']['error'] is String) {
            throw RigFailure(event['value']['error']);
          }
          final text = event['value']['text'];
          if (text is! String || text.trim().isEmpty) {
            throw const FormatException('Rig turn failed');
          }
          return text;
        default:
          throw const FormatException('Invalid Rig operation');
      }
    }
  } finally {
    _free(handle);
    await sse?.cancel();
  }
}
