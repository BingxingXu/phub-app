import 'dart:convert';
import 'dart:io';

/// Bundled UI descriptors never grant methods. Only native sessions supply
/// the current action list, and the native owner rechecks each invocation.
class ServicePresentation {
  static List<ServicePresentation> all = [];
  static final _empty = ServicePresentation(const {});
  static List<ServicePresentation> get choices => all.isEmpty ? [_empty] : all;
  static ServicePresentation forId(Object? id) {
    if (id == null && all.length == 1) return all.single;
    return all.firstWhere(
      (row) => row.fields['id'] == id,
      orElse: () => _empty,
    );
  }

  final Map<String, dynamic> fields;
  ServicePresentation(this.fields);

  Map<String, dynamic> localized(bool english) {
    final translations = fields['en'];
    if (!english || translations is! Map) return fields;
    // A translation must never select another field, command or range.
    return {
      ...fields,
      for (final key in [
        'title',
        'unit',
        'description',
        'readDescription',
        'valueText',
      ])
        if (translations[key] is String) key: translations[key],
      for (final key in ['labels', 'notices'])
        if (translations[key] is Map)
          key: {
            if (fields[key] is Map) ...fields[key] as Map,
            for (final entry in (translations[key] as Map).entries)
              if (entry.value is String &&
                  (entry.value as String).trim().isNotEmpty)
                entry.key: entry.value,
          },
    };
  }

  static Map<String, dynamic>? dependency;
  static Future<void> load(Directory directory) async {
    Future<Object?> read(String name) async {
      final file = File('${directory.path}/$name.json');
      try {
        if (await FileSystemEntity.type(file.path, followLinks: false) ==
                FileSystemEntityType.file &&
            await file.length() <= 65536) {
          return jsonDecode(await file.readAsString());
        }
      } on FormatException {
        return null;
      } on FileSystemException {
        return null;
      }
      return null;
    }

    final rows = await read('services');
    all = [
      if (rows is List)
        for (final row in rows.whereType<Map<String, dynamic>>())
          if (row['profile'] == 'counter' && row['id'] is String)
            ServicePresentation(row),
    ];
    final bindings = await read('service-dependencies');
    dependency = bindings is Map<String, dynamic> ? bindings : null;
  }
}
