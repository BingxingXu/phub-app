import 'package:flutter/services.dart';

/// One owner at a time. A platform can return before a transfer or benchmark
/// stops, so cancellation keeps the lease until a status read confirms idle.
final class ModelTasks {
  static const mutations = {
    'download',
    'import',
    'refresh',
    'benchmark',
    'select',
    'delete',
    'cloud',
    'useLocal',
    'installModel',
    'installVision',
  };
  int _generation = 0;
  int _reads = 0;
  bool _starting = false;
  bool _working = false;

  bool get busy => _working || _starting;

  void clear() {
    _generation++;
    _starting = _working = false;
  }

  Future<Map> run(
    String action,
    Future<Map> Function() invoke, {
    Future<Map> Function()? readStatus,
  }) async {
    final read = action == 'read';
    if (!read && action != 'cancel' && !mutations.contains(action)) {
      return invoke();
    }
    if (mutations.contains(action)) {
      // The settings route may have stopped polling before a native job
      // finished. Never use an idle read to preempt an in-flight start.
      if (_working && !_starting && readStatus != null) {
        final previous = _generation;
        await run('read', readStatus);
        if (previous != _generation) throw PlatformException(code: 'cancelled');
      }
      if (busy) throw PlatformException(code: 'busy');
    }
    final generation = read ? _generation : ++_generation;
    final sequence = read ? ++_reads : 0;
    if (!read) _starting = true;
    try {
      final result = await invoke();
      if (generation != _generation || (read && sequence != _reads)) {
        throw PlatformException(code: 'cancelled');
      }
      final working = result['working'];
      if (working is bool && (!read || !_starting)) _working = working;
      return result;
    } finally {
      if (!read && generation == _generation) {
        _reads++;
        _starting = false;
      }
    }
  }
}
