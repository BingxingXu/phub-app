/// Join the public catalog with records scoped to the signed-in user.
/// Only the local store can attest installation, revision and edit rights.
Map<String, dynamic> roleDirectory(Map result) {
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
