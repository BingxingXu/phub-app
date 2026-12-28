/// Versions are supplied by the native host, never inferred from the runtime.
/// Legacy entries may omit all four fields and retain their basic features.
class HostCapabilities {
  HostCapabilities.decode(Map data)
    : versions = Map<String, Object?>.from(data['capabilities'] ?? const {}),
      required = Set<String>.from(data['required'] ?? const []),
      optional = Set<String>.from(data['optional'] ?? const []),
      reasons = Map<String, String>.from(data['missingReasons'] ?? const {});

  final Map<String, Object?> versions;
  final Set<String> required;
  final Set<String> optional;
  final Map<String, String> reasons;

  static const _labels = {
    'networkGroups': '网络域组授权',
    'securePersistence': '安全保存登录状态',
    'mediaHeaders': '媒体请求头',
    'backupSources': '备用播放源',
    'splitTracks': '音视频分轨',
  };

  bool _supports(String key) {
    final version = versions[key];
    return version is int && version == 1;
  }

  String? message({
    required bool necessary,
    HostCapabilities? session,
    String Function(String)? translate,
  }) {
    String tr(String source) => translate?.call(source) ?? source;
    final needs = {...required, ...?session?.required};
    final features = necessary
        ? needs
        : ({...optional, ...?session?.optional}..removeAll(needs));
    final effective = session ?? this;
    final missing = <String>[];
    for (final key in features) {
      if (effective._supports(key)) continue;
      final name = tr(_labels[key] ?? '所需功能');
      final reason = effective.reasons[key] ?? reasons[key];
      missing.add(
        reason != null &&
                reason.isNotEmpty &&
                !RegExp(r'[:/=?@\r\n]').hasMatch(reason)
            ? tr(
                '{0}（{1}）',
              ).replaceFirst('{0}', name).replaceFirst('{1}', reason)
            : name,
      );
    }
    if (missing.isEmpty) return null;
    final template = necessary ? '无法打开，当前不支持{0}' : '不支持{0}，可使用基础功能';
    return tr(template).replaceFirst('{0}', missing.join(tr('、')));
  }
}
