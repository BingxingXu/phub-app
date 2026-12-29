part of '../phub_media.dart';

final class MediaSource {
  MediaSource.download(String id) : id = _checked(id), authorized = false;
  MediaSource.authorized(String id) : id = _checked(id), authorized = true;

  static final _handle = RegExp(r'^[a-zA-Z0-9_.-]{1,128}$');
  static String _checked(String id) {
    if (!_handle.hasMatch(id)) throw ArgumentError('Invalid source handle');
    return id;
  }

  final String id;
  final bool authorized;
  Map<String, String> get arguments => {
    authorized ? 'authorizedSourceId' : 'id': id,
  };
}

final class WatchGrant {
  WatchGrant({required String roleId, required String destination})
    : roleId = _required(roleId),
      destination = _required(destination);
  final String roleId, destination;
  Map<String, String> get arguments => {
    'roleId': roleId,
    'destination': destination,
  };
}

class MediaSession {
  MediaSession._(Map row)
    : id = _required(row['id'] as String),
      generation = row['generation'] as int;
  final String id;
  final int generation;
  Map<String, Object> get arguments => {'id': id, 'generation': generation};
}

enum PlayerEventType {
  ready,
  playing,
  paused,
  buffering,
  seeked,
  ended,
  error,
  closed,
  progress,
  watch,
}

class PlayerEvent {
  PlayerEvent._(this.sessionId, Map row)
    : type = PlayerEventType.values.byName(row['type']),
      seq = row['seq'] as int,
      generation = row['generation'] as int,
      positionMs = row['positionMs'] as int? ?? 0,
      durationMs = row['durationMs'] as int? ?? 0,
      playing = row['playing'] == true,
      roleId = row['roleId'] as String?,
      error = row['error'] as String?;
  final String sessionId;
  final PlayerEventType type;
  final int seq, generation, positionMs, durationMs;
  final bool playing;
  final String? roleId, error;
}

class MediaCommand {
  const MediaCommand.play() : _arguments = const {'op': 'play'};
  const MediaCommand.pause() : _arguments = const {'op': 'pause'};
  MediaCommand.seek(int positionMs)
    : _arguments = {
        'op': 'seek',
        'positionMs': RangeError.checkNotNegative(positionMs),
      };
  MediaCommand.speed(double speed)
    : _arguments = {'op': 'speed', 'value': _bounded(speed, 0.25, 4)};
  MediaCommand.volume(double volume)
    : _arguments = {'op': 'volume', 'value': _bounded(volume, 0, 1)};
  static double _bounded(double value, double low, double high) {
    if (!value.isFinite || value < low || value > high) {
      throw RangeError.value(value);
    }
    return value;
  }

  final Map<String, Object> _arguments;
}

/// One native window. Serialize commands with polling to avoid applying an
/// earlier generation after a seek, a role change or a native window close.
class MediaPlayer {
  MediaPlayer._(this._send);
  final Future<MediaMap> Function(String, Map<String, Object?>) _send;
  final _events = StreamController<PlayerEvent>.broadcast();
  Stream<PlayerEvent> get events => _events.stream;
  MediaSession? _session;
  MediaSession? get session => _session;
  PlayerEvent? _state;
  PlayerEvent? get state => _state;
  MediaSource? _source, _offered;
  String? get downloadId => _source?.authorized == false ? _source!.id : null;
  String? get authorizedSourceId =>
      _source?.authorized == true ? _source!.id : null;

  void _offer(Object? value) {
    final id = value is String && MediaSource._handle.hasMatch(value)
        ? value
        : null;
    if (id == _offered?.id) return;
    _offered = id == null ? null : MediaSource.authorized(id);
    // Native revoked the previous source. Never redirect a queued command to
    // its replacement or close the original mini-app window.
    if (_source?.authorized == true) _clear();
  }

  Timer? _timer;
  int _after = -1;
  Future<void> _tail = Future.value();

  Future<T> _serialize<T>(Future<T> Function() action) {
    final result = _tail.then((_) => action());
    _tail = result.then<void>((_) {}, onError: (Object _) {});
    return result;
  }

  Future<MediaMap> _open(MediaSource source, WatchGrant? grant) async {
    final offer = _offered;
    void validate() {
      if (!source.authorized) return;
      if (grant != null) throw ArgumentError('Watch requires a download');
      if (offer?.id != source.id || _offered != offer) {
        throw StateError('Stale source handle');
      }
    }

    return _serialize(() async {
      validate();
      if (_session != null) {
        await _write('close', const {});
        validate();
      }
      try {
        final result = await _send('open', {
          ...source.arguments,
          ...?grant?.arguments,
        });
        validate();
        _after = -1;
        _source = source;
        _accept(result);
        _schedule();
        return result;
      } catch (_) {
        if (source.authorized && offer == _offered) _offered = null;
        _clear();
        rethrow;
      }
    });
  }

  Future<void> command(MediaCommand command) =>
      _change('command', command._arguments);
  Future<void> watch(WatchGrant? grant) =>
      _change('watch', grant?.arguments ?? const {});
  Future<void> close() => _change('close', const {});

  Future<void> _change(String action, Map<String, Object?> args) {
    final expected = _session?.id;
    return _serialize(() async {
      if (_session == null || _session!.id != expected) {
        throw StateError('Stale media session');
      }
      if (action == 'watch' && _source!.authorized) {
        throw UnsupportedError('Watch requires a download');
      }
      await _write(action, args);
    });
  }

  Future<void> _write(String action, Map<String, Object?> args) async {
    final current = _session!;
    final result = await _send(action, {'session': current.arguments, ...args});
    if (current != _session) throw StateError('Stale media session');
    _accept(result, disconnect: action == 'close');
    if (action == 'close') _clear();
  }

  void _schedule() {
    _timer?.cancel();
    final expected = _session?.id;
    if (expected == null || _events.isClosed) return;
    _timer = Timer(const Duration(milliseconds: 250), () async {
      await _serialize(() async {
        if (_session?.id != expected) return;
        try {
          await _write('events', {'after': _after < 0 ? 0 : _after});
          _schedule();
        } catch (e, stack) {
          if (_session?.id != expected) return;
          if (!_events.isClosed) _events.addError(e, stack);
          if (_source?.authorized == true) _offered = null;
          _clear();
        }
      });
    });
  }

  void _accept(Map result, {bool disconnect = false}) {
    final next = MediaSession._(result['session'] as Map);
    if (_session != null &&
        (next.id != _session!.id || next.generation < _session!.generation)) {
      throw StateError('Stale media session');
    }
    _session = next;
    for (final row in [..._rows(result['events']), result['player'] as Map]) {
      final event = PlayerEvent._(next.id, row);
      if (event.seq <= _after || event.generation != next.generation) continue;
      _state = event;
      _after = event.seq;
      _events.add(event);
      if (event.type == PlayerEventType.closed) {
        if (!disconnect && _source?.authorized == true) _offered = null;
        _clear();
        break;
      }
    }
  }

  void _clear() {
    _timer?.cancel();
    _session = null;
    _source = null;
    _state = null;
  }

  void _dispose() {
    _offered = null;
    _clear();
    _events.close();
  }
}
