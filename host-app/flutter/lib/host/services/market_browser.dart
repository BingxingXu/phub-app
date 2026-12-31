import 'package:flutter/services.dart';

typedef MarketDialog = Future<Map<String, dynamic>> Function(String tab);

/// A browser can choose a catalog entry, never a URL, executable or ticket.
class MarketBrowser {
  static const _tabs = {'roles', 'apps', 'devices'};
  static final _role = RegExp(r'^[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}$');
  static final _id = RegExp(r'^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$');
  static final _version = RegExp(
    r'^1\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})$',
  );
  bool _busy = false;

  Future<Map<String, dynamic>> open(
    String tab,
    bool signedIn,
    MarketDialog show,
  ) async {
    if (_busy) throw PlatformException(code: 'busy');
    if (tab != 'resume' && !_tabs.contains(tab)) {
      throw PlatformException(code: 'invalid');
    }
    _busy = true;
    try {
      for (var attempt = 0; attempt < 2; attempt++) {
        final result = await show(tab);
        if (result.isEmpty) return {};
        final current = result['tab'];
        if (current != null && !_tabs.contains(current)) {
          throw PlatformException(code: 'invalid');
        }
        final action = result['action'];
        if (action == 'loginDisabled') return {'action': 'loginDisabled'};
        if (action == 'renew' || action == 'login') {
          if (current is! String || result.length != 2) {
            throw PlatformException(code: 'invalid');
          }
          if (!signedIn) return {'action': 'login', 'tab': current};
          tab = current;
          continue;
        }
        final id = result['id'],
            kind = result['kind'],
            version = result['version'];
        if (action != 'install' ||
            result.keys.any(
              (k) =>
                  !const {'action', 'tab', 'id', 'kind', 'version'}.contains(k),
            ) ||
            !const {'app', 'role', 'service'}.contains(kind) ||
            id is! String ||
            !(kind == 'role' ? _role : _id).hasMatch(id) ||
            (result.containsKey('version') &&
                (kind != 'service' ||
                    version is! String ||
                    !_version.hasMatch(version)))) {
          throw PlatformException(code: 'invalid');
        }
        if (kind != 'app' && !signedIn) {
          throw PlatformException(code: 'unauthorized');
        }
        return result;
      }
      throw PlatformException(code: 'unauthorized');
    } finally {
      _busy = false;
    }
  }
}
