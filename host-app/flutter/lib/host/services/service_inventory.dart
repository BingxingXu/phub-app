// Group a retired driver only when a single installed protocol is identical.
// Never transfer a binding or a grant to its replacement.
List<Map> serviceInventory(List<Map> rows) {
  final retired = rows.where((r) => r['retired'] == true).toList();
  final old = retired.length == 1 ? retired.single : null;
  final matches =
      old == null ||
          old['device'] != true ||
          old['apiVersion'] is! int ||
          ![
            'apiDigest',
            'profileDigest',
          ].every((k) => old[k] is String && (old[k] as String).isNotEmpty)
      ? const <Map>[]
      : rows
            .where(
              (r) =>
                  r['device'] == true &&
                  r['id'] != old['id'] &&
                  [
                    'apiVersion',
                    'apiDigest',
                    'profileDigest',
                  ].every((key) => r[key] == old[key]),
            )
            .toList();
  final replacement = matches.length == 1 ? matches.single : null;
  return [
    for (final row in rows)
      if (replacement == null || row != old)
        {
          ...row,
          if (row == replacement) ...{
            'legacyId': old!['id'],
            'legacyVersion': old['version'],
          },
          if (row['device'] is bool && (row['description'] ?? '') == '')
            'description': row['device'] == true
                ? '蓝牙设备服务，配对后供已授权的小程序调用。'
                : '供已授权的小程序调用的本地服务。',
        },
  ];
}
