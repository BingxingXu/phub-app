part of 'service_catalog.dart';

// Read legacy installed records only. New device services come from the market.
_Json _pinnedManifest(String raw, String pin, String retiredId) {
  final bytes = base64Decode(raw);
  _check(bytes.length <= 65536 && sha256.convert(bytes).toString() == pin);
  final manifest = _json(bytes);
  _check(
    manifest['serviceId'] == retiredId &&
        manifest['deviceProfileFile'] == 'device-profile.json' &&
        manifest['policy']['admission'] == 'public',
  );
  return manifest;
}

// Compare declarations before verifying payloads. A broken installation must
// not break a tie between two possible replacements. Never migrate grants.
_Json? _supersededDevice(
  List<_Json> rows,
  Map<_Json, _Driver> verified,
  String retiredId,
) {
  if (retiredId.isEmpty) return null;
  final old = rows.where((r) => r['id'] == retiredId).singleOrNull;
  if (old == null || !verified.containsKey(old)) return null;

  (String, String)? protocol(_Json row) {
    final m = row['manifest'];
    if (m is! _Json ||
        m['apiVersion'] != 1 ||
        m['files'] is! List ||
        m['deviceProfileFile'] is! String ||
        m['apiFile'] is! String) {
      return null;
    }
    final files = (m['files'] as List).whereType<_Json>();
    String? digest(String key) {
      final value = files
          .where((f) => f['path'] == m[key])
          .singleOrNull?['sha256'];
      return value is String ? value : null;
    }

    final api = digest('apiFile');
    final profile = digest('deviceProfileFile');
    return api == null || profile == null ? null : (api, profile);
  }

  final key = protocol(old);
  if (key == null) return null;
  final replacement = rows
      .where((r) => r['id'] != retiredId && protocol(r) == key)
      .singleOrNull;
  return replacement != null && verified.containsKey(replacement) ? old : null;
}
