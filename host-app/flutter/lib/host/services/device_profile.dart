// Only consider characteristics under the declared service. An advertised
// name or a matching UUID on a different service cannot establish identity.
bool matchesGatt(Map profile, Object? services) {
  String? uuid(Object? id) =>
      id is String && id.isNotEmpty ? id.toLowerCase() : null;
  final expected = uuid(profile['serviceUuid']);
  if (expected == null || services is! List) return false;
  final service = services
      .whereType<Map>()
      .where((s) => uuid(s['uuid']) == expected)
      .firstOrNull;
  final chars = service?['characteristics'];
  if (chars is! List) return false;
  bool supports(String key, int mask) {
    final id = uuid(profile[key]);
    if (id == null) return false;
    final properties = chars
        .whereType<Map>()
        .where((item) => uuid(item['uuid']) == id)
        .firstOrNull?['properties'];
    return properties is int &&
        properties >= 0 &&
        properties <= 255 &&
        properties & mask != 0;
  }

  return supports('writeUuid', 0x04 | 0x08) &&
      supports('notifyUuid', 0x10 | 0x20) &&
      (profile['readUuid'] == null || supports('readUuid', 0x02));
}

List<Map> matchingDevices(Map probe) {
  final profiles = probe['profiles'], model = probe['model'];
  if (probe['verified'] != true ||
      profiles is! List ||
      model is! String ||
      model.isEmpty) {
    return [];
  }
  return [
    for (final profile in profiles.whereType<Map>())
      if (profile['id'] is String &&
          profile['model'] == model &&
          matchesGatt(profile, probe['services']))
        {
          for (final key in ['id', 'title', 'version']) key: profile[key],
        },
  ];
}
