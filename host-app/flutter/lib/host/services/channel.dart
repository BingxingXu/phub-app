import 'package:flutter/services.dart';

import 'capabilities.dart';
import 'session.dart';

class RecentGame {
  RecentGame(Map row)
    : entry = row['entryId'] as String,
      handle = row['handle'] as String,
      label = row['label'] as String?,
      progress = _progress(row['progress']),
      time = DateTime.fromMillisecondsSinceEpoch(row['time'] as int),
      steps = row['steps'] as int,
      finished = row['finished'] as bool;
  // Older hosts and ordinary apps have no game counters.
  static Map<String, int> _progress(Object? value) {
    if (value is! Map) return const {};
    if (value.containsKey('percent')) {
      final percent = value['percent'];
      if (value.length != 1 ||
          percent is! int ||
          percent < 0 ||
          percent > 100) {
        return const {};
      }
      return {'percent': percent};
    }
    if (value.containsKey('current') || value.containsKey('total')) {
      final current = value['current'];
      final total = value['total'];
      if (value.length != 2 ||
          current is! int ||
          total is! int ||
          current < 0 ||
          total < 1 ||
          total > 2147483647 ||
          current > total) {
        return const {};
      }
      return {'current': current, 'total': total};
    }
    return {
      for (final key in const [
        'level',
        'wave',
        'day',
        'turn',
        'score',
        'ended',
      ])
        if (value[key] case final int n
            when n >= (key == 'score' ? 0 : 1) &&
                n <= (key == 'ended' ? 1 : 2147483647))
          key: n,
    };
  }

  final Map<String, int> progress;
  final String entry, handle;
  final String? label;
  final DateTime time;
  final int steps;
  final bool finished;
}

class HostEntry {
  HostEntry.decode(Map data)
    : downloadId = data['downloadId'] as String?,
      bytes = data['bytes'] as int? ?? 0,
      id = data['entryId'] as String,
      title = data['title'] as String,
      icon = data['iconKey'] as String,
      runtime = data['runtime'] as String,
      description = data['description'] as String,
      available = data['available'] as bool,
      reason = data['reason'] as String?,
      mediaConsent = data['mediaConsent'] == true,
      origins = data['mediaConsent'] == true
          ? [
              ...List<String>.from(
                data['origins'] ?? const [],
              ).map(NetworkGrant._origin),
              ...List<String>.from(data['mediaDomains'] ?? const []).map((
                domain,
              ) {
                if (!RegExp(
                  r'^\*\.[a-z0-9-]+(?:\.[a-z0-9-]+)+$',
                ).hasMatch(domain)) {
                  throw const FormatException();
                }
                return domain;
              }),
            ]
          : const [],
      capabilities = HostCapabilities.decode(data);
  final bool mediaConsent;
  final List<String> origins;

  final String? downloadId;
  final int bytes;
  final String id, title, icon, runtime, description;
  final bool available;
  final HostCapabilities capabilities;
  final String? reason;
}

class NetworkGrant {
  NetworkGrant.decode(Map data)
    : id = data['grantId'] as String,
      appId = data['appId'] as String,
      appName = data['appName'] as String,
      group = data['group'] as String,
      preview = data['preview'] as bool,
      persist = data['persist'] as bool,
      origins = List<String>.from(data['origins']).map(_origin).toList();

  final String id, appId, appName, group;
  final bool preview, persist;
  final List<String> origins;

  // Never display a path, URL parameters, or credentials on this surface.
  static String _origin(String raw) {
    final uri = Uri.tryParse(raw.contains('://') ? raw : 'https://$raw');
    if (uri == null ||
        !{'https', 'http'}.contains(uri.scheme) ||
        uri.host.isEmpty ||
        uri.userInfo.isNotEmpty ||
        uri.hasQuery ||
        uri.hasFragment ||
        (uri.path.isNotEmpty && uri.path != '/')) {
      throw const FormatException();
    }
    return uri.origin;
  }
}

/// The native host resolves identity, content, permissions and runtime.
/// The client only sends opaque handles it received from that host.
class HostChannel {
  const HostChannel({this.confirmMedia});
  final Future<String?> Function(HostEntry)? confirmMedia;

  static const _commands = MethodChannel('phub/host/v1');
  static const _events = EventChannel('phub/host/events/v1');

  Stream<HostSession> get events =>
      _events.receiveBroadcastStream().map(HostSession.decode);

  Future<List<HostEntry>> catalog() async {
    final data = await _commands.invokeListMethod<Map>('catalog');
    if (data == null) throw const FormatException();
    final entries = <String, HostEntry>{};
    for (final map in data) {
      final entry = HostEntry.decode(map);
      entries[entry.id] = entry;
    }
    return entries.values.toList();
  }

  Future<List<HostSession>> snapshot() async {
    final data = await _commands.invokeListMethod<Map>('snapshot');
    if (data == null) throw const FormatException();
    return data.map(HostSession.decode).toList();
  }

  Future<List<NetworkGrant>> grants() async {
    final rows = await _commands.invokeListMethod<Map>('grants');
    if (rows == null) throw const FormatException();
    return rows.map(NetworkGrant.decode).toList();
  }

  Future<bool> revoke(String grantId) async =>
      await _commands.invokeMethod<bool>('revoke', {'grantId': grantId}) ==
      true;

  Future<List<RecentGame>> recent({int offset = 0, int? limit}) async {
    final rows = await _commands.invokeListMethod<Map>(
      'recent',
      limit == null ? null : {'offset': offset, 'limit': limit},
    );
    return [for (final row in rows ?? const <Map>[]) RecentGame(row)];
  }

  Future<void> openRecent(
    String handle,
    String request, {
    String? entryId,
  }) async {
    await _commands.invokeMethod<Object?>('openRecent', {
      'handle': handle,
      'requestId': request,
    });
  }

  Future<String> replay(String handle) async =>
      (await _commands.invokeMethod<String>('readReplay', {'handle': handle}))!;

  Future<void> hideRecent(String handle) =>
      _commands.invokeMethod('hideRecent', {'handle': handle});

  Future<void> back() => _commands.invokeMethod('back');

  Future<void> open(String entryId, String requestId) async {
    String? mediaScope;
    if (confirmMedia != null) {
      final entry = (await catalog())
          .where((item) => item.id == entryId)
          .firstOrNull;
      if (entry?.mediaConsent == true) {
        if (entry!.origins.isEmpty) {
          throw PlatformException(code: 'unavailable');
        }
        mediaScope = await confirmMedia!(entry);
        if (mediaScope == null) throw PlatformException(code: 'cancelled');
      }
    }
    final response = await _commands.invokeMapMethod<String, Object?>('open', {
      'mediaScope': ?mediaScope,
      'entryId': entryId,
      'requestId': requestId,
    });
    // Acknowledgement only: wait for native events before showing readiness.
    if (response case {
      'sessionId': String _,
      'generation': int _,
      'reused': bool _,
    }) {
      return;
    }
    throw const FormatException();
  }

  Future<void> focus(HostSession session) => _control('focus', session);
  Future<void> close(HostSession session) => _control('close', session);

  Future<void> _control(String action, HostSession session) async {
    final ok = await _commands.invokeMethod<bool>(action, {
      'sessionId': session.sessionId,
      'generation': session.generation,
    });
    if (ok != true) throw PlatformException(code: 'stale_session');
  }
}
