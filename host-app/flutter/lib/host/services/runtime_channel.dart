import 'dart:async';
import 'package:flutter/services.dart';
import '../../runner.dart';
import 'business.dart';
import 'channel.dart';
import 'session.dart';

abstract interface class ManagedTasks {
  bool running(String id);
  Future<void> reset();
  void dispose();
}

List<HostEntry> hostCatalog(Iterable<Session> entries) => [
  for (final s in entries)
    HostEntry.decode({
      ...s.catalogMedia,
      'entryId': s.app.id,
      'title': s.app.title,
      'iconKey': s.app.id,
      'description': s.app.description,
      'runtime': s.app.kind.name,
      'available': true,
    }),
];

/// Embedded iOS sessions and standalone Dart helper tests.
class RuntimeChannel extends HostChannel implements ManagedTasks {
  RuntimeChannel(this.business, List<Session> sessions) {
    for (final s in sessions) {
      _apps[s.app.id] = s;
      if (s.app.replay && !s.embedded) {
        s.coachScope = () => _events.isClosed ? '' : business.scope;
      }
      void onChange() => _changed(s);
      _listeners[s] = onChange;
      s.addListener(onChange);
      _changed(s);
    }
  }
  final Business business;
  final _events = StreamController<HostSession>.broadcast();
  final _listeners = <Session, void Function()>{};
  final _apps = <String, Session>{};
  final _sessions = <String, HostSession>{};
  int _seq = 0, _gen = 0;
  @override
  Stream<HostSession> get events => _events.stream;
  @override
  Future<List<HostSession>> snapshot() async => _sessions.values.toList();
  @override
  Future<List<HostEntry>> catalog() async => hostCatalog(_apps.values);

  static const _ios = MethodChannel('phub/ios-runtime/v1');
  bool get _hasMedia =>
      !_events.isClosed && _apps.values.any((s) => s.app.media && s.embedded);
  @override
  Future<List<NetworkGrant>> grants() async {
    if (!_hasMedia) return [];
    final owner = business.scope;
    final rows = await _ios.invokeListMethod<Map>('grants');
    if (!_hasMedia || owner != business.scope) return [];
    return [for (final row in rows ?? const <Map>[]) NetworkGrant.decode(row)];
  }

  @override
  Future<bool> revoke(String grantId) async =>
      _hasMedia &&
      await _ios.invokeMethod<bool>('revoke', {'grantId': grantId}) == true;

  @override
  bool running(String id) => _apps[id]?.running == true;
  void _changed(Session s) {
    final old = _sessions[s.app.id];
    if (_events.isClosed) return;
    final restored = old == null || old.state.terminal;
    if (restored && (!s.running || s.error != null)) return;
    final state = s.error != null
        ? SessionState.failed
        : s.starting
        ? SessionState.opening
        : !s.running
        ? SessionState.closed
        : s.firstScreen && (!s.app.replay || s.embedded || s.bridged)
        ? SessionState.ready
        : SessionState.opening;
    final next = HostSession(
      entryId: s.app.id,
      sessionId: restored ? 'native-${_gen + 1}' : old.sessionId,
      generation: restored ? ++_gen : old.generation,
      seq: ++_seq,
      state: state,
    );
    _sessions[s.app.id] = next;
    _events.add(next);
  }

  @override
  Future<void> openRecent(
    String handle,
    String request, {
    String? entryId,
  }) async {
    final session = _apps.values
        .where((s) => s.app.replay && (entryId == null || s.app.id == entryId))
        .singleOrNull;
    if (_events.isClosed || session == null || !session.embedded) {
      throw PlatformException(code: 'unavailable');
    }
    if (session.running || session.starting) {
      throw PlatformException(code: 'busy');
    }
    await business.resumeGameVisit(handle, entryId: entryId);
  }

  @override
  Future<void> open(String entryId, String requestId) async {
    final s = _apps[entryId];
    if (s == null || _events.isClosed) {
      throw PlatformException(code: 'unavailable');
    }
    final owner = business.scope;
    final bundledHelper = s.app.mode != PreviewMode.standard;
    if ((!bundledHelper || s.embedded) &&
        !await business.verifyLaunch(entryId)) {
      throw PlatformException(code: 'unavailable');
    }
    if (_events.isClosed || owner.isEmpty || business.scope != owner) {
      throw PlatformException(code: 'account_changed');
    }
    s.storageKey = business.storageKey;
    if (!s.running && !s.starting) {
      _sessions[entryId] = HostSession(
        entryId: entryId,
        sessionId: requestId,
        generation: ++_gen,
        seq: ++_seq,
        state: SessionState.opening,
      );
      _events.add(_sessions[entryId]!);
    }
    await s.open();
    _changed(s);
    if (s.error != null) throw PlatformException(code: 'failed');
  }

  Session _session(HostSession ref) {
    final now = _sessions[ref.entryId];
    if (now == null ||
        now.generation != ref.generation ||
        now.sessionId != ref.sessionId ||
        now.state.terminal) {
      throw PlatformException(code: 'stale_session');
    }
    return _apps[ref.entryId]!;
  }

  @override
  Future<void> focus(HostSession session) => _session(session).open();
  @override
  Future<void> close(HostSession session) => _session(session).close();
  @override
  Future<void> reset() async {
    for (final s in _apps.values) {
      s.revoke();
    }
    _sessions.clear();
    await Future.wait(_apps.values.map((s) => s.close()));
  }

  @override
  void dispose() {
    for (final s in _apps.values) {
      s.removeListener(_listeners[s]!);
      if (s.app.replay) s.coachScope = null;
    }
    unawaited(reset());
    _events.close();
  }
}
