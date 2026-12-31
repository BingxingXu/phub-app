import 'dart:async';

import 'package:flutter/services.dart';
import 'package:phub_media/phub_media.dart';

import 'chat_ffi.dart' show videoCheckpoint;
import 'speech_api.dart';
import 'video_asr.dart';

typedef VideoArguments = Map<String, Object?>;

/// Lives with the account, independently of the settings route. The native
/// player owns downloads, v2 analysis scheduling and all media data.
class VideoQueue {
  VideoQueue(this._invoke);
  final Future<Map> Function(VideoArguments) _invoke;
  late final media = PhubMediaController(
    ProfileMediaPlatform(call),
    onCancelRequested: withdrawPreparation,
  );
  final _planned = <String, VideoArguments>{};
  Future<void> _tail = Future.value();
  Timer? _timer;
  bool _closed = false;
  VideoAsr? _asr;
  String? _preparing;
  String? _preparingJob;
  bool _submitting = false;

  void _release() {
    _asr?.close();
    _asr = null;
    _preparing = null;
    _preparingJob = null;
  }

  void close() {
    _closed = true;
    _timer?.cancel();
    _planned.clear();
    _release();
    media.dispose();
  }

  Future<MediaMap> analyze(
    String id,
    AnalysisPlan plan, {
    required bool restart,
    required SpeechPreferences speech,
    String? destination,
    SpeechConfig? config,
    String? language,
  }) async {
    if (!plan.prepare) return media.analyze(id, plan, restart: restart);
    if (!restart && media.supportsSessions) {
      throw StateError('Cloud preparation cannot resume a local checkpoint');
    }
    if (_preparing != null) throw PlatformException(code: 'busy');
    bool current() =>
        !_closed &&
        speech.active(SpeechKind.asr) == config &&
        speech.language == language;
    if (language == null || !current()) {
      throw PlatformException(code: 'cancelled');
    }
    final worker = VideoAsr(config, language, current);
    _asr = worker;
    _preparing = id;
    _submitting = true;
    try {
      final result = await media.analyze(
        id,
        plan,
        restart: restart,
        destination: destination,
        asrDir: worker.start(),
      );
      if (result['error'] != null) _release();
      return result;
    } catch (_) {
      _release();
      rethrow;
    } finally {
      _submitting = false;
    }
  }

  // Never leave the ASR transport running behind a pending progress read.
  // Keep the job reserved until native cancellation or a terminal snapshot.
  void withdrawPreparation(String id, String? jobId) {
    if (media.supportsSessions) {
      if (jobId == null || jobId.isEmpty || jobId != _preparingJob) return;
    } else {
      _planned.remove(id);
    }
    if (id == _preparing) _asr?.close();
  }

  Future<MediaMap> call(VideoArguments args) {
    final id = args['id'];
    if (args['action'] == 'cancelPrep' && id is String) {
      withdrawPreparation(id, null);
    }
    final result = _tail.then((_) => _handle(args));
    _tail = result.then<void>((_) {}, onError: (Object _) {});
    return result;
  }

  Future<MediaMap> _send(VideoArguments args) async {
    if (_closed) throw PlatformException(code: 'account_changed');
    final reply = await _invoke({...args, 'page': 'profile.videos'});
    if (_closed) throw PlatformException(code: 'account_changed');
    final snapshot = MediaMap.from(reply);
    if (snapshot['mediaVersion'] != 2 || snapshot['videos'] is! List) {
      return snapshot;
    }
    final entries = (snapshot['analysisExtensions'] as List? ?? const [])
        .whereType<Map>();
    final catalog = {for (final row in entries) row['id']: row};
    final digests = {
      for (final row in entries)
        if (row['digest'] is String) row['digest']: row,
    };
    late final registry = ExtensionRegistry.fromSnapshot(snapshot);
    late final dependencies = [
      for (final entry in registry.extensions)
        {
          'id': entry.id,
          'digest': entry.digest,
          'enabled': entry.enabled,
          'requires': entry.requires.toList(),
        },
    ];
    MediaMap project(Map source) {
      final row = MediaMap.from(source);
      final journal = row.remove('analysisJournal');
      if (row['local'] != true ||
          row['downloading'] == true ||
          row['active'] == true ||
          row['analyzing'] == true ||
          row['prep']?['stage'] != null ||
          row['prep']?['occupied'] == true) {
        row.remove('pendingAnalysis');
      } else {
        final saved = journal ?? row['pendingAnalysis'];
        if (saved != null && saved is! Map) {
          row['interruptedAnalysis'] = true;
          row.remove('pendingAnalysis');
        } else if (saved is Map) {
          final checked = journal == null && saved.containsKey('selected')
              ? (registry.checkpoint(row) == null ? null : saved)
              : videoCheckpoint({
                  'journal': saved,
                  'catalog': dependencies,
                  'deriveAudio': journal != null,
                  'prepared': row['prep']?['ready'] == true,
                  'reusable': row['audioReusable'] == true,
                });
          if (checked == null) {
            // Preserve evidence of unfinished work for the restart warning.
            // The controller must never treat it as a resumable checkpoint.
            row['interruptedAnalysis'] = true;
            row.remove('pendingAnalysis');
          } else {
            row['pendingAnalysis'] = checked;
          }
        }
      }
      final sources = row.remove('resultSources');
      if (sources is! List) return row;
      final results = <String, Map<String, String>>{};
      for (final item in sources) {
        final raw = item is Map ? item['id'] : item;
        if (raw is! String || raw.isEmpty) continue;
        final entry = catalog[raw] ?? digests[raw];
        final id = entry?['id'] as String? ?? raw;
        final name =
            entry?['name'] as String? ??
            (item is Map ? item['name'] as String? : null);
        results[id] = {
          'id': id,
          'name': name ?? '已移除的扩展 · ${String.fromCharCodes(id.runes.take(8))}',
        };
      }
      row['producers'] = results.values.toList();
      return row;
    }

    snapshot['videos'] = (snapshot['videos'] as List)
        .cast<Map>()
        .map(project)
        .toList();
    return snapshot;
  }

  void _schedule() {
    _timer?.cancel();
    if (!_closed && (_asr != null || _planned.isNotEmpty)) {
      _timer = Timer(const Duration(seconds: 2), () async {
        try {
          await media.poll();
        } on PlatformException {
          // A temporary player error must not cancel other approved tasks.
          _schedule();
        }
      });
    }
  }

  Future<MediaMap> _handle(VideoArguments args) async {
    final action = args['action'];
    final id = args['id'];
    if (action == 'analyze' &&
        args['restart'] == false &&
        (args['selected'] is! List ||
            (args['selected'] as List).contains(preparationId) ||
            args.containsKey('destination') ||
            args.containsKey('asrDir'))) {
      throw PlatformException(code: 'invalid');
    }
    if (id == _preparing &&
        (action == 'prepare' || action == 'analyze') &&
        args['asrDir'] != null &&
        _asr?.authorized != true) {
      throw PlatformException(code: 'cancelled');
    }
    // The settings bridge also accepts legacy map calls. Reject mixed source
    // and grant payloads here, before crossing the platform channel.
    if (args.containsKey('authorizedSourceId')) {
      final offered = media.authorizedSource;
      if (action != 'open' ||
          offered == null ||
          args['authorizedSourceId'] != offered.id ||
          !const {
            'page',
            'action',
            'authorizedSourceId',
          }.containsAll(args.keys)) {
        throw PlatformException(code: 'invalid');
      }
    }
    if (action == 'watch' && media.player.authorizedSourceId != null) {
      throw PlatformException(code: 'unavailable');
    }
    // Cancellation withdraws permission for a queued legacy second stage
    // even if the original native job has already disappeared.
    if (id is String &&
        const {
          'cancelPrep',
          'deletePrep',
          'discard',
          'delete',
          'redo',
          'analysis',
          'cancelAnalysis',
          'prepare',
        }.contains(action)) {
      _planned.remove(id);
    }
    // A stale client cannot attach an analysis or a model grant to a download.
    final request = action == 'download'
        ? <String, Object?>{
            'action': 'download',
            'id': id,
            'wifi': ?args['wifi'],
          }
        : args;
    var data = await _send(request);
    if (data['videos'] is! List) {
      // A progress delta carries no grant or completion information. Keep
      // monitoring until a full snapshot or an explicit cancellation arrives.
      if (action == 'read') _schedule();
      return data;
    }
    final rows = {
      for (final row in (data['videos'] as List).cast<Map>()) row['id']: row,
    };
    if (_preparing != null) {
      final row = rows[_preparing];
      final same = id == _preparing;
      // A local job on the same video never inherits the ASR grant.
      final submission =
          same &&
          args['asrDir'] == _asr?.dir.path &&
          (action == 'prepare' || action == 'analyze');
      final currentJob = row?['jobId'] as String?;
      if (submission && action == 'analyze') {
        _preparingJob = data['jobId'] as String? ?? currentJob;
      }
      final replaced =
          same && action == 'analyze' && !submission && data['error'] == null ||
          _preparingJob != null &&
              currentJob != null &&
              _preparingJob != currentJob;
      final cancelled =
          same &&
          (action == 'cancelPrep' ||
              action == 'cancel' && args['jobId'] == _preparingJob) &&
          data['error'] == null;
      final idle = row?['prep']?['stage'] == null && row?['analyzing'] != true;
      if (cancelled ||
          replaced ||
          idle && (submission || action == 'read' && !_submitting)) {
        _release();
      }
    }
    try {
      // Only legacy Apple and Windows builds need a second local stage.
      if (data['mediaVersion'] == 2 || data['pageDownloads'] != true) {
        _planned.clear();
        return data;
      }
      if (data['error'] != null) return data;
      if (id is String &&
          action == 'prepare' &&
          (args['sound'] == true ||
              (args['plugins'] as List?)?.isNotEmpty == true)) {
        _planned[id] = {
          'sound': args['sound'] == true,
          'plugins': List<String>.from(args['plugins'] as List? ?? const []),
        };
      }
      if (_planned.isEmpty) return data;
      final hooks = (data['hooks'] as List)
          .cast<Map>()
          .map((h) => h['id'])
          .toSet();
      _planned.removeWhere((key, options) {
        final row = rows[key];
        return row == null ||
            row['prep']?['error'] != null ||
            (row['prep']?['stage'] == null && row['prep']?['ready'] != true) ||
            row['analyzing'] == true ||
            (options['sound'] == true &&
                data['audioModel']?['installed'] != true) ||
            !hooks.containsAll(options['plugins'] as List<String>);
      });
      if (action == 'read' && data['analysisBusy'] == false) {
        final next = _planned.keys
            .where(
              (key) =>
                  rows[key]?['local'] == true &&
                  rows[key]?['prep']?['stage'] == null &&
                  rows[key]?['prep']?['ready'] == true,
            )
            .firstOrNull;
        if (next != null) {
          final options = _planned.remove(next)!;
          try {
            data = await _send({'action': 'redo', 'id': next, ...options});
          } on PlatformException catch (error) {
            if (_closed) rethrow;
            if (error.code == 'busy') {
              _planned[next] = options;
            } else {
              data['error'] = '自动分析未能启动，请在视频详情中重试';
            }
          }
        }
      }
      return data;
    } finally {
      _schedule();
    }
  }
}
