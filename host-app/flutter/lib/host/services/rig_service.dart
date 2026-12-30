import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';

import 'rig_skill.dart';
import 'rig_media.dart';
import 'rig_store.dart';
import 'rig_tools.dart';

typedef RigBackendFactory = RigBackend Function(String task);
typedef RigCallback = Future<Object?> Function(String name, RigJson arguments);

class RigTask {
  RigTask(this.id, this.backend, this.stop);
  final String id;
  final RigBackend backend;
  final RigCancellation stop;
  final _events = <RigJson>[];
  final _waiting = <String, Completer<Object?>>{};
  Timer? _expiry;
  bool done = false;
  DateTime touched = DateTime.now();

  void emit(RigJson event) {
    if (done || stop.cancelled) return;
    if (event['type'] == 'delta' &&
        _events.isNotEmpty &&
        _events.last['type'] == 'delta' &&
        (_events.last['text'] as String).length < 2048) {
      _events.last['text'] += event['text'];
    } else {
      if (_events.length >= 256) throw const RigFailure('event_limit');
      _events.add(event);
    }
  }

  void finish(RigJson event) {
    if (done) return;
    done = true;
    _expiry?.cancel();
    for (final waiting in _waiting.values) {
      if (!waiting.isCompleted) {
        waiting.completeError(const RigFailure('cancelled'));
      }
    }
    _waiting.clear();
    // A client may cancel before draining its first batch. Never dispatch
    // a side effect after its waiter has already been invalidated.
    _events.removeWhere((queued) => queued['type'] == 'call');
    _events.add(event);
    stop.cancel();
    backend.shutdown();
  }

  void cancel([String code = 'cancelled']) =>
      finish({'type': 'error', 'code': code});
  Future<Object?> call(String tool, RigJson args) async {
    stop.check();
    final key = rigToken();
    final waiter = Completer<Object?>();
    emit({'type': 'call', 'call': key, 'name': tool, 'args': args});
    _waiting[key] = waiter;
    try {
      return await waiter.future.timeout(
        const Duration(seconds: 60),
        onTimeout: () => throw const RigFailure('callback_timeout'),
      );
    } finally {
      _waiting.remove(key);
    }
  }

  void resolve(String key, Object? value, bool failed) {
    final waiter = _waiting.remove(key);
    if (waiter == null || done) throw const RigFailure('stale_call');
    if (failed) {
      waiter.completeError(const RigFailure('callback_failed'));
    } else {
      waiter.complete(value);
    }
  }

  List<RigJson> drain() {
    touched = DateTime.now();
    final batch = <RigJson>[];
    int size = 0;
    while (_events.isNotEmpty) {
      final n = utf8.encode(jsonEncode(_events.first)).length;
      if (size + n > 36000 && batch.isNotEmpty) break;
      size += n;
      batch.add(_events.removeAt(0));
    }
    return batch;
  }
}

class RigService {
  RigService(
    this.store,
    this.createBackend, {
    this.hostTools = const {},
    this.mcp = const [],
  });
  final RigStore store;
  final RigBackendFactory createBackend;
  final Map<String, RigTool> hostTools;
  final List<RigMcp> mcp;
  final _tasks = <String, RigTask>{};
  final _history = <String, List<List<String>>>{};
  final _turns = <String>{};
  final _uploads = <String, BytesBuilder>{};
  bool _closed = false;
  Timer? _cleanup;
  final _previews = <String, Uint8List>{};
  Future<void> _serial = Future.value();

  void dispose() {
    _closed = true;
    _cleanup?.cancel();
    for (final task in _tasks.values) {
      task.cancel();
    }
    _tasks.clear();
    _history.clear();
    _uploads.clear();
    _previews.clear();
  }

  Future<RigJson> dispatch(RigJson request) {
    final result = Completer<RigJson>();
    _serial = _serial.then((_) async {
      try {
        if (_closed) throw const RigFailure('closed');
        final answer = await _handle(request);
        result.complete({'ok': true, ...answer});
      } catch (e) {
        result.complete({
          'ok': false,
          'error': e is RigFailure ? e.code : 'invalid_request',
        });
      }
    });
    return result.future;
  }

  void _sweep(Timer timer) {
    for (final task in _tasks.values.toList()) {
      if (DateTime.now().difference(task.touched).inSeconds > 90) {
        task.cancel('abandoned');
        _tasks.remove(task.id);
      }
    }
    if (_tasks.isEmpty) {
      timer.cancel();
      _cleanup = null;
    }
  }

  Future<RigJson> _handle(RigJson r) async {
    switch (r['op']) {
      case 'list':
        return {'skills': await store.list()};
      case 'remove':
        return {'removed': await store.remove(rigName(r['id']))};
      case 'write':
        await store.write(rigName(r['id']), r['path'], r['text']);
        return {};
      case 'read':
        final text = await store.read(rigName(r['id']), r['path']);
        if (text == null) throw const RigFailure('missing_file');
        return _chunk(utf8.encode(text), r['offset'] ?? 0);
      case 'install':
        await store.install(rigName(r['id']), r['files']);
        return {};
      case 'upload':
        final key = rigName(r['upload']);
        if (!_uploads.containsKey(key) && _uploads.length >= 2) {
          throw const RigFailure('busy');
        }
        final builder = _uploads.putIfAbsent(
          key,
          () => BytesBuilder(copy: false),
        );
        if (r['offset'] != builder.length) throw const RigFailure('offset');
        builder.add(base64Decode(r['data']));
        if (builder.length > RigStore.maxImage) {
          _uploads.remove(key);
          throw const RigFailure('too_large');
        }
        if (r['end'] == true) {
          _uploads.remove(key);
          final data = builder.takeBytes();
          if (r['kind'] == 'markdown') {
            await store.write(rigName(r['id']), r['path'], utf8.decode(data));
            return {'id': r['id']};
          }
          if (r['kind'] == 'skill') {
            if (data.length > RigStore.maxSkill) {
              throw const RigFailure('too_large');
            }
            await store.install(
              rigName(r['id']),
              jsonDecode(utf8.decode(data)),
            );
            return {'id': r['id']};
          }
          if (r['kind'] != 'image') throw const RigFailure('invalid_upload');
          final id = rigToken();
          await store.image(id, data);
          return {'id': id};
        }
        return {'offset': builder.length};
      case 'discard':
        _uploads.remove(rigName(r['upload']));
        return {};
      case 'preview':
        final offset = r['offset'] as int? ?? 0;
        final key = offset == 0 ? rigToken() : rigName(r['preview']);
        if (offset == 0) {
          final bytes = r['id'] == null
              ? await store.recentPicture()
              : await store.picture(rigName(r['id']));
          if (bytes == null) throw const RigFailure('missing_image');
          if (_previews.length >= 4) _previews.remove(_previews.keys.first);
          _previews[key] = await rigThumbnail(bytes);
        }
        final data = _previews[key];
        if (data == null) throw const RigFailure('missing_preview');
        final result = _chunk(data, offset);
        if (result['end'] == true) _previews.remove(key);
        return {...result, 'preview': key};
      case 'asset':
        return _chunk(await store.picture(rigName(r['id'])), r['offset'] ?? 0);
      case 'deleteAsset':
        return {'removed': await store.remove(rigName(r['id']), kind: 'image')};
      case 'clear':
        final key = '${rigName(r["skill"])}:${rigName(r["conversation"])}';
        if (_turns.contains(key)) throw const RigFailure('busy');
        _history.remove(key);
        return {};
      case 'run':
        if (_tasks.length >= 8) throw const RigFailure('busy');
        final skill = rigName(r['skill']);
        final prompt = rigText(r['prompt'], 16384);
        final chat = r['conversation'] == null
            ? null
            : '$skill:${rigName(r["conversation"])}';
        if (chat != null && _turns.contains(chat)) {
          throw const RigFailure('busy');
        }
        final snapshot = await store.load(skill);
        if (snapshot == null) throw const RigFailure('missing_skill');
        final id = rigToken();
        final task = RigTask(id, createBackend(id), RigCancellation());
        _tasks[id] = task;
        if (chat != null) _turns.add(chat);
        _cleanup ??= Timer.periodic(const Duration(seconds: 30), _sweep);
        task._expiry = Timer(
          const Duration(minutes: 25),
          () => task.cancel('timeout'),
        );
        unawaited(_execute(task, snapshot, prompt, chat, r));
        return {'task': id};
      case 'cancel':
      case 'resolve':
      case 'poll':
        final task = _tasks[rigName(r['task'])];
        if (task == null) throw const RigFailure('missing_task');
        if (r['op'] == 'cancel') {
          task.cancel();
          return {};
        }
        if (r['op'] == 'resolve') {
          task.resolve(rigName(r['call']), r['result'], r['failed'] == true);
          return {};
        }
        final batch = task.drain();
        if (task.done && task._events.isEmpty) _tasks.remove(task.id);
        return {'events': batch};
      default:
        throw const RigFailure('unsupported');
    }
  }

  RigJson _chunk(Uint8List data, int offset) {
    if (offset < 0 || offset > data.length) throw const RigFailure('offset');
    final end = (offset + 24576).clamp(0, data.length);
    return {
      'data': base64Encode(Uint8List.sublistView(data, offset, end)),
      'offset': end,
      'end': end == data.length,
    };
  }

  Future<void> _execute(
    RigTask task,
    RigSkill skill,
    String prompt,
    String? chat,
    RigJson r,
  ) async {
    try {
      final allowed = (r['tools'] as List? ?? []).map(rigName).toSet();
      if (allowed.length > 16) throw const RigFailure('tool_limit');
      final tools = <String, RigTool>{};
      final options = RigTools(store, task.backend, task.stop, task.emit);
      final frames = List<RigJson>.from(r['frames'] ?? []);
      if (frames.length > 12) throw const RigFailure('invalid_frame');
      final builtin = options.available(
        image: r['image'] == null ? null : rigName(r['image']),
        frames: frames,
      );
      void add(String name, RigTool tool, {bool external = false}) {
        if (!allowed.contains(name)) return;
        if (name == 'skill_reference' ||
            name == 'mcp' ||
            tools.containsKey(name) ||
            external && rigPublicTools.contains(name)) {
          throw const RigFailure('tool_conflict');
        }
        tools[name] = tool;
      }

      builtin.forEach(add);
      for (final e in hostTools.entries) {
        add(e.key, e.value, external: true);
      }
      for (final def in r['callbacks'] ?? []) {
        final name = rigName(def['name']);
        add(
          name,
          RigTool(
            rigText(def['description'], 2048),
            def['inputSchema'],
            (args) => task.call(name, args),
          ),
          external: true,
        );
      }
      final clients = [...mcp];
      if (r['mcp'] == true) {
        clients.add(
          RigMcp(
            (packet) async => (await task.call('mcp', packet)) as RigJson,
            allowed,
          ),
        );
      }
      for (final client in clients) {
        task.emit({'type': 'discovery'});
        final catalog = await task.stop.wait(client.discover());
        for (final e in catalog.entries) {
          add(e.key, e.value, external: true);
        }
      }
      if (!tools.keys.toSet().containsAll(allowed)) {
        throw const RigFailure('unavailable_tool');
      }
      final history = chat == null ? <List<String>>[] : [...?_history[chat]];
      final answer = await runRigSkill(
        id: skill.id,
        prompt: prompt,
        read: skill.read,
        tools: tools,
        model: task.backend.complete,
        stream: r['stream'] == true ? task.backend.stream : null,
        history: history,
        progress: task.emit,
        cancellation: task.stop,
      );
      task.stop.check();
      if (utf8.encode(answer).length > 24576) {
        throw const RigFailure('answer_too_large');
      }
      if (chat != null) {
        history.add([prompt, answer]);
        while (history.length > 12 ||
            utf8.encode(history.expand((e) => e).join()).length > 49152) {
          history.removeAt(0);
        }
        _history.remove(chat);
        if (_history.length >= 16) _history.remove(_history.keys.first);
        _history[chat] = history;
      }
      task.finish({
        'type': 'done',
        'text': answer,
        'artifacts': options.outputs,
      });
    } catch (e) {
      task.cancel(
        e is RigFailure
            ? e.code
            : e is TimeoutException
            ? 'timeout'
            : 'failed',
      );
    } finally {
      if (chat != null) _turns.remove(chat);
    }
  }
}
