import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:phub_media/phub_media.dart';

void main() {
  const catalog = [
    {'id': preparationId, 'name': 'AI', 'bundled': true},
    {'id': audioId, 'name': 'Audio', 'bundled': true},
    {
      'id': brightnessId,
      'name': 'Brightness',
      'bundled': true,
      'digest': 'legacy-id',
    },
    {
      'id': 'demo',
      'name': 'Demo',
      'digest': 'digest',
      'inputs': ['dialogue'],
      'audio': true,
    },
  ];
  final calls = <Map>[];
  late PhubMediaController controller;
  late FutureOr<Map> Function(Map request) reply;
  final state = <String, dynamic>{
    'mediaVersion': 2,
    'analysisExtensions': catalog,
    'videos': [
      {
        'id': 'v',
        'local': true,
        'prep': {'ready': true},
      },
    ],
  };
  setUp(() {
    calls.clear();
    reply = (_) => state;
    controller = PhubMediaController(
      ProfileMediaPlatform((args) async {
        calls.add(args);
        expectSync(args['page'], 'profile.videos');
        return reply(args);
      }),
    );
  });
  tearDown(() => controller.dispose());

  Map<String, dynamic> busy({
    String job = 'job',
    bool preparing = true,
    bool transfer = false,
  }) => {
    ...state,
    'supportsAnalysisProgress': true,
    'analysisBusy': true,
    'videos': [
      {
        'id': 'v',
        'local': true,
        'active': true,
        'analyzing': !preparing,
        'jobId': job,
        'state': 'Working',
        'percent': preparing ? 100 : 0,
        'prep': {'ready': false, if (preparing) 'stage': 'Starting'},
      },
      {'id': 'other', 'active': transfer, 'local': !transfer},
    ],
  };

  test(
    'poll merges only the current phase and reloads completed outputs',
    () async {
      final events = <AnalysisProgress>[];
      controller.progress.listen(events.add);
      reply = (_) => busy();
      final first = await controller.read();
      final registry = controller.registry;
      reply = (request) {
        expect(request['action'], 'read');
        expect(request['progressOnly'], {
          'id': 'v',
          'jobId': 'job',
          'preparing': true,
        });
        return {
          'progress': {'id': 'v', 'jobId': 'job', 'stage': 'ASR 25%'},
        };
      };
      final prep = await controller.poll();
      expect(first['videos'][0]['prep']['stage'], 'Starting');
      expect(prep['videos'][0]['prep']['stage'], 'ASR 25%');
      expect(prep['videos'][1], same(first['videos'][1]));
      expect(controller.registry, same(registry));
      reply = (_) => busy(preparing: false);
      await controller.poll();
      reply = (request) {
        expect(request['progressOnly']['preparing'], false);
        return {
          'progress': {'id': 'v', 'jobId': 'job', 'percent': 37},
        };
      };
      final local = await controller.poll();
      expect(local['videos'][0]['percent'], 37);
      reply = (_) => state;
      expect(await controller.poll(), state);
      await Future<void>.delayed(Duration.zero);
      expect(events.map((e) => e.running), [true, true, true, true, false]);
      expect(events[1].stage, 'ASR 25%');
      expect(events[1].percent, -1);
      expect(events[3].percent, 37);
      expect(calls.length, 5);
    },
  );

  test('late progress cannot overwrite a replacement job or authorize cancellation', () async {
    final gate = Completer<Map>();
    reply = (_) => busy();
    await controller.read();
    reply = (_) => gate.future;
    final poll = controller.poll();
    reply = (_) => busy(job: 'new');
    final current = await controller.read();
    expect(calls.last.containsKey('progressOnly'), isFalse);
    gate.complete({
      'progress': {'id': 'v', 'jobId': 'job', 'stage': 'Old'},
    });
    expect(await poll, current);
    await controller.cancel('v');
    expect(calls.last['jobId'], 'new');
  });

  test(
    'poll skips unsupported snapshots and periodically refreshes the catalog',
    () async {
      for (final full in [
        busy()..remove('supportsAnalysisProgress'),
        busy(transfer: true),
        busy()..['audioModel'] = {'downloading': true},
      ]) {
        reply = (_) => full;
        await controller.read();
        await controller.poll();
        expect(calls.last.containsKey('progressOnly'), isFalse);
      }
      reply = (request) => request.containsKey('progressOnly')
          ? {
              'progress': {'id': 'v', 'jobId': 'job', 'stage': 'ASR'},
            }
          : busy();
      await controller.read();
      calls.clear();
      for (var i = 0; i < 10; i++) {
        await controller.poll();
      }
      expect(calls.where((c) => c.containsKey('progressOnly')), hasLength(9));
      expect(calls.last.containsKey('progressOnly'), isFalse);
    },
  );

  test('wrong or invalid deltas trigger one ordinary read', () async {
    for (final changes in [
      {'id': 'other'},
      {'jobId': 'obsolete'},
      {'stage': 'unexpected'},
      {'percent': 10.5},
      {'percent': 100},
      {'percent': -1},
    ]) {
      reply = (_) => busy(preparing: false);
      await controller.read();
      calls.clear();
      reply = (args) => args.containsKey('progressOnly')
          ? {
              'progress': {
                'id': 'v',
                'jobId': 'job',
                'percent': 42,
                ...changes,
              },
            }
          : state;
      expect(await controller.poll(), state);
      expect(calls.length, 2);
    }
  });

  test(
    'late snapshot cannot restore an old digest, job or player grant',
    () async {
      final first = Completer<Map>();
      final latest = <String, dynamic>{
        ...state,
        'analysisExtensions': [
          ...catalog.take(3),
          {...catalog.last, 'digest': 'new'},
        ],
        'videos': [
          {'id': 'v', 'jobId': 'new-job', 'analyzing': true},
        ],
      };
      final progress = <AnalysisProgress>[];
      controller.progress.listen(progress.add);
      reply = (_) => first.future;
      final old = controller.read();
      reply = (_) => latest;
      await controller.read();
      final current = controller.registry;
      first.complete({
        ...state,
        'authorizedSourceId': 'obsolete-player',
        'videos': [
          {'id': 'v', 'jobId': 'old-job', 'analyzing': true},
        ],
      });
      expect(await old, latest);
      expect(controller.registry, same(current));
      expect(controller.authorizedSource, isNull);
      await Future<void>.delayed(Duration.zero);
      expect(progress.map((p) => p.jobId), ['new-job']);
      await controller.cancel('v');
      expect(calls.last['jobId'], 'new-job');
    },
  );

  test('cancel during submission waits for the native job, never guesses the video id', () async {
    await controller.read();
    final submitted = Completer<Map>();
    reply = (args) => args['action'] == 'analyze' ? submitted.future : state;
    final started = controller.analyze(
      'v',
      controller.registry.configure([brightnessId]),
    );
    final cancel = controller.cancel('v');
    await Future<void>.delayed(Duration.zero);
    final before = calls.map((c) => c['action']).toList();
    submitted.complete({
      ...state,
      'jobId': 'native',
      'videos': [
        {'id': 'v', 'analyzing': true},
      ],
    });
    await started;
    await cancel;
    expect(before, ['read', 'analyze']);
    expect(calls.last['jobId'], 'native');
  });

  test(
    'withdraw a queued cloud submission before an in-flight read finishes',
    () async {
      await controller.read();
      final refresh = Completer<Map>();
      reply = (args) => args['action'] == 'read' ? refresh.future : state;
      final reading = controller.read();
      final stopped = expectLater(
        controller.analyze(
          'v',
          controller.registry.configure([preparationId]),
          destination: 'Luna',
          asrDir: 'tmp',
        ),
        throwsStateError,
      );
      final cancellation = expectLater(controller.cancel('v'), completes);
      refresh.complete(state);
      await reading;
      await cancellation;
      await stopped;
      expect(calls.map((call) => call['action']), ['read', 'read']);
    },
  );

  test(
    'cancel of an observed job is not redirected to its replacement',
    () async {
      Map job(String id) => {
        ...state,
        'videos': [
          {'id': 'v', 'jobId': id, 'analyzing': true},
        ],
      };
      reply = (_) => job('first');
      await controller.read();
      final refreshed = Completer<Map>();
      reply = (args) => args['action'] == 'read' ? refreshed.future : state;
      final pending = controller.read();
      final rejected = expectLater(controller.cancel('v'), throwsStateError);
      refreshed.complete(job('next'));
      await pending;
      await rejected;
      expect(calls.map((c) => c['action']), ['read', 'read']);
    },
  );

  test(
    'missing native task identity cannot be replaced by a download ID',
    () async {
      reply = (_) => {
        ...state,
        'videos': [
          {'id': 'v', 'analyzing': true},
        ],
      };
      await controller.read();
      await expectLater(controller.cancel('v'), throwsStateError);
      expect(calls.single['action'], 'read');
    },
  );

  test(
    'changed destination and deleted preparation invalidate pending consent',
    () async {
      reply = (_) => {...state, 'destination': 'old'};
      await controller.read();
      final local = controller.registry.configure(['demo'], prepared: true);
      final cloud = controller.registry.configure([preparationId]);
      reply = (_) => {
        ...state,
        'destination': 'new',
        'videos': [
          {
            'id': 'v',
            'local': true,
            'prep': {'ready': false},
          },
        ],
      };
      await controller.read();
      expect(() => controller.analyze('v', local), throwsStateError);
      expect(
        () => controller.analyze('v', cloud, destination: 'old', asrDir: 'tmp'),
        throwsStateError,
      );
      expect(calls.map((call) => call['action']), ['read', 'read']);
    },
  );

  test('v2 rejects third-party entries without installation digest', () async {
    reply = (_) => {
      ...state,
      'analysisExtensions': [
        {'id': 'missing'},
        {'id': 'blank', 'digest': ' '},
      ],
    };
    await controller.read();
    for (final id in ['missing', 'blank']) {
      expect(controller.registry.configure([id]).runnable, isFalse);
    }
  });

  test(
    'reuse a completed sound input without requesting another audio job',
    () async {
      Map snapshot({bool ready = true, Object? reuse = true}) => {
        ...state,
        'pageDownloads': true,
        'audioModel': {'installed': false},
        'videos': [
          {
            'id': 'v',
            'local': true,
            'audioReusable': ready,
            'prep': {'ready': true},
            'pendingAnalysis': {
              'sound': false,
              'plugins': ['digest'],
              'reuseAudio': ?reuse,
            },
          },
        ],
      };
      reply = (_) => snapshot();
      await controller.read();
      final registry = controller.registry;
      final plan = registry.configure(
        ['demo'],
        prepared: true,
        audioReady: true,
      );
      expect(plan.selected, {'demo'});
      expect(plan.reuseAudio, isTrue);
      expect(controller.canResume('v', plan), isTrue);
      await controller.analyze('v', plan, restart: false);
      expect(calls.last['selected'], ['demo']);
      expect(calls.last['reuseAudio'], true);
      expect(calls.last['restart'], false);
      expect(calls.last['selectedDigests'], {'demo': 'digest'});
      expect(calls.last.containsKey('asrDir'), isFalse);
      final explicit = registry.configure(
        ['demo', audioId],
        prepared: true,
        audioReady: true,
      );
      expect(explicit.selected, {'demo', audioId});
      expect(explicit.reuseAudio, isFalse);
      expect(controller.canResume('v', explicit), isFalse);
      expect(
        registry.configure([brightnessId], audioReady: true).reuseAudio,
        isFalse,
      );
      for (final flag in [null, false, 1, 'true']) {
        reply = (_) => snapshot(reuse: flag);
        await controller.read();
        expect(controller.canResume('v', plan), isFalse);
      }
      reply = (_) => snapshot(ready: false);
      await controller.read();
      expect(controller.canResume('v', plan), isFalse);
      expect(() => controller.analyze('v', plan), throwsStateError);
      expect(() => controller.analyze('other', plan), throwsStateError);
      expect(calls.where((c) => c['action'] == 'analyze'), hasLength(1));
    },
  );

  test('v2 resume refuses cloud consent, removed inputs and mismatched checkpoints', () async {
    reply = (_) => {
      ...state,
      'videos': [
        {
          'id': 'v',
          'local': true,
          'pendingAnalysis': {
            'sound': true,
            'plugins': ['digest'],
          },
          'prep': {'ready': false},
        },
      ],
    };
    await controller.read();
    final registry = controller.registry;
    for (final plan in [
      registry.configure(['demo']),
      registry.configure(['demo'], prepared: true),
      registry.configure([audioId]),
      registry.configure([brightnessId]),
    ]) {
      expect(
        () => controller.analyze(
          'v',
          plan,
          restart: false,
          destination: 'AI',
          asrDir: 'tmp',
        ),
        throwsStateError,
      );
    }
    expect(calls, hasLength(1));
  });

  test(
    'consent survives a progress refresh but not an extension upgrade',
    () async {
      await controller.read();
      final plan = controller.registry.configure(['demo'], prepared: true);
      reply = (_) => {
        ...state,
        'analysisExtensions': catalog.map((e) => {...e}).toList(),
      };
      await controller.read();
      await controller.analyze('v', plan);
      reply = (_) => {
        ...state,
        'analysisExtensions': [
          ...catalog.take(3),
          {...catalog.last, 'digest': 'new-script'},
        ],
      };
      await controller.read();
      expect(() => controller.analyze('v', plan), throwsStateError);
      expect(controller.registry['digest'], isNull);
      expect(calls.last['action'], 'read');
    },
  );

  test(
    'stage progress ignores download percent and terminates superseded jobs',
    () async {
      final updates = <AnalysisProgress>[];
      controller.progress.listen(updates.add);
      for (final job in ['j1', 'j2', null]) {
        reply = (_) => {
          ...state,
          'videos': [
            if (job != null)
              {
                'id': 'v',
                'jobId': job,
                'prep': {'stage': 'ASR'},
                'percent': 100,
              },
          ],
        };
        await controller.read();
      }
      await Future<void>.delayed(Duration.zero);
      expect(updates.map((e) => (e.jobId, e.running, e.percent)), [
        ('j1', true, -1),
        ('j1', false, -1),
        ('j2', true, -1),
        ('j2', false, -1),
      ]);
    },
  );

  testWidgets(
    'online source is distinct from a download, allows no grant and is never rebound',
    (t) async {
      final player = controller.player;
      const token = '55bb0548-85ff-4071-8601-a5749c6eb545';
      const second = 'ae800bcb-49b3-40f2-a578-b44dfa650f24';
      const url = 'https://example.invalid/watch';
      final grant = WatchGrant(roleId: 'role', destination: 'private');
      expect(() => MediaSource.authorized(url), throwsArgumentError);
      expect(() => MediaSource.download(url), throwsArgumentError);
      expect(() => controller.download(url), throwsArgumentError);
      reply = (_) => {...state, 'candidate': token, 'authorizedSourceId': url};
      await controller.read();
      expect(controller.authorizedSource, isNull);
      final source = MediaSource.authorized(token);
      await expectLater(controller.open(source), throwsStateError);
      final delayed = Completer<Map>();
      var seq = 0;
      var current = token;
      Map event(String id) => {
        'session': {'id': id, 'generation': 1},
        'player': {
          'seq': ++seq,
          'generation': 1,
          'type': 'paused',
          'positionMs': 42000,
          'durationMs': 50000,
        },
      };
      reply = (args) {
        if (args['action'] == 'read') {
          return {...state, 'authorizedSourceId': current};
        }
        if (args['action'] == 'events') return delayed.future;
        return event('session');
      };
      await controller.read();
      await expectLater(
        controller.open(source, grant: grant),
        throwsArgumentError,
      );
      expect(calls.last['action'], 'read');
      await controller.open(source);
      expect(calls.last, {
        'page': 'profile.videos',
        'action': 'open',
        'authorizedSourceId': token,
      });
      expect(player.state!.positionMs, 42000);
      expect(player.state!.playing, isFalse);
      expect(player.downloadId, isNull);
      await expectLater(player.watch(grant), throwsUnsupportedError);
      await expectLater(player.watch(null), throwsUnsupportedError);
      expect(calls.last['action'], 'open');
      await t.pump(const Duration(milliseconds: 250));
      expect(calls.last['action'], 'events');
      final pending = player.command(const MediaCommand.play());
      current = second;
      await controller.read();
      delayed.complete(event('session'));
      await expectLater(pending, throwsStateError);
      expect(player.session, isNull);
      expect(player.state, isNull);
      await expectLater(controller.open(source), throwsStateError);
      expect(calls.last['action'], 'read');
      await controller.open(controller.authorizedSource!);
      expect(player.authorizedSourceId, second);
      await player.close();
      expect(player.session, isNull);
      expect(controller.authorizedSource!.id, second);
      expect(calls.last.keys, unorderedEquals(['action', 'page', 'session']));
    },
  );

  test('stable producers resolve digest aliases, dependencies and disabled or missing hooks', () async {
    await controller.read();
    final registry = controller.registry;
    final plan = registry.configure(['digest', 'legacy-id']);
    expect(plan.selected, {preparationId, audioId, brightnessId, 'demo'});
    expect(() => controller.analyze('v', plan), throwsArgumentError);
    expect(calls, hasLength(1));
    final local = registry.configure(['demo'], prepared: true);
    await controller.analyze(
      'v',
      local,
      destination: 'not sent',
      asrDir: 'not sent',
    );
    expect(calls.last, {
      'page': 'profile.videos',
      'action': 'analyze',
      'id': 'v',
      'selected': [audioId, 'demo'],
      'selectedDigests': {'demo': 'digest'},
      'restart': true,
    });
    await controller.uninstallExtension(controller.registry['demo']!);
    expect(calls.last['id'], 'digest');
    expect(registry.configure(['removed']).runnable, isFalse);
    final bad = ExtensionRegistry.fromSnapshot({
      'analysisExtensions': [
        {
          'id': 'one',
          'name': 'One',
          'requires': ['two'],
        },
        {
          'id': 'two',
          'name': 'Two',
          'requires': ['one'],
        },
        {'id': 'disabled', 'name': 'Off', 'enabled': false},
        {'id': 'builtin.forged', 'name': 'fake'},
      ],
    });
    expect(bad.configure(['one']).runnable, isFalse);
    expect(bad.configure(['disabled']).runnable, isFalse);
    expect(bad['builtin.forged'], isNull);
  });

  test(
    'job progress, cancellation, explicit retry and selective removal',
    () async {
      await controller.read();
      final updates = <AnalysisProgress>[];
      controller.progress.listen(updates.add);
      reply = (args) => {
        ...state,
        if (args['action'] == 'analyze') 'jobId': 'j1',
        'videos': [
          {
            'id': 'v',
            'local': true,
            'analyzing': args['action'] == 'analyze',
            if (args['action'] == 'cancel')
              'pendingAnalysis': {
                'plugins': ['legacy-id'],
                'sound': false,
              },
            'percent': 31,
          },
        ],
      };
      await controller.analyze(
        'v',
        controller.registry.configure([brightnessId]),
      );
      await controller.cancel('v');
      expect(calls.last['jobId'], 'j1');
      await controller.analyze(
        'v',
        controller.registry.configure([brightnessId]),
        restart: false,
      );
      expect(calls.last['restart'], false);
      expect(calls.last['selectedDigests'], isEmpty);
      await controller.removeOutput('v', 'uninstalled');
      expect(calls.last['producer'], 'uninstalled');
      await Future<void>.delayed(Duration.zero);
      expect(updates.first.percent, 31);
      expect(updates[1].running, isFalse);
    },
  );

  test(
    'custom event ids do not inherit preparation visibility rules',
    () async {
      await controller.read();
      const source = {'extension': 'demo', 'version': '1', 'digest': 'custom'};
      const row = {
        'track': 'dialogue',
        'kind': 'event',
        'source': source,
        'startMs': 0,
        'availableAtMs': 10,
        'text': 'event',
      };
      reply = (_) => {
        'durationMs': 100,
        'tracks': [
          {'id': 'dialogue', 'kind': 'event', 'source': source, 'count': 1},
        ],
      };
      final track = (await controller.listTracks('v')).tracks.single;
      reply = (_) => {
        'entries': [row],
      };
      final page = await controller.previewPage(track, startMs: 0, endMs: 101);
      expect(page.entries.single.text, 'event');
      reply = (_) => {
        'entries': [
          {...row, 'availableAtMs': 50},
          row,
        ],
      };
      await expectLater(
        controller.previewPage(track, startMs: 0, endMs: 101),
        throwsFormatException,
      );
    },
  );

  test(
    'preview pages retain ties, pin the producer and validate offsets',
    () async {
      await controller.read();
      const source = {'extension': audioId, 'version': '1', 'digest': audioId};
      reply = (_) => {
        'durationMs': 60000,
        'tracks': [
          {'id': 'voice', 'kind': 'curve', 'source': source, 'count': 120},
        ],
      };
      final track = (await controller.listTracks('v')).tracks.single;
      Map<String, Object> row(int index) => {
        'track': 'voice',
        'source': source,
        'kind': 'curve',
        'startMs': index * 500,
        'availableAtMs': 60000,
        'value': 0.5,
      };
      Future<TrackPreviewPage> page(int offset) => controller.previewPage(
        track,
        startMs: 0,
        endMs: 60001,
        offset: offset,
        limit: 64,
      );
      await expectLater(page(-1), throwsRangeError);
      await expectLater(page(0x80000000), throwsRangeError);
      expect(calls.length, 2);
      reply = (_) => {'entries': List.generate(64, row), 'nextOffset': 64};
      final first = await page(0);
      expect(first.entries, hasLength(64));
      expect(first.nextOffset, 64);
      expect(calls.last['digest'], audioId);
      reply = (_) => {'entries': List.generate(56, (i) => row(64 + i))};
      final last = await page(first.nextOffset!);
      expect(calls.last['offset'], 64);
      expect(last.entries.first.startMs, 32000);
      expect(last.entries.last.startMs, 59500);
      expect(last.nextOffset, isNull);
      for (final next in [64, 66, 65.0, true, -1]) {
        reply = (_) => {
          'entries': [row(64)],
          'nextOffset': next,
        };
        await expectLater(page(64), throwsFormatException);
      }
      reply = (_) => {'entries': [], 'nextOffset': 1};
      await expectLater(page(0), throwsFormatException);
    },
  );

  test('preview uses a half-open visibility window and is bounded and producer-scoped', () async {
    await controller.read();
    const source = {
      'extension': preparationId,
      'version': '1',
      'digest': 'prep',
    };
    const row = {
      'track': 'dialogue',
      'source': source,
      'kind': 'segment',
      'text': 'spoken',
      'startMs': 100,
      'endMs': 200,
      'availableAtMs': 200,
    };
    reply = (_) => {
      'durationMs': 200,
      'tracks': [
        {'id': 'dialogue', 'kind': 'segment', 'source': source, 'count': 1},
      ],
    };
    final track = (await controller.listTracks('v')).tracks.single;
    expect(calls.length, 2);
    await expectLater(
      controller.preview(track, startMs: 0, endMs: 201, limit: 65),
      throwsRangeError,
    );
    await expectLater(
      controller.preview(track, startMs: 1, endMs: 202),
      throwsRangeError,
    );
    expect(calls.length, 2);
    reply = (_) => {
      'entries': [row, row],
    };
    final result = await controller.preview(
      track,
      startMs: 200,
      endMs: 201,
      limit: 1,
    );
    expect(result.single.text, 'spoken');
    expect(calls.last['producer'], preparationId);
    await expectLater(
      controller.preview(track, startMs: 0, endMs: 200),
      throwsFormatException,
    );
    reply = (_) => {
      'entries': [
        {...row, 'availableAtMs': 150},
      ],
    };
    await expectLater(
      controller.preview(track, startMs: 0, endMs: 201),
      throwsFormatException,
    );
    reply = (_) => {
      'entries': [
        {
          ...row,
          'source': {...source, 'digest': 'other'},
        },
      ],
    };
    await expectLater(
      controller.preview(track, startMs: 0, endMs: 201),
      throwsFormatException,
    );
  });

  testWidgets(
    'player keeps the native generation, coalesces polling and never replays previous roles',
    (t) async {
      await controller.read();
      var generation = 1, seq = 0;
      final player = controller.player;
      final types = <PlayerEventType>[];
      player.events.listen((e) => types.add(e.type));
      reply = (args) {
        if (args['action'] != 'open') {
          expectSync(args['session']['generation'], generation);
        }
        if (['watch', 'close'].contains(args['action']) ||
            ['pause', 'seek'].contains(args['op'])) {
          generation++;
        }
        final type = switch (args['action']) {
          'open' => 'ready',
          'watch' => 'watch',
          'close' => 'closed',
          'command' => args['op'] == 'pause' ? 'paused' : 'seeked',
          _ => 'progress',
        };
        final event = {
          'seq': ++seq,
          'generation': generation,
          'type': type,
          'positionMs': 1000,
          'durationMs': 10000,
        };
        return {
          'session': {'id': 'token', 'generation': generation},
          'player': event,
          'events': [
            if (generation > 1)
              {...event, 'generation': generation - 1, 'type': 'playing'},
            event,
          ],
        };
      };
      await controller.open(MediaSource.download('v'));
      expect(calls.last.keys, unorderedEquals(['page', 'action', 'id']));
      await t.pump(const Duration(milliseconds: 249));
      expect(calls.length, 2);
      await t.pump(const Duration(milliseconds: 1));
      expect(calls.last['after'], 1);
      await player.command(const MediaCommand.pause());
      await player.command(MediaCommand.seek(3000));
      await player.watch(WatchGrant(roleId: 'ying', destination: 'model'));
      expect(calls.last.containsKey('role'), false);
      await player.watch(null);
      expect(calls.last.containsKey('roleId'), false);
      await player.close();
      expect(player.session, isNull);
      await t.pump(const Duration(seconds: 1));
      expect(calls.last['action'], 'close');
      expect(types.map((e) => e.name), [
        'ready',
        'progress',
        'paused',
        'seeked',
        'watch',
        'watch',
        'closed',
      ]);
      await expectLater(
        player.command(const MediaCommand.play()),
        throwsStateError,
      );
    },
  );

  test(
    'invalid commands and late account replies cannot mutate the session',
    () async {
      expect(() => MediaCommand.volume(1.1), throwsRangeError);
      expect(() => MediaCommand.speed(double.nan), throwsRangeError);
      expect(() => MediaCommand.seek(-1), throwsRangeError);
      final response = Completer<Map>();
      reply = (_) => response.future;
      final request = controller.read();
      controller.dispose();
      response.complete(state);
      await expectLater(request, throwsStateError);
      expect(controller.supportsSessions, false);
    },
  );
}
