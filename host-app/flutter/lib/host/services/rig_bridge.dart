import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:path_provider/path_provider.dart';

import 'rig_service.dart';
import 'rig_skill.dart';
import 'rig_store.dart';
import 'rig_tools.dart';

const _channel = MethodChannel('phub/rig/v1');
final _sessions = <String, RigService>{};
final _streams = <String, StreamController<String>>{};

/// Native launchers derive owner, app, and instance independently of payload.
Future<void> installRigBridge({
  String? directory,
  void Function(String stage)? onTestStage,
}) async {
  final root = directory == null
      ? await getApplicationSupportDirectory()
      : Directory(directory);
  _channel.setMethodCallHandler((call) async {
    final args = call.arguments as Map;
    if (call.method == 'chunk') {
      final stream = _streams[args['task']];
      if (stream != null && !stream.isClosed) stream.add(args['data']);
      return null;
    }
    final owner = args['owner'] as String;
    final app = args['app'] as String;
    final instance = args['instance'] as String;
    final key = jsonEncode([owner, app, instance]);
    if (call.method == 'close') {
      _sessions.remove(key)?.dispose();
      return null;
    }
    try {
      if (call.method != 'request' ||
          owner.isEmpty ||
          app.isEmpty ||
          instance.isEmpty) {
        throw const RigFailure('denied');
      }
      final raw = args['raw'] as String;
      if (utf8.encode(raw).length > 65536) throw const RigFailure('too_large');
      final json = jsonDecode(raw) as RigJson;
      final service = _sessions.putIfAbsent(
        key,
        () => RigService(
          RigStore(root, owner, app),
          (task) => NativeRigBackend(task, owner, instance),
        ),
      );
      final result = await service.dispatch(json);
      // Opt-in smoke runner diagnostics. Never include inputs, IDs, or URLs.
      if (onTestStage != null && result['events'] is List) {
        for (final event in result['events']) {
          switch (event['type']) {
            case 'tool':
              onTestStage('tool ${event["phase"]}');
            case 'artifact':
              onTestStage('artifact ${event["artifact"]["bytes"]} bytes');
            case 'done':
              onTestStage('done ${event["artifacts"].length} artifacts');
            case 'error':
              onTestStage('error ${event["code"]}');
          }
        }
      }
      return jsonEncode(result);
    } catch (e) {
      return jsonEncode({
        'ok': false,
        'error': e is RigFailure ? e.code : 'invalid_request',
      });
    }
  });
}

/// No keys, access tokens, file paths or endpoints cross into an app.
class NativeRigBackend extends RigBackend {
  NativeRigBackend(this.task, this.owner, this.instance);
  final String task, owner, instance;
  bool _closed = false;
  Map<String, String> get _identity => {
    'task': task,
    'owner': owner,
    'instance': instance,
  };
  // A tool call can arrive in an SSE chunk before the native HTTP job has
  // released its task slot. Serialize transport operations per task, including
  // the installation of the next stream listener. Cancellation bypasses this
  // queue so it can abort the current job and suppress queued work.
  Future<void> _idle = Future.value();
  Future<T> _enqueue<T>(Future<T> Function() action) {
    final next = _idle.then((_) async {
      if (_closed) throw const RigFailure('cancelled');
      try {
        final value = await action();
        if (_closed) throw const RigFailure('cancelled');
        return value;
      } on PlatformException catch (e) {
        throw RigFailure(e.code);
      }
    });
    _idle = next.then<void>((_) {}, onError: (Object _) {});
    return next;
  }

  @override
  Future<String> search(String query) => _enqueue(
    () async =>
        await _channel.invokeMethod<String>('search', {
          ..._identity,
          'query': query,
        }) ??
        '',
  );

  Future<Uint8List> _send(String op, String mime, Uint8List body) async {
    final data = await _channel.invokeMethod<Uint8List>('post', {
      ..._identity,
      'op': op,
      'mime': mime,
      'body': body,
    });
    if (data == null) throw const RigFailure('cancelled');
    return data;
  }

  @override
  Future<Uint8List> post(String op, String mime, Uint8List body) =>
      _enqueue(() => _send(op, mime, body));

  @override
  Stream<String> stream(RigJson body) {
    final controller = StreamController<String>();
    _enqueue(() async {
      _streams[task] = controller;
      try {
        await _send(
          'stream',
          'application/json',
          utf8.encode(
            jsonEncode({...body, 'model': 'gpt-6-luna', 'stream': true}),
          ),
        );
      } finally {
        if (identical(_streams[task], controller)) _streams.remove(task);
      }
    }).then(
      (_) {
        if (!controller.isClosed) controller.close();
      },
      onError: (Object error) {
        if (!controller.isClosed) {
          controller.addError(error);
          controller.close();
        }
      },
    );
    return controller.stream;
  }

  @override
  void close() {
    if (_closed) return;
    _closed = true;
    _streams.remove(task)?.close();
    unawaited(
      _channel.invokeMethod<void>('cancel', _identity).catchError((_) {}),
    );
  }
}
