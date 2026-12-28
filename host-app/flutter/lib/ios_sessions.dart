import 'package:flutter/services.dart';

import 'runner.dart';

const _runtime = MethodChannel('phub/ios-runtime/v1');

/// The native catalog contains only resources staged in this signed build.
Future<List<Session>> iosSessions() async {
  final entries = await _runtime.invokeListMethod<String>('catalog') ?? [];
  final sessions = <String, _IosSession>{};
  for (final app in MiniApp.values) {
    if (!entries.contains(app.id)) continue;
    final media = app.media
        ? await _runtime.invokeMapMethod<String, Object>('mediaFeatures', {
            'id': app.id,
          })
        : null;
    if (app.media && media == null) continue;
    sessions[app.id] = _IosSession(app, catalogMedia: media ?? const {});
  }
  _runtime.setMethodCallHandler((call) async {
    if (call.method != 'state' || call.arguments is! Map) return;
    final state = call.arguments as Map;
    sessions[state['id']]?.apply(state);
  });
  final snapshot = await _runtime.invokeListMethod<Map>('snapshot') ?? [];
  for (final state in snapshot) {
    sessions[state['id']]?.apply(state);
  }
  return sessions.values.toList();
}

class _IosSession extends Session {
  _IosSession(super.app, {super.catalogMedia});

  int _seq = 0;
  bool _running = false;
  @override
  bool get embedded => true;
  @override
  bool get running => _running;

  void apply(Map state) {
    final sequence = state['seq'];
    if (sequence is! int || sequence <= _seq) return;
    _seq = sequence;
    _running = state['running'] == true;
    firstScreen = _running && state['firstScreen'] == true;
    starting = false;
    error = state['failed'] == true ? '运行器已停止' : null;
    notifyListeners();
  }

  @override
  Future<void> open() async {
    if (starting) return;
    if (_running) {
      final state = await _runtime.invokeMethod<Map>('focus', {
        'id': app.id,
        'seq': _seq,
      });
      if (state != null) apply(state);
      return;
    }
    starting = true;
    error = null;
    notifyListeners();
    try {
      final state = await _runtime.invokeMethod<Map>('open', {'id': app.id});
      if (state != null) apply(state);
    } on PlatformException catch (e) {
      error = '暂时无法启动 (${e.code})';
    } finally {
      starting = false;
      notifyListeners();
    }
  }

  @override
  Future<void> close() async {
    if (!_running) return;
    await _runtime.invokeMethod<void>('close', {'id': app.id, 'seq': _seq});
  }
}
