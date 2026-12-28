import 'dart:async';

import 'package:flutter/services.dart';

import '../../runner.dart';
import 'business.dart';
import 'channel.dart';
import 'runtime_channel.dart';
import 'session.dart';

/// Flutter observes native tasks. Dropping a widget or its channel only detaches
/// the observer. The next shell can recover the same sessions from a snapshot.
class MacRuntime extends HostChannel implements ManagedTasks {
  MacRuntime(this.business, List<Session> entries)
    : _entries = {for (final item in entries) item.app.id: item} {
    _port.setMethodCallHandler(_event);
  }

  static const _port = MethodChannel('phub/macos-runtime/v1');
  final Business business;
  final Map<String, Session> _entries;
  final _events = StreamController<HostSession>.broadcast();
  Sessions _latest = Sessions();

  @override
  Stream<HostSession> get events => _events.stream;
  @override
  Future<List<HostEntry>> catalog() async => hostCatalog(_entries.values);
  @override
  bool running(String id) => _latest[id]?.state.terminal == false;

  void _apply(Object? data) {
    final task = HostSession.decode(data);
    if (_entries.containsKey(task.entryId) && _latest.merge(task)) {
      _events.add(task);
    }
  }

  Future<void> _event(MethodCall call) async {
    final data = call.arguments;
    if (_events.isClosed ||
        call.method != 'state' ||
        data is! Map ||
        !business.ready ||
        data['scope'] != business.scope) {
      return;
    }
    _apply(data);
  }

  Future<T> _invoke<T>(String op, Map<String, Object> args) async {
    final scope = business.scope;
    if (_events.isClosed || scope.isEmpty) {
      throw PlatformException(code: 'account_changed');
    }
    final result = await _port.invokeMethod<T>(op, {'scope': scope, ...args});
    if (_events.isClosed || business.scope != scope) {
      throw PlatformException(code: 'account_changed');
    }
    if (result == null) throw const FormatException();
    return result;
  }

  @override
  Future<List<NetworkGrant>> grants() async => (await _invoke<List>(
    'grants',
    {},
  )).cast<Map>().map(NetworkGrant.decode).toList();

  @override
  Future<bool> revoke(String grantId) =>
      _invoke<bool>('revoke', {'grantId': grantId});

  @override
  Future<List<HostSession>> snapshot() async {
    for (final row in await _invoke<List>('snapshot', {})) {
      _apply(row);
    }
    return [for (final id in _entries.keys) ?_latest[id]];
  }

  @override
  Future<void> open(String entryId, String requestId) async {
    if (!_entries.containsKey(entryId)) {
      throw PlatformException(code: 'unavailable');
    }
    _apply(
      await _invoke<Map>('open', {'entryId': entryId, 'requestId': requestId}),
    );
  }

  @override
  Future<void> openRecent(
    String handle,
    String request, {
    String? entryId,
  }) async {
    final id = _entries.values
        .where((s) => s.app.replay && (entryId == null || s.app.id == entryId))
        .singleOrNull
        ?.app
        .id;
    if (id == null) throw PlatformException(code: 'unavailable');
    _apply(
      await _invoke<Map>('openRecent', {
        'entryId': id,
        'requestId': request,
        'handle': handle,
      }),
    );
  }

  @override
  Future<void> focus(HostSession session) => _control('focus', session);
  @override
  Future<void> close(HostSession session) => _control('close', session);

  Future<void> _control(String op, HostSession session) async {
    final active = _latest[session.entryId];
    if (active == null ||
        active.state.terminal ||
        active.sessionId != session.sessionId ||
        active.generation != session.generation) {
      throw PlatformException(code: 'stale_session');
    }
    await _invoke<bool>(op, {
      'entryId': session.entryId,
      'sessionId': session.sessionId,
      'generation': session.generation,
    });
  }

  @override
  Future<void> reset() async {
    _latest = Sessions();
  }

  @override
  void dispose() {
    _port.setMethodCallHandler(null);
    _events.close();
  }
}
