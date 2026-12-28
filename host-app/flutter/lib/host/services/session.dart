import 'capabilities.dart';

enum SessionState {
  opening,
  ready,
  background,
  closing,
  closed,
  failed;

  bool get terminal => this == closed || this == failed;
}

class HostSession {
  const HostSession({
    required this.entryId,
    required this.sessionId,
    required this.generation,
    required this.seq,
    required this.state,
    this.errorCode,
    this.capabilities,
  });

  factory HostSession.decode(Object? data) {
    final map = data as Map;
    return HostSession(
      entryId: map['entryId'] as String,
      sessionId: map['sessionId'] as String,
      generation: map['generation'] as int,
      seq: map['seq'] as int,
      state: SessionState.values.byName(map['state'] as String),
      errorCode: map['errorCode'] as String?,
      capabilities:
          [
            'capabilities',
            'required',
            'optional',
            'missingReasons',
          ].any(map.containsKey)
          ? HostCapabilities.decode(map)
          : null,
    );
  }

  final String entryId;
  final String sessionId;
  final int generation;
  final int seq;
  final SessionState state;
  final String? errorCode;
  final HostCapabilities? capabilities;
}

/// Keep each native task's terminal event so delayed snapshots cannot revive it.
/// Single-task runtimes still use the latest generation for their app tile.
class Sessions {
  final _latest = <String, HostSession>{};
  final _tasks = <(String, String), HostSession>{};

  HostSession? operator [](String entryId) => _latest[entryId];

  Iterable<HostSession> running(String entryId) =>
      _tasks.values.where((s) => s.entryId == entryId && !s.state.terminal);

  bool merge(HostSession event) {
    final key = (event.entryId, event.sessionId);
    final last = _tasks[key];
    if (last != null) {
      if (event.generation < last.generation) return false;
      if (event.generation == last.generation &&
          (event.sessionId != last.sessionId ||
              last.state.terminal ||
              event.seq <= last.seq)) {
        return false;
      }
    }
    final current = _latest[event.entryId];
    if (current != null &&
        current.generation == event.generation &&
        current.sessionId != event.sessionId) {
      return false;
    }
    _tasks[key] = event;
    if (current == null || event.generation >= current.generation) {
      _latest[event.entryId] = event;
    }
    return true;
  }
}
