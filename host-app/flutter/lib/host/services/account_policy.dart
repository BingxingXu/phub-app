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
  void reset() => _grants.clear();

  Future<Map<String, dynamic>> invoke(
    String owner,
    bool signedIn,
    Map<String, Object?> args,
    Future<Map> Function(Map<String, Object?>) send,
  ) async {
    final page = args['page'], action = args['action'];
    Never invalid() => throw PlatformException(code: 'invalid');
    if (page == 'profile.auth' && !signedIn) {
      throw PlatformException(code: 'unauthorized');
    }
    if (page == 'login' && signedIn) {
      throw PlatformException(code: 'unavailable');
    }
    if (!_busy.add(owner)) throw PlatformException(code: 'busy');
    try {
      final request = <String, Object?>{'page': page, 'action': action};
      if (page == 'login') {
        if (!const {
          'read',
          'password',
          'google',
          'signup',
          'recover',
        }.contains(action)) {
          invalid();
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
        if (args['enabled'] is! bool) invalid();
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
      if (snapshot) reset();
      final result = Map<String, dynamic>.from(await send(request));
      if (snapshot) {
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
    } finally {
      _busy.remove(owner);
    }
  }
}
