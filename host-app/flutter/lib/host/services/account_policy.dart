import 'package:flutter/services.dart';

const preferenceChoices = {
  'profile.language': ['', 'zh', 'en'],
  'profile.appearance': ['auto', 'light', 'dark'],
};

String hostPreference(String page, Object? value) {
  final options = preferenceChoices[page]!;
  return value is String && options.contains(value) ? value : options.first;
}

bool validEmail(String value) =>
    value.length <= 320 &&
    RegExp(r'^[^@\s]+@[^@\s]+\.[^@\s]+$').hasMatch(value);

class AccountPolicy {
  final _grants = <(String, String, String)>{};
  final _busy = <String>{};
  int _generation = 0;
  String? _googleOwner, _marketOwner;
  void reset() {
    _generation++;
    _googleOwner = _marketOwner = null;
    _grants.clear();
  }

  Future<Map<String, dynamic>> invoke(
    String owner,
    bool signedIn,
    Map<String, Object?> args,
    Future<Map> Function(Map<String, Object?>) send,
  ) async {
    final page = args['page'], action = args['action'];
    Never invalid() => throw PlatformException(code: 'invalid');
    if (!const {
      'login',
      'profile.account',
      'profile.auth',
      'profile.profile',
      'profile.redeem',
    }.contains(page)) {
      throw PlatformException(code: 'unavailable');
    }
    if (page != 'login' && page != 'profile.account' && !signedIn) {
      throw PlatformException(code: 'unauthorized');
    }
    if (page == 'login' && signedIn) {
      throw PlatformException(code: 'unavailable');
    }
    // Cached and live reads may overlap. Never replay a mutation on expiry.
    final exclusive =
        page == 'login' ||
        page == 'profile.auth' ||
        (action != 'read' && action != 'cached');
    if (exclusive && !_busy.add(owner)) throw PlatformException(code: 'busy');
    final generation = _generation;
    try {
      final request = <String, Object?>{'page': page, 'action': action};
      String field(String key, int max, {bool empty = false}) {
        final value = args[key];
        if (value is! String ||
            value.trim().length > max ||
            (!empty && value.trim().isEmpty)) {
          invalid();
        }
        return value.trim();
      }

      if (page == 'profile.account') {
        if (action != 'read') invalid();
      } else if (page == 'profile.profile') {
        if (action == 'save') {
          if (args['selection'] != null && args['remove'] == true) invalid();
          request.addAll({
            'name': field('name', 40, empty: true),
            'bio': field('bio', 200, empty: true),
            'version': field('version', 128),
            if (args['selection'] != null) 'selection': field('selection', 128),
            if (args['remove'] == true) 'remove': true,
          });
        } else if (!const {'read', 'cached', 'pick'}.contains(action)) {
          invalid();
        }
      } else if (page == 'profile.redeem') {
        if (action == 'redeem') {
          request['code'] = field('code', 128);
        } else if (action != 'read' && action != 'cached') {
          invalid();
        }
      } else if (page == 'login') {
        if (!const {
          'read',
          'password',
          'google',
          'signup',
          'recover',
        }.contains(action)) {
          invalid();
        }
        if (action == 'read') _googleOwner = null;
        if (action == 'google' && _googleOwner != owner) {
          throw PlatformException(code: 'google_unavailable');
        }
        if (action == 'password' || action == 'signup' || action == 'recover') {
          final email = args['email'];
          if (email is! String || !validEmail(email.trim())) invalid();
          request['email'] = email.trim();
          if (action != 'recover') {
            final password = args['password'];
            if (password is! String ||
                password.isEmpty ||
                password.length > 4096) {
              invalid();
            }
            request['password'] = password;
          }
        }
        if (action == 'password' || action == 'google') {
          for (final key in ['resumeScan', 'resumeMarket']) {
            if (args[key] == true) request[key] = true;
          }
        }
      } else if (action == 'marketLogin') {
        if (_marketOwner != owner || args['enabled'] is! bool) invalid();
        request['enabled'] = args['enabled'];
      } else if (action == 'revoke') {
        final id = args['appId'], permission = args['permission'];
        if (id is! String ||
            permission is! String ||
            !_grants.contains((owner, id, permission))) {
          invalid();
        }
        request.addAll({'appId': id, 'permission': permission});
      } else if (action != 'read') {
        invalid();
      }
      final snapshot = page == 'profile.auth' && action != 'marketLogin';
      if (snapshot) {
        _grants.clear();
        _marketOwner = null;
      }
      var result = Map<String, dynamic>.from(await send(request));
      if (generation != _generation) {
        throw PlatformException(code: 'account_changed');
      }
      if (page == 'login' && action == 'read' && result['google'] == true) {
        _googleOwner = owner;
      }
      if (snapshot && action == 'revoke' && !result.containsKey('grants')) {
        if (result['ok'] != true) throw PlatformException(code: 'failed');
        // Only refresh the read. Never repeat a committed revocation.
        result = Map<String, dynamic>.from(
          await send({'page': page, 'action': 'read'}),
        );
      }
      if (generation != _generation) {
        throw PlatformException(code: 'account_changed');
      }
      if (snapshot) {
        if (result['grants'] is! List) throw PlatformException(code: 'failed');
        if (result['marketLogin'] is bool) _marketOwner = owner;
        final rows = <Map<String, Object>>[];
        for (final row
            in (result['grants'] as List? ?? const []).whereType<Map>()) {
          final id = row['appId'], granted = row['granted'];
          if (id is! String || id.isEmpty || granted is! List) continue;
          final scopes = granted
              .whereType<String>()
              .where(
                const {
                  'auth_base',
                  'auth_user',
                  'auth_phone',
                  'auth_email',
                  'auth_union',
                }.contains,
              )
              .toSet();
          if (scopes.isEmpty) continue;
          for (final permission in scopes) {
            _grants.add((owner, id, permission));
          }
          rows.add({
            'appId': id,
            'name': row['name'] is String ? row['name'] as String : id,
            'granted': scopes.toList(),
          });
        }
        result['grants'] = rows;
      }
      return result;
    } on PlatformException catch (error) {
      if (generation == _generation &&
          const {
            'unauthorized',
            'account_changed',
            'session_expired',
          }.contains(error.code)) {
        reset();
      }
      rethrow;
    } finally {
      if (exclusive) _busy.remove(owner);
    }
  }
}
