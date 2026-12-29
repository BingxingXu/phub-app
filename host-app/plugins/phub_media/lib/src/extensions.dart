part of '../phub_media.dart';

const preparationId = 'builtin.preparation';
const audioId = 'builtin.audio';
const brightnessId = 'builtin.brightness';

class AnalysisExtension {
  AnalysisExtension._(this.id, Map row)
    : name = row['name'] as String? ?? id,
      version = row['version']?.toString() ?? '1',
      digest = row['digest'] as String? ?? row['id'] as String,
      bundled = row['bundled'] == true,
      enabled = row['enabled'] != false,
      grant = row['grant'] as String? ?? '',
      inputs = List.unmodifiable(_ids(row['inputs'])),
      requires = Set.unmodifiable({
        ..._ids(row['requires']),
        if (row['audio'] == true && id != audioId) audioId,
        if (_ids(row['inputs']).isNotEmpty && id != preparationId)
          preparationId,
      }),
      outputs = List.unmodifiable(_rows(row['outputs']).map(TrackSpec._));

  final String id, name, version, digest, grant;
  final bool bundled, enabled;
  final List<String> inputs;
  final Set<String> requires;
  final List<TrackSpec> outputs;

  bool _matches(AnalysisExtension other) {
    if (name != other.name ||
        version != other.version ||
        digest != other.digest ||
        grant != other.grant ||
        enabled != other.enabled ||
        bundled != other.bundled ||
        inputs.length != other.inputs.length ||
        outputs.length != other.outputs.length ||
        requires.length != other.requires.length ||
        !requires.containsAll(other.requires))
      return false;
    for (var i = 0; i < inputs.length; i++) {
      if (inputs[i] != other.inputs[i]) return false;
    }
    for (var i = 0; i < outputs.length; i++) {
      final a = outputs[i], b = other.outputs[i];
      if (a.id != b.id || a.kind != b.kind || a.name != b.name) return false;
    }
    return true;
  }
}

/// Immutable catalog for one host snapshot. UI selection uses stable IDs;
/// v2 also pins the digest of each selected third-party implementation.
class ExtensionRegistry {
  ExtensionRegistry.fromSnapshot(Map data) {
    final page = data['pageDownloads'] == true;
    final catalog = data['analysisExtensions'] is List;
    final rows = catalog
        ? _rows(data['analysisExtensions'])
        : [
            if (data.containsKey('prepSupported') &&
                (!page || _rows(data['videos']).any((v) => v['prep'] != null)))
              {
                'id': preparationId,
                'name': 'AI 备课',
                'bundled': true,
                'enabled': data['prepSupported'] == true,
                'grant': 'ASR + 大模型',
              },
            if (!page || data['audioModel'] != null)
              {'id': audioId, 'name': '声音分析', 'bundled': true, 'grant': '音轨'},
            ..._rows(data['hooks']),
          ];
    for (final row in rows) {
      final raw = _required(row['id'] as String);
      if (catalog &&
          data['mediaVersion'] == 2 &&
          row['bundled'] != true &&
          (row['digest'] is! String ||
              (row['digest'] as String).trim().isEmpty)) {
        continue;
      }
      final id =
          !catalog && row['bundled'] == true && !raw.startsWith('builtin.')
          ? brightnessId
          : raw;
      if (id.startsWith('builtin.') && row['bundled'] != true) continue;
      if (_byId.containsKey(id)) {
        throw const FormatException('Duplicate producer');
      }
      final ext = AnalysisExtension._(id, row);
      _byId[id] = ext;
      _aliases[ext.digest] = id;
      _aliases[raw] = id;
    }
  }
  final _byId = <String, AnalysisExtension>{};
  final _aliases = <String, String>{};
  List<AnalysisExtension> get extensions => List.unmodifiable(_byId.values);
  String canonical(String id) =>
      _byId.containsKey(id) ? id : _aliases[id] ?? id;
  AnalysisExtension? operator [](String id) => _byId[canonical(id)];

  // Polling a job must not invalidate a plan awaiting user approval. Compare
  // all permission and output metadata, not just the selected producer IDs.
  bool _matches(ExtensionRegistry other) =>
      _byId.length == other._byId.length &&
      _byId.entries.every(
        (entry) => other._byId[entry.key]?._matches(entry.value) == true,
      );

  // Journal entries use installed digests. Never reinterpret a missing digest
  // as a stable ID, or replace a removed dependency with a new selection.
  Set<String>? _checkpoint(Map row) {
    final pending = row['pendingAnalysis'];
    if (pending is! Map ||
        row['local'] != true ||
        row['downloading'] == true ||
        row['active'] == true ||
        row['prep']?['occupied'] == true) {
      return null;
    }
    final byId = pending['selected'] != null;
    final entries = byId ? pending['selected'] : pending['plugins'];
    if (entries is! List ||
        (pending['sound'] != null && pending['sound'] is! bool)) {
      return null;
    }
    final selected = <String>{};
    for (final value in entries) {
      if (value is! String) return null;
      final ext = this[value];
      if (ext == null || !selected.add(ext.id)) return null;
      if (!byId && ext.digest != value) return null;
      if (byId) {
        if (ext.id != value) return null;
        final pins = pending['selectedDigests'];
        if (!ext.bundled && (pins is! Map || pins[value] != ext.digest)) {
          return null;
        }
      }
    }
    if (pending['sound'] == true) selected.add(audioId);
    final reuse = pending['reuseAudio'] == true;
    if (pending.containsKey('reuseAudio') && pending['reuseAudio'] is! bool) {
      return null;
    }
    if (reuse && row['audioReusable'] != true) return null;
    final plan = configure(
      selected,
      prepared: row['prep']?['ready'] == true,
      audioReady: reuse,
    );
    if (!plan.runnable ||
        plan.prepare ||
        plan.reuseAudio != reuse ||
        plan.selected.length != selected.length) {
      return null;
    }
    return plan.selected;
  }

  /// Resolve prerequisites before consent. Completed AI tracks are reusable,
  /// so a local hook never silently re-runs a paid preparation.
  /// [audioReady] refers to reusable results for this video, not the model.
  /// Explicitly requesting audio always wins over an implicit dependency.
  AnalysisPlan configure(
    Iterable<String> requested, {
    bool prepared = false,
    bool audioReady = false,
  }) {
    final selected = <String>{}, visiting = <String>{}, missing = <String>{};
    void visit(String raw) {
      final id = canonical(raw);
      if (selected.contains(id)) return;
      final extension = _byId[id];
      if (extension == null || !visiting.add(id)) {
        missing.add(id);
        return;
      }
      if (!extension.enabled) missing.add(id);
      for (final dependency in extension.requires) {
        if (prepared && dependency == preparationId) continue;
        if (audioReady && dependency == audioId) continue;
        visit(dependency);
      }
      visiting.remove(id);
      selected.add(id);
    }

    for (final id in requested) {
      visit(id);
    }
    return AnalysisPlan._(
      this,
      Set.unmodifiable(selected),
      Set.unmodifiable(missing),
    );
  }
}

class AnalysisPlan {
  const AnalysisPlan._(this._registry, this.selected, this.unavailable);
  final ExtensionRegistry _registry;
  final Set<String> selected, unavailable;
  bool get prepare => selected.contains(preparationId);
  bool get reuseAudio =>
      !selected.contains(audioId) &&
      selected.any((id) => _registry[id]!.requires.contains(audioId));
  bool get _usesPreparation =>
      !prepare &&
      selected.any((id) => _registry[id]!.requires.contains(preparationId));
  Map<String, String> get _digests => {
    for (final id in selected)
      if (!_registry[id]!.bundled) id: _required(_registry[id]!.digest),
  };
  bool get runnable => selected.isNotEmpty && unavailable.isEmpty;
}

class AnalysisProgress {
  const AnalysisProgress(
    this.downloadId,
    this.jobId,
    this.running,
    this.stage,
    this.percent,
    this.error,
  );
  final String downloadId, jobId, stage;
  final bool running;
  final int percent;
  final String? error;
}
