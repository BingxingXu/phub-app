import 'dart:async';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:phub_desktop/host/services/speech_api.dart';
import 'package:phub_media/phub_media.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/video_queue.dart';

void main() {
  late List<VideoArguments> calls;
  late Map<String, dynamic> state;
  late Map<String, dynamic> clip;
  const download = {
    'id': 'one',
    'action': 'download',
    'afterDownload': {
      'sound': true,
      'plugins': ['approvedDigest'],
    },
  };

  setUp(() {
    clip = {'id': 'one', 'active': true, 'local': false};
    state = {
      'pageDownloads': true,
      'videos': [clip],
      'hooks': [
        {'id': 'approvedDigest'},
      ],
      'audioModel': {'installed': true},
      'analysisBusy': false,
    };
    calls = [];
  });
  // Create the queue inside each widget test so its Future chain uses the test clock.
  VideoQueue start() {
    final queue = VideoQueue((args) async {
      calls.add(args);
      return state;
    });
    addTearDown(queue.close);
    return queue;
  }

  test('local journals only reuse current scores and reject replaced or unprepared hooks', () async {
    state.addAll({
      'mediaVersion': 2,
      'analysisExtensions': [
        {'id': 'voices', 'digest': 'rev1', 'audio': true},
        {
          'id': 'script',
          'digest': 'rev2',
          'inputs': ['words'],
        },
      ],
    });
    final journal = {
      'sound': false,
      'plugins': ['rev1'],
    };
    clip.addAll({'local': true, 'active': false, 'analysisJournal': journal});
    final queue = start();
    Future<Map> read() async =>
        ((await queue.call({'action': 'read'}))['videos'] as List).single;
    expect((await read())['pendingAnalysis'], isNull);
    clip['audioReusable'] = true;
    final resumed = await read();
    expect(resumed.containsKey('analysisJournal'), false);
    expect(resumed['pendingAnalysis'], {...journal, 'reuseAudio': true});
    clip['analysisJournal'] = {
      ...journal,
      'plugins': ['rev2'],
    };
    expect((await read())['pendingAnalysis'], isNull);
    clip['prep'] = {'ready': true};
    expect((await read())['pendingAnalysis'], clip['analysisJournal']);
    for (final ids in [
      ['rev1', 'rev1'],
      ['rev3'],
      ['voices'],
    ]) {
      clip['analysisJournal'] = {...journal, 'plugins': ids};
      expect((await read())['pendingAnalysis'], isNull);
    }
    clip.remove('analysisJournal');
    clip['pendingAnalysis'] = journal;
    final denied = await read();
    expect(denied['pendingAnalysis'], isNull);
    expect(denied['interruptedAnalysis'], isTrue);
    for (final stale in [
      'truncated',
      {'selected': ['voices'], 'selectedDigests': {'voices': 'changed'}},
      {'selected': ['builtin.preparation']},
    ]) {
      clip['pendingAnalysis'] = stale;
      final row = await read();
      expect(row['pendingAnalysis'], isNull);
      expect(row['interruptedAnalysis'], isTrue);
    }
  });

  test('shared track presentation resolves digests and hides stale recovery during preparation', () async {
    state.addAll({
      'mediaVersion': 2,
      'analysisExtensions': [
        {'id': 'sound', 'name': '声音分析', 'digest': 'audio'},
        {'id': 'analysis', 'name': '镜头', 'digest': 'abc'},
      ],
    });
    clip.addAll({
      'local': true,
      'active': false,
      'prep': {'stage': 'prepare'},
      'pendingAnalysis': {
        'plugins': ['abc'],
      },
      'resultSources': [
        'audio',
        'abc',
        'abc',
        {'id': 'deleted', 'name': '旧分析'},
        'unknown12',
      ],
    });
    final queue = start();
    Future<Map> read() async =>
        ((await queue.call({'action': 'read'}))['videos'] as List).single;
    final row = await read();
    expect(row['pendingAnalysis'], isNull);
    expect(row['producers'], [
      {'id': 'sound', 'name': '声音分析'},
      {'id': 'analysis', 'name': '镜头'},
      {'id': 'deleted', 'name': '旧分析'},
      {'id': 'unknown12', 'name': '已移除的扩展 · unknown1'},
    ]);
    clip.remove('prep');
    expect((await read())['pendingAnalysis'], clip['pendingAnalysis']);
    expect(clip.containsKey('producers'), false);
  });

  testWidgets(
    'cancelling during a legacy progress read prevents the second stage',
    (t) async {
      final refresh = Completer<Map>();
      final queue = VideoQueue((args) async {
        calls.add(args);
        if (args['action'] == 'read') return refresh.future;
        return state;
      });
      addTearDown(queue.close);
      clip.addAll({
        'local': true,
        'active': false,
        'prep': {'stage': 'ASR'},
      });
      await queue.call({
        'action': 'prepare',
        'id': 'one',
        'plugins': ['approvedDigest'],
      });
      await t.pump(const Duration(seconds: 2));
      expect(calls.last['action'], 'read');
      final cancelled = queue.media.cancel('one', preparing: true);
      clip['prep'] = {'ready': true};
      refresh.complete(state);
      await cancelled;
      await t.pump(const Duration(seconds: 3));
      expect(calls.map((e) => e['action']), ['prepare', 'read', 'cancelPrep']);
    },
  );

  testWidgets(
    'queued preparation rechecks speech consent before native submission',
    (t) async {
      final inFlight = Completer<Map>();
      final queue = VideoQueue((args) async {
        calls.add(args);
        if (args['action'] == 'events') return inFlight.future;
        return state;
      });
      addTearDown(queue.close);
      state.addAll({
        'mediaVersion': 2,
        'analysisExtensions': [
          {'id': preparationId, 'bundled': true, 'name': 'AI'},
        ],
      });
      clip.addAll({'local': true, 'active': false});
      await queue.media.read();
      final polling = queue.call({
        'action': 'events',
        'session': {'id': 'p', 'generation': 1},
      });
      await t.pump();
      final speech = SpeechPreferences('test');
      final submission = queue.analyze(
        'one',
        queue.media.registry.configure([preparationId]),
        restart: true,
        speech: speech,
        destination: 'Luna',
        language: speech.language,
      );
      speech.language = 'en';
      inFlight.complete({});
      await polling;
      await expectLater(
        submission,
        throwsA(
          isA<PlatformException>().having((e) => e.code, 'code', 'cancelled'),
        ),
      );
      expect(calls.map((e) => e['action']), ['read', 'events']);
    },
  );

  testWidgets(
    'in-flight catalog refresh cannot execute a newly installed script under old consent',
    (t) async {
      final refresh = Completer<Map>();
      final queue = VideoQueue((args) async {
        calls.add(args);
        if (args['action'] == 'read' && calls.length == 2) {
          return refresh.future;
        }
        return state;
      });
      addTearDown(queue.close);
      state.addAll({
        'mediaVersion': 2,
        'analysisExtensions': [
          {'id': 'demo', 'digest': 'approved', 'grant': 'frames'},
        ],
      });
      clip.addAll({'local': true, 'active': false});
      await queue.media.read();
      final plan = queue.media.registry.configure(['demo']);
      final refreshing = queue.media.read();
      await t.pump();
      final result = queue.analyze(
        'one',
        plan,
        restart: true,
        speech: SpeechPreferences('test'),
      );
      final rejected = expectLater(result, throwsStateError);
      state['analysisExtensions'] = [
        {'id': 'demo', 'digest': 'replacement', 'grant': 'frames'},
      ];
      refresh.complete(state);
      await refreshing;
      await rejected;
      expect(calls.map((e) => e['action']), ['read', 'read']);
    },
  );

  test(
    'raw settings calls cannot inject another source or a watch grant',
    () async {
      final queue = start();
      state.addAll({'mediaVersion': 2, 'authorizedSourceId': 'allowed'});
      await queue.media.read();
      for (final extra in [
        {'authorizedSourceId': 'https://example.invalid/video'},
        {'authorizedSourceId': 'stale'},
        {'id': 'one'},
        {'roleId': 'role', 'destination': 'model'},
        {'secret': 'private'},
      ]) {
        await expectLater(
          queue.call({
            'action': 'open',
            'authorizedSourceId': 'allowed',
            ...extra,
          }),
          throwsA(isA<PlatformException>()),
        );
      }
      expect(calls.single['action'], 'read');
    },
  );

  testWidgets(
    'combined selection waits for successful preparation before starting local extensions',
    (t) async {
      final queue = start();
      clip.addAll({
        'local': true,
        'active': false,
        'analysis': true,
        'prep': {'stage': 'ASR'},
      });
      state['analysisBusy'] = true;
      await queue.call({
        'id': 'one',
        'action': 'prepare',
        'sound': true,
        'plugins': ['approvedDigest'],
      });
      await queue.call({'action': 'read'});
      expect(calls.any((c) => c['action'] == 'redo'), isFalse);
      state['analysisBusy'] = false;
      clip['prep'] = {'ready': true};
      await queue.call({'action': 'read'});
      await queue.call({'action': 'read'});
      expect(calls.where((c) => c['action'] == 'redo').single['plugins'], [
        'approvedDigest',
      ]);
    },
  );

  testWidgets(
    'downloading never schedules old analysis plans or model requests',
    (t) async {
      final queue = start();
      await queue.call({
        ...download,
        'wifi': true,
        'destination': 'old',
        'selected': ['builtin.preparation'],
      });
      expect(calls.single, {
        'page': 'profile.videos',
        'action': 'download',
        'id': 'one',
        'wifi': true,
      });
      clip.addAll({'active': false, 'local': true});
      state['onPower'] = true;
      await t.pump(const Duration(seconds: 3));
      expect(calls, hasLength(1));
      await queue.call({'action': 'read'});
      expect(calls.map((c) => c['action']), ['download', 'read']);
    },
  );

  for (final change in [
    'cancelPrep',
    'delete',
    'uninstall',
    'error',
    'cancelFailure',
    'idle',
    'close',
  ]) {
    testWidgets('legacy local stage is dropped on $change', (t) async {
      final queue = start();
      clip.addAll({
        'active': false,
        'local': true,
        'prep': {'stage': 'ASR', 'ready': true},
      });
      await queue.call({
        'id': 'one',
        'action': 'prepare',
        'plugins': ['approvedDigest'],
      });
      await t.pump(const Duration(seconds: 2));
      expect(calls.last['action'], 'read');
      if (change == 'close') {
        queue.close();
      } else {
        if (change == 'uninstall') state['hooks'] = [];
        if (change == 'error') {
          clip['prep'] = {'error': 'failed', 'ready': true};
        }
        if (change == 'idle') clip['prep'] = {};
        if (change == 'cancelFailure') state['error'] = 'job disappeared';
        await queue.call({
          'id': 'one',
          'action': switch (change) {
            'error' || 'idle' => 'read',
            'cancelFailure' => 'cancelPrep',
            _ => change,
          },
        });
        state.remove('error');
      }
      clip['prep'] = {'ready': true};
      await t.pump(const Duration(seconds: 3));
      expect(calls.where((c) => c['action'] == 'redo'), isEmpty);
    });
  }

  testWidgets('v2 never schedules duplicate stages in Dart', (t) async {
    final queue = start();
    state['mediaVersion'] = 2;
    await queue.call({
      'id': 'one',
      'action': 'analyze',
      'selected': ['builtin.preparation', 'builtin.audio'],
    });
    clip.addAll({
      'active': false,
      'local': true,
      'prep': {'ready': true},
    });
    await t.pump(const Duration(seconds: 3));
    expect(calls.single['action'], 'analyze');
  });

  testWidgets(
    'v2 cannot attach an ASR grant to a resume, even through raw calls',
    (t) async {
      final queue = start();
      state.addAll({
        'mediaVersion': 2,
        'analysisExtensions': [
          {'id': preparationId, 'bundled': true},
        ],
      });
      await queue.media.read();
      final speech = SpeechPreferences('test');
      await expectLater(
        queue.analyze(
          'one',
          queue.media.registry.configure([preparationId]),
          restart: false,
          speech: speech,
          destination: 'Luna',
          language: speech.language,
        ),
        throwsStateError,
      );
      for (final extras in [
        {
          'selected': [preparationId],
        },
        {
          'selected': [brightnessId],
          'destination': 'Luna',
        },
        {
          'selected': [brightnessId],
          'asrDir': 'tmp',
        },
      ]) {
        await expectLater(
          queue.call({
            'id': 'one',
            'action': 'analyze',
            'restart': false,
            ...extras,
          }),
          throwsA(isA<PlatformException>()),
        );
      }
      expect(calls.single['action'], 'read');
    },
  );

  for (final cancel in [false, true]) {
    testWidgets(
      'automatic ASR monitor keeps its grant across narrow replies until ${cancel ? "cancel" : "completion"}',
      (t) async {
        const target = {'id': 'one', 'jobId': 'live', 'preparing': true};
        final pending = Completer<Map>();
        var requests = 0;
        final queue = VideoQueue((args) async {
          calls.add(args);
          if (args['action'] == 'read' && args['progressOnly'] != null) {
            requests++;
            if (requests == 1) {
              return {
                'progress': {'id': 'one', 'jobId': 'live', 'stage': 'ASR 2'},
              };
            }
            if (cancel) return pending.future;
          }
          return {
            ...state,
            if (args['action'] == 'analyze') 'jobId': 'live',
            'videos': [
              {...clip},
            ],
          };
        });
        addTearDown(queue.close);
        state.addAll({
          'mediaVersion': 2,
          'supportsAnalysisProgress': true,
          'analysisExtensions': [
            {'id': preparationId, 'bundled': true},
          ],
        });
        clip.addAll({'local': true, 'active': false});
        await queue.media.read();
        expect(calls.single.containsKey('progressOnly'), isFalse);
        clip.addAll({
          'active': true,
          'jobId': 'live',
          'prep': {'stage': 'ASR 1'},
        });
        state['analysisBusy'] = true;
        final speech = SpeechPreferences('test');
        await queue.analyze(
          'one',
          queue.media.registry.configure([preparationId]),
          restart: true,
          speech: speech,
          destination: 'Luna',
          language: speech.language,
        );
        final mailbox = Directory(calls.last['asrDir'] as String);
        await t.pump(const Duration(seconds: 2));
        expect(calls.last['progressOnly'], target);
        expect(mailbox.existsSync(), isTrue);
        expect(queue.media.registry[preparationId], isNotNull);
        clip.addAll({
          'active': false,
          'prep': {'ready': true},
        });
        clip.remove('jobId');
        state['analysisBusy'] = false;
        await t.pump(const Duration(seconds: 2));
        expect(calls.last['progressOnly'], target);
        expect(requests, 2);
        if (cancel) {
          final cancelled = queue.media.cancel('one', jobId: 'live');
          final stopped = !mailbox.existsSync();
          pending.complete({
            'progress': {'id': 'one', 'jobId': 'live', 'stage': 'ASR 3'},
          });
          await cancelled;
          expect(stopped, isTrue);
          expect(calls.last['action'], 'cancel');
          expect(calls.last['jobId'], 'live');
        }
        expect(mailbox.existsSync(), isFalse);
        final count = calls.length;
        await t.pump(const Duration(seconds: 5));
        expect(calls.length, count);
      },
    );
  }

  testWidgets('ASR stops on matching cancellation during a read', (t) async {
    final read = Completer<Map>();
    final queue = VideoQueue((args) async {
      calls.add(args);
      if (args['action'] == 'read' && calls.length > 1) return read.future;
      return state;
    });
    addTearDown(queue.close);
    state.addAll({
      'mediaVersion': 2,
      'analysisExtensions': [
        {'id': preparationId, 'bundled': true},
      ],
    });
    clip.addAll({'local': true, 'active': false});
    await queue.media.read();
    clip.addAll({
      'jobId': 'current',
      'prep': {'stage': 'ASR'},
    });
    final speech = SpeechPreferences('test');
    await queue.analyze(
      'one',
      queue.media.registry.configure([preparationId]),
      restart: true,
      speech: speech,
      destination: 'Luna',
      language: speech.language,
    );
    final mailbox = Directory(calls.last['asrDir'] as String);
    final pending = queue.media.read();
    await t.pump();
    final stale = expectLater(
      queue.media.cancel('one', jobId: 'earlier'),
      throwsStateError,
    );
    final liveAfterStaleCancel = mailbox.existsSync();
    final cancelled = queue.media.cancel('one', jobId: 'current');
    final stoppedBeforeRead = !mailbox.existsSync();
    final lastBeforeRead = calls.last['action'];
    read.complete(state);
    await pending;
    await stale;
    await cancelled;
    expect(liveAfterStaleCancel, isTrue);
    expect(stoppedBeforeRead, isTrue);
    expect(lastBeforeRead, 'read');
    expect(calls.map((e) => e['action']), [
      'read',
      'analyze',
      'read',
      'cancel',
    ]);
    expect(calls.last['jobId'], 'current');
  });

  for (final operation in ['read', 'analyze']) {
    testWidgets(
      'a replacement job from $operation cannot keep the previous ASR mailbox alive',
      (t) async {
        final queue = start();
        state.addAll({
          'mediaVersion': 2,
          'analysisExtensions': [
            {'id': preparationId, 'bundled': true},
            {'id': brightnessId, 'bundled': true},
          ],
        });
        clip.addAll({'local': true, 'active': false});
        await queue.media.read();
        clip.addAll({
          'jobId': 'first',
          'prep': {'stage': 'ASR'},
        });
        final speech = SpeechPreferences('test');
        await queue.analyze(
          'one',
          queue.media.registry.configure([preparationId]),
          restart: true,
          speech: speech,
          destination: 'Luna',
          language: speech.language,
        );
        final directory = Directory(calls.last['asrDir'] as String);
        expect(directory.existsSync(), isTrue);
        clip.addAll({
          'jobId': 'second',
          'prep': {'ready': true},
          'analyzing': true,
        });
        if (operation == 'read') {
          await queue.media.read();
        } else {
          await queue.analyze(
            'one',
            queue.media.registry.configure([brightnessId]),
            restart: true,
            speech: speech,
          );
        }
        expect(directory.existsSync(), isFalse);
      },
    );
  }

  for (final reason in ['cancel', 'complete', 'logout']) {
    testWidgets('account owns preparation mailbox until $reason', (t) async {
      final queue = start();
      state.addAll({
        'mediaVersion': 2,
        'jobId': 'job-one',
        'analysisExtensions': [
          {'id': preparationId, 'bundled': true, 'name': 'AI'},
        ],
      });
      clip.addAll({'local': true, 'active': false});
      await queue.media.read();
      clip['prep'] = {'stage': 'ASR'};
      final speech = SpeechPreferences('test');
      await queue.analyze(
        'one',
        queue.media.registry.configure([preparationId]),
        restart: true,
        speech: speech,
        destination: 'Luna',
        language: speech.language,
      );
      final directory = Directory(calls.last['asrDir'] as String);
      await t.pump(const Duration(seconds: 2));
      expect(calls.last['action'], 'read');
      expect(directory.existsSync(), isTrue);
      switch (reason) {
        case 'cancel':
          await queue.media.cancel('one');
          expect(calls.last['jobId'], 'job-one');
        case 'complete':
          clip['prep'] = {'ready': true};
          await t.pump(const Duration(seconds: 2));
        case 'logout':
          queue.close();
      }
      expect(directory.existsSync(), isFalse);
      final count = calls.length;
      await t.pump(const Duration(seconds: 3));
      expect(calls.length, count);
    });
  }
}
