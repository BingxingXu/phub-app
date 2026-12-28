import 'dart:async';

import 'package:flutter/services.dart';

typedef VideoArguments = Map<String, Object?>;

/// Lives with the account, independently of the settings route. Transfers
/// remain owned by the native player. Never retain source URLs or cookies.
class VideoQueue {
  VideoQueue(this._invoke);
  final Future<Map> Function(VideoArguments) _invoke;
  final _planned = <String, VideoArguments>{};
  Future<void> _tail = Future.value();
  Timer? _timer;
  bool _closed = false;

  void close() {
    _closed = true;
    _timer?.cancel();
    _planned.clear();
  }

  Future<Map<String, dynamic>> call(VideoArguments args) {
    final result = _tail.then((_) => _handle(args));
    _tail = result.then<void>((_) {}, onError: (Object _) {});
    return result;
  }

  Future<Map<String, dynamic>> _send(VideoArguments args) async {
    if (_closed) throw PlatformException(code: 'account_changed');
    final reply = await _invoke({'page': 'profile.videos', ...args});
    if (_closed) throw PlatformException(code: 'account_changed');
    return Map<String, dynamic>.from(reply);
  }

  Future<void> _tick() async {
    try {
      await call({'action': 'read'});
    } on PlatformException {
      // A temporary player error must not cancel other approved tasks.
    }
  }

  Future<Map<String, dynamic>> _handle(VideoArguments args) async {
    _timer?.cancel();
    var poll = true;
    final request = {...args};
    final plan = request.remove('afterDownload') as VideoArguments?;
    final action = request['action'];
    final key = request['id'] as String?;
    try {
      if (action == 'dropPlan') {
        _planned.remove(key);
        request['action'] = 'read';
      }
      var data = await _send(request);
      if (data['pageDownloads'] != true || data['error'] != null) return data;
      if (key != null) {
        if (action == 'download' && plan != null) {
          _planned[key] = {
            'charge': plan['charge'] == true,
            'sound': plan['sound'] == true,
            'plugins': List<String>.of(plan['plugins'] as List<String>),
          };
        } else if (const {
          'discard',
          'delete',
          'redo',
          'analysis',
          'cancelAnalysis',
        }.contains(action)) {
          _planned.remove(key);
        }
      }
      if (_planned.isEmpty) return data;
      final rows = {
        for (final row in (data['videos'] as List).cast<Map>()) row['id']: row,
      };
      final hooks = (data['hooks'] as List)
          .cast<Map>()
          .map((h) => h['id'])
          .toSet();
      _planned.removeWhere((id, options) {
        final row = rows[id];
        return row == null ||
            row['analysis'] == true ||
            row['analyzing'] == true ||
            row['pendingAnalysis'] != null ||
            (options['sound'] == true &&
                data['audioModel']?['installed'] != true) ||
            !hooks.containsAll(options['plugins'] as List<String>);
      });
      if (action == 'read' && data['analysisBusy'] == false) {
        final next = _planned.keys
            .where(
              (id) =>
                  rows[id]?['local'] == true &&
                  (_planned[id]?['charge'] != true || data['onPower'] == true),
            )
            .firstOrNull;
        if (next != null) {
          // Consume once. A failed analysis can be retried manually.
          final options = _planned.remove(next)!;
          try {
            data = await _send({
              'action': 'redo',
              'id': next,
              'plugins': options['plugins'],
              'sound': options['sound'],
            });
          } on PlatformException catch (error) {
            if (_closed) rethrow;
            if (error.code == 'busy') {
              _planned[next] = options;
            } else {
              data['error'] = '自动分析未能启动，请在视频详情中重试';
            }
          }
        }
      }
      // Paused and failed transfers require an explicit resume.
      poll = _planned.keys.any(
        (id) => rows[id]?['local'] == true || rows[id]?['active'] == true,
      );
      data['videos'] = [
        for (final row in (data['videos'] as List).cast<Map>())
          if (_planned.containsKey(row['id']))
            {
              ...row,
              'afterDownload': true,
              'waitingPower':
                  _planned[row['id']]?['charge'] == true &&
                  data['onPower'] != true,
            }
          else
            row,
      ];
      return data;
    } finally {
      if (!_closed && poll && _planned.isNotEmpty) {
        _timer = Timer(const Duration(seconds: 2), _tick);
      }
    }
  }
}
