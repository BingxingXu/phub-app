/// Native PHub playback, extension discovery and account-scoped analysis.
library;

import 'dart:async';

part 'src/extensions.dart';
part 'src/timeline.dart';
part 'src/player.dart';

typedef MediaMap = Map<String, dynamic>;

/// Implemented by a host that authenticates the enclosing account on every call.
/// No arbitrary source URLs or role prompts are accepted by the controller.
abstract interface class PhubMediaPlatform {
  Future<MediaMap> invoke(String action, Map<String, Object?> arguments);
}

class ProfileMediaPlatform implements PhubMediaPlatform {
  ProfileMediaPlatform(this._invoke);
  final Future<Map> Function(Map<String, Object?>) _invoke;

  @override
  Future<MediaMap> invoke(
    String action,
    Map<String, Object?> arguments,
  ) async => MediaMap.from(
    await _invoke({...arguments, 'page': 'profile.videos', 'action': action}),
  );
}

Iterable<Map> _rows(Object? value) =>
    value is List ? value.whereType<Map>() : const [];
List<String> _ids(Object? value) =>
    value is List ? List<String>.from(value) : const [];

String _required(String value) {
  if (value.trim().isEmpty) throw ArgumentError('Missing media identifier');
  return value;
}

class PhubMediaController {
  PhubMediaController(this._platform, {this.onCancelRequested});
  final PhubMediaPlatform _platform;

  /// Stop job-scoped inputs immediately. Native cancellation still waits for
  /// pending snapshots to confirm that the same job owns the video.
  final void Function(String id, String jobId)? onCancelRequested;
  bool _disposed = false;
  bool _v2 = false;
  bool get supportsSessions => _v2;
  late final player = MediaPlayer._(_send);

  /// Only present for an already-loaded player belonging to this account.
  /// The download candidate is a separate capability.
  MediaSource? get authorizedSource => player._offered;
  ExtensionRegistry _registry = ExtensionRegistry.fromSnapshot(const {});
  ExtensionRegistry get registry => _registry;
  List<AnalysisExtension> listExtensions() => _registry.extensions;

  final _progress = StreamController<AnalysisProgress>.broadcast();
  Stream<AnalysisProgress> get progress => _progress.stream;
  final _jobs = <String, String>{};
  final _pendingSnapshots = <Future<MediaMap>>{};
  int _issued = 0, _applied = 0;
  MediaMap _latest = const {};
  ({String id, String job, int index, bool preparing})? _pollTarget;
  int _compactPolls = 0;
  final _checkpoints = <String, Set<String>>{};
  final _prepared = <String>{};
  final _audioReady = <String>{};
  final _submissions = <String, Future<MediaMap>>{};
  final _queued = <String, Object>{};

  Future<MediaMap> _send(
    String action, [
    Map<String, Object?> args = const {},
  ]) async {
    if (_disposed) throw StateError('Media controller disposed');
    final result = await _platform.invoke(action, args);
    if (_disposed) throw StateError('Media controller disposed');
    return result;
  }

  Future<MediaMap> _snapshot(
    String action, [
    Map<String, Object?> args = const {},
  ]) {
    late final Future<MediaMap> pending;
    pending = _loadSnapshot(action, args).whenComplete(() {
      _pendingSnapshots.remove(pending);
    });
    _pendingSnapshots.add(pending);
    return pending;
  }

  Future<MediaMap> _loadSnapshot(
    String action,
    Map<String, Object?> args,
  ) async {
    final sequence = ++_issued;
    var result = await _send(action, args);
    if (args.containsKey('progressOnly') && result['videos'] is! List) {
      if (sequence < _applied) return _latest;
      if (result['error'] != null) return result;
      final delta = result['progress'];
      if (delta is Map) {
        final merged = _mergeProgress(sequence, delta);
        if (merged != null) return merged;
      }
      // A malformed or mismatched delta is never a completion signal.
      result = await _send('read');
    }
    if (result['videos'] is List) {
      // The bridge may finish calls in any order. Return the newest library
      // to the page too, while keeping action-specific replies with their caller.
      if (sequence < _applied) {
        return {
          ..._latest,
          if (action != 'read' && result['error'] != null)
            'error': result['error'],
          if (action == 'analyze' && result['jobId'] != null)
            'jobId': result['jobId'],
        };
      }
      final v2 = result['mediaVersion'] == 2;
      final registry = ExtensionRegistry.fromSnapshot(result);
      _applied = sequence;
      _latest = {...result}
        ..remove('jobId')
        ..remove('error');
      if (action == 'read' || !v2 || result.containsKey('authorizedSourceId')) {
        player._offer(v2 ? result['authorizedSourceId'] : null);
      }
      if (v2 != _v2 || !_registry._matches(registry)) _registry = registry;
      _v2 = v2;
      final id = args['id'];
      final submitted = action == 'analyze' ? result['jobId'] as String? : null;
      final previous = Map.of(_jobs);
      _jobs.clear();
      _checkpoints.clear();
      _prepared.clear();
      _audioReady.clear();
      void finish(String video, String job) {
        _progress.add(AnalysisProgress(video, job, false, '', -1, null));
      }

      for (final row in _rows(result['videos'])) {
        final video = row['id'] as String;
        if (row['prep']?['ready'] == true) _prepared.add(video);
        if (v2 && row['local'] == true && row['audioReusable'] == true) {
          _audioReady.add(video);
        }
        final stage = row['prep']?['stage'] as String?;
        final running =
            stage != null ||
            row['analyzing'] == true ||
            (row['active'] == true && row['local'] == true);
        final old = previous.remove(video);
        final started = id == video ? submitted : null;
        if (v2 && !running && result['analysisBusy'] != true) {
          final checkpoint = _registry._checkpoint(row);
          if (checkpoint != null &&
              (!checkpoint.contains(audioId) ||
                  result['pageDownloads'] != true ||
                  result['audioModel']?['installed'] == true)) {
            _checkpoints[video] = checkpoint;
          }
        }
        if (!running && old == null && started == null) continue;
        final job =
            row['jobId'] as String? ?? started ?? old ?? (v2 ? null : video);
        if (job == null || job.isEmpty) {
          if (old != null) finish(video, old);
          continue;
        }
        if (old != null && old != job) finish(video, old);
        if (running) _jobs[video] = job;
        final error = row['prep']?['error'] ?? row['error'];
        final percent = row['percent'];
        // Android and Windows keep the download's 100% during preparation.
        // A stage label may already contain its own native progress.
        final known =
            stage == null &&
            error == null &&
            percent is int &&
            percent >= 0 &&
            percent <= 100;
        _progress.add(
          AnalysisProgress(
            video,
            job,
            running,
            stage ?? row['state'] ?? '',
            known ? percent : -1,
            error,
          ),
        );
      }
      previous.forEach(finish);
      _selectPollTarget(result);
    }
    return result;
  }

  Future<MediaMap> read() => _snapshot('read');

  /// Automatic refresh only. A manual [read] always obtains the full library.
  /// A terminal job or a change of phase also returns a complete snapshot.
  Future<MediaMap> poll() {
    final target = _pollTarget;
    if (target == null || _compactPolls >= 9 || _pendingSnapshots.isNotEmpty) {
      return read();
    }
    return _snapshot('read', {
      'progressOnly': {
        'id': target.id,
        'jobId': target.job,
        'preparing': target.preparing,
      },
    });
  }

  void _selectPollTarget(MediaMap result) {
    _compactPolls = 0;
    _pollTarget = null;
    if (!_v2 ||
        result['supportsAnalysisProgress'] != true ||
        result['error'] != null ||
        result['audioModel']?['downloading'] == true ||
        result['speechModel']?['downloading'] == true ||
        _jobs.length != 1) {
      return;
    }
    final rows = result['videos'] as List;
    final id = _jobs.keys.single;
    final job = _jobs[id]!;
    int? index;
    for (var i = 0; i < rows.length; i++) {
      final row = rows[i];
      if (row is! Map || row['downloading'] == true) return;
      if (row['id'] == id) {
        if (index != null || row['local'] != true || row['jobId'] != job) {
          return;
        }
        index = i;
      } else if (row['active'] == true ||
          row['analyzing'] == true ||
          row['prep']?['stage'] != null) {
        return;
      }
    }
    if (index == null) return;
    final row = rows[index];
    final preparing = row['prep']?['stage'] is String;
    if (!preparing && row['analyzing'] != true) return;
    _pollTarget = (id: id, job: job, index: index, preparing: preparing);
  }

  MediaMap? _mergeProgress(int sequence, Map delta) {
    final target = _pollTarget;
    if (target == null ||
        delta['id'] != target.id ||
        delta['jobId'] != target.job ||
        _jobs[target.id] != target.job) {
      return null;
    }
    final stage = delta['stage'];
    final percent = delta['percent'];
    if (target.preparing) {
      if (stage is! String ||
          stage.isEmpty ||
          stage.length > 256 ||
          delta.containsKey('percent')) {
        return null;
      }
    } else if (delta.containsKey('stage') ||
        percent is! int ||
        percent < 0 ||
        percent >= 100) {
      return null;
    }
    // Copy references to unaffected rows. Never retain arbitrary reply fields,
    // and never mutate a snapshot a caller may still be rendering.
    final rows = List<Map>.of(
      (_latest['videos'] as List).cast<Map>(),
      growable: false,
    );
    final row = rows[target.index];
    if (row['id'] != target.id || row['jobId'] != target.job) return null;
    rows[target.index] = {
      ...row,
      if (target.preparing)
        'prep': {...row['prep'] as Map, 'stage': stage}
      else
        'percent': percent,
    };
    _applied = sequence;
    _compactPolls++;
    _latest = {..._latest, 'videos': rows};
    _progress.add(
      AnalysisProgress(
        target.id,
        target.job,
        true,
        stage ?? row['state'] ?? '',
        percent ?? -1,
        null,
      ),
    );
    return _latest;
  }

  /// Updates that return a full library participate in the same ordering as reads.
  Future<MediaMap> updateLibrary(String action, {String? id}) {
    if (const {'audioInstall', 'audioCancel'}.contains(action))
      return _snapshot(action);
    if (!const {
      'pause',
      'resume',
      'discard',
      'delete',
      'deletePrep',
      'analysis',
    }.contains(action)) {
      throw ArgumentError('Unknown library operation');
    }
    return _snapshot(action, {'id': _required(id ?? '')});
  }

  Future<MediaMap> download(String candidate, {bool? wifi}) => _snapshot(
    'download',
    {'id': MediaSource._checked(candidate), 'wifi': ?wifi},
  );
  Future<MediaMap> installExtension() => _snapshot('import');
  Future<MediaMap> uninstallExtension(AnalysisExtension extension) {
    if (extension.bundled) throw ArgumentError('Built-in extension');
    return _snapshot('uninstall', {'id': extension.digest});
  }

  /// v1 has a native player but no remotely addressable session. Commands
  /// remain unavailable there; callers never receive a synthetic handle.
  Future<MediaMap> open(MediaSource source, {WatchGrant? grant}) async {
    if (!_v2) {
      if (source.authorized) throw UnsupportedError('Authorized source');
      return _snapshot(grant == null ? 'play' : 'playPrepared', {
        ...source.arguments,
        ...?grant?.arguments,
      });
    }
    return player._open(source, grant);
  }

  bool canResume(String id, AnalysisPlan plan) {
    final saved = _checkpoints[id];
    return !_disposed &&
        plan._registry == _registry &&
        plan.runnable &&
        !plan.prepare &&
        saved != null &&
        saved.length == plan.selected.length &&
        saved.containsAll(plan.selected);
  }

  /// The only credential passed by the speech adapter is an ephemeral local
  /// mailbox. Neither the recognizer configuration nor its key is serialized.
  Future<MediaMap> analyze(
    String id,
    AnalysisPlan plan, {
    bool restart = true,
    String? destination,
    String? asrDir,
  }) {
    if (!plan.runnable || plan._registry != _registry) {
      throw StateError('Analysis selection unavailable or changed');
    }
    if (plan.reuseAudio && !_audioReady.contains(id)) {
      throw StateError('Audio analysis unavailable or changed');
    }
    if (_v2 && !restart && !canResume(id, plan)) {
      throw StateError('Analysis checkpoint unavailable or changed');
    }
    if (_v2 &&
        (plan._usesPreparation && !_prepared.contains(id) ||
            plan.prepare &&
                (_latest['prepSupported'] == false ||
                    _latest.containsKey('destination') &&
                        destination != _latest['destination']))) {
      throw StateError('Analysis inputs or destination changed');
    }
    // A pending read or import can replace a script, its grants or its inputs.
    if (_pendingSnapshots.isNotEmpty) {
      if (_submissions.containsKey(id) || _queued.containsKey(id)) {
        throw StateError('Analysis submission already pending');
      }
      final ticket = _queued[id] = Object();
      return Future.wait(_pendingSnapshots).then(
        (_) {
          if (_queued[id] != ticket) throw StateError('Analysis withdrawn');
          _queued.remove(id);
          return analyze(
            id,
            plan,
            restart: restart,
            destination: destination,
            asrDir: asrDir,
          );
        },
        onError: (Object error, StackTrace stack) {
          if (_queued[id] == ticket) _queued.remove(id);
          Error.throwWithStackTrace(error, stack);
        },
      );
    }
    final args = <String, Object?>{'id': _required(id)};
    if (plan.prepare) {
      args['destination'] = _required(destination ?? '');
      args['asrDir'] = _required(asrDir ?? '');
    }
    if (_v2) {
      final submission = _snapshot('analyze', {
        ...args,
        'selected': plan.selected.toList(),
        'selectedDigests': plan._digests,
        if (plan.reuseAudio) 'reuseAudio': true,
        'restart': restart,
      });
      _submissions[id] = submission;
      return submission.whenComplete(() {
        if (_submissions[id] == submission) _submissions.remove(id);
      });
    }
    return _snapshot(plan.prepare ? 'prepare' : 'redo', {
      ...args,
      'plugins': [
        for (final id in plan.selected)
          if (id != preparationId && id != audioId) _registry[id]!.digest,
      ],
      'sound': plan.selected.contains(audioId),
      if (!restart) 'continueAnalysis': true,
    });
  }

  Future<MediaMap> cancel(
    String id, {
    String? jobId,
    bool preparing = false,
    bool legacyPause = false,
  }) {
    if (!_v2) {
      return _snapshot(
        preparing
            ? 'cancelPrep'
            : legacyPause
            ? 'pause'
            : 'cancelAnalysis',
        {'id': id},
      );
    }
    if (jobId == null && !_jobs.containsKey(id) && _queued.remove(id) != null) {
      return Future.value({..._latest});
    }
    return _cancelJob(id, jobId ?? _jobs[id], _submissions[id]);
  }

  Future<MediaMap> _cancelJob(
    String id,
    String? observed,
    Future<MediaMap>? starting,
  ) async {
    // Pin the user's target before waiting. A newly started job on the same
    // download must not inherit the old job's cancel action.
    if (observed == null && starting != null) {
      final reply = await starting;
      observed = reply['jobId'] as String?;
    }
    if (observed != null && observed.isNotEmpty && _jobs[id] == observed) {
      onCancelRequested?.call(id, observed);
    }
    while (_pendingSnapshots.isNotEmpty) {
      await Future.wait(_pendingSnapshots);
    }
    if (!_v2 || observed == null || observed.isEmpty || _jobs[id] != observed) {
      throw StateError('Stale analysis job');
    }
    return _snapshot('cancel', {'id': id, 'jobId': observed});
  }

  Future<MediaMap> removeOutput(String id, String producer) =>
      !_v2 && producer == preparationId
      ? _snapshot('deletePrep', {'id': id})
      : _snapshot('removeTrack', {'id': id, 'producer': _required(producer)});

  Future<TrackList> listTracks(String id) async {
    if (!_v2) throw UnsupportedError('Track discovery');
    return TrackList._(id, await _send('listTracks', {'id': _required(id)}));
  }

  Future<List<TimelineEntry>> preview(
    MediaTrack track, {
    required int startMs,
    required int endMs,
    int limit = 32,
  }) async => (await previewPage(
    track,
    startMs: startMs,
    endMs: endMs,
    limit: limit,
  )).entries;

  /// Keep the same window and track when following [TrackPreviewPage.nextOffset].
  Future<TrackPreviewPage> previewPage(
    MediaTrack track, {
    required int startMs,
    required int endMs,
    int limit = 32,
    int offset = 0,
  }) async {
    if (!_v2) throw UnsupportedError('Track preview');
    RangeError.checkValueInInterval(limit, 1, 64, 'limit');
    RangeError.checkValueInInterval(offset, 0, 0x7fffffff, 'offset');
    RangeError.checkValueInInterval(startMs, 0, track.durationMs, 'startMs');
    RangeError.checkValueInInterval(
      endMs,
      startMs + 1,
      track.durationMs + 1,
      'endMs',
    );
    final response = await _send('preview', {
      'id': track.downloadId,
      'producer': track.producer,
      'digest': track.digest,
      'trackId': track.id,
      'startMs': startMs,
      'endMs': endMs,
      'limit': limit,
      'offset': offset,
    });
    final entries = _rows(response['entries'])
        .take(limit)
        .map((entry) => TimelineEntry._(entry, track, startMs, endMs))
        .toList(growable: false);
    for (var i = 1; i < entries.length; i++) {
      if (entries[i].availableAtMs < entries[i - 1].availableAtMs) {
        throw const FormatException('Out-of-order timeline preview');
      }
    }
    final next = response['nextOffset'];
    if (next != null &&
        (next is! int ||
            entries.isEmpty ||
            next != offset + entries.length ||
            next > 0x7fffffff)) {
      throw const FormatException('Invalid timeline continuation');
    }
    return TrackPreviewPage._(entries, next as int?);
  }

  /// Invalidate account-bound callbacks immediately. The native account
  /// owner releases its own window on sign-out.
  void dispose() {
    if (_disposed) return;
    _disposed = true;
    player._dispose();
    _jobs.clear();
    _pollTarget = null;
    _latest = const {};
    _checkpoints.clear();
    _prepared.clear();
    _audioReady.clear();
    _submissions.clear();
    _queued.clear();
    _progress.close();
  }
}
