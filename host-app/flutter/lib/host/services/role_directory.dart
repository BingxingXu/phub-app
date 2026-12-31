import 'package:flutter/services.dart';

typedef _Row = Map<String, dynamic>;

/// Scoped to a single Business session. Only cache remote fields: always
/// overlay a fresh installed snapshot so local edits never leak across rows.
class RoleDirectory {
  final _rows = <String, _Row>{};
  final _seen = <String>{};
  String? _next;
  bool _pending = false;
  static final _validId = RegExp(r'^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$');

  Future<Map<String, dynamic>> handle(
    Map<String, Object?> args,
    bool signedIn,
    Future<Map> Function(Map<String, Object?>) call,
  ) async {
    if (_pending) throw PlatformException(code: 'busy');
    _pending = true;
    try {
      if (args['action'] != 'list') {
        final id = args['id'];
        if (!signedIn) throw PlatformException(code: 'unauthorized');
        final key = args['action'] == 'like' ? 'liked' : 'favorite';
        final row = _rows[id];
        if (row == null || args['enabled'] is! bool) {
          throw PlatformException(code: 'invalid');
        }
        final result = await call(args);
        if (result[key] != args['enabled']) {
          throw PlatformException(code: 'failed');
        }
        final patch = _reaction(result);
        row.addAll(patch);
        return patch;
      }
      final more = args['more'] == true;
      if (more && _next == null) throw PlatformException(code: 'invalid');
      final request = {...args}..remove('cursor');
      if (more) request['cursor'] = _next;
      final page = await call(request);
      final next = page['nextCursor'];
      if (next != null &&
          (next is! String ||
              !_validId.hasMatch(next) ||
              (more && _seen.contains(next)))) {
        throw PlatformException(code: 'failed');
      }
      final cards = (page['rows'] as List).cast<Map>();
      if (cards.length > 20) throw PlatformException(code: 'failed');
      final labels = {
        for (final item
            in (page['labels'] as List? ?? const []).whereType<Map>())
          item['target_id']: item,
      };
      final reactions = {
        for (final item
            in (page['reactions'] as List? ?? const []).whereType<Map>())
          item['id']: item,
      };
      final merged = <String, _Row>{if (more) ..._rows};
      for (final card in cards) {
        final id = card['id'];
        if (id is! String || !_validId.hasMatch(id)) {
          throw PlatformException(code: 'failed');
        }
        final metadata = labels[id];
        merged[id] = {
          ..._Row.from(card),
          'tags': _tags(card['tags'], metadata?['tags']),
          if (metadata?['category'] is String)
            'category': metadata!['category'],
          if (signedIn && reactions.containsKey(id))
            ..._reaction(reactions[id]!),
        };
      }
      final view = _roleDirectory({
        'rows': merged.values.toList(),
        'installedRows': page['installedRows'],
        'more': next != null,
        'partial': page['partial'],
      });
      _rows
        ..clear()
        ..addAll(merged);
      if (!more) _seen.clear();
      _next = next as String?;
      if (next != null) _seen.add(next);
      return view;
    } finally {
      _pending = false;
    }
  }

  static _Row _reaction(Map value) => {
    for (final k in ['liked', 'favorite'])
      if (value[k] is bool) k: value[k],
    if (value['likes'] is int && value['likes'] >= 0) 'likes': value['likes'],
  };

  static List<String> _tags(Object? base, Object? labels) {
    final seen = {
      '已下载',
      '未下载',
      '可更新',
      '有更新',
      'downloaded',
      'not downloaded',
      'update available',
    };
    final result = <String>[];
    for (final list in [base, labels].whereType<List>()) {
      for (final raw in list.whereType<String>().take(40)) {
        final tag = raw.trim().replaceFirst(RegExp(r'^#+'), '').trim();
        if (tag.isNotEmpty && seen.add(tag.toLowerCase())) result.add(tag);
      }
    }
    return result;
  }
}

/// Join the public catalog with records scoped to the signed-in user.
/// Only the local store can attest installation, revision and edit rights.
Map<String, dynamic> _roleDirectory(Map result) {
  final installed = <String, Map>{};
  for (final row
      in (result['installedRows'] as List? ?? const []).cast<Map>()) {
    final id = row['id'] as String;
    if (id.isEmpty || installed.containsKey(id)) {
      throw const FormatException('invalid_role');
    }
    installed[id] = row;
  }
  Map<String, dynamic> card(Map remote) {
    final id = remote['id'] as String;
    if (id.isEmpty || id.startsWith('local:')) {
      throw const FormatException('invalid_role');
    }
    final local = installed[id];
    final builtin = local?['builtin'] == true;
    final row = Map<String, dynamic>.from(remote)..remove('revision');
    if (local != null) row.remove('prompt');
    return {
      ...row,
      'local': local != null,
      'editable': local != null && !builtin && local['editable'] != false,
      'builtin': builtin,
      if (local != null)
        for (final key in ['name', 'prompt', 'greeting', 'revision'])
          if (local[key] != null) key: local[key],
    };
  }

  return {
    'rows': (result['rows'] as List).cast<Map>().map(card).toList(),
    'more': result['more'] == true,
    'partial': result['partial'] == true,
  };
}
