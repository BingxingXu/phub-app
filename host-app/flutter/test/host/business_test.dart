import 'dart:async';
import 'dart:io';

import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/business.dart';

import 'model_fixture.dart';

void main() {
  late FixtureHandler handle;
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  const channel = MethodChannel('phub/business/v1');
  late Business business;
  late ModelFixture agent;
  late Map<String, Object> state;
  late List<MethodCall> calls;
  late Map<String, FutureOr<Object?> Function(Map)> native;
  Iterable<MethodCall> requests(String method) =>
      calls.where((call) => call.method == method);

  List<Map<String, String>> history(String text, [int count = 1]) =>
      List.generate(count, (_) => {'role': 'assistant', 'text': text});

  Future<void> deliver(String method, [Map? args]) async {
    final reply = await messenger.handlePlatformMessage(
      channel.name,
      channel.codec.encodeMethodCall(MethodCall(method, args)),
      null,
    );
    if (reply != null) channel.codec.decodeEnvelope(reply);
  }

  final streams = <String, void Function(String)>{};
  Future<void> delta(String id, String text) async {
    streams[id]?.call(text);
  }

  FixtureTransport transport() => FixtureTransport(
    handle,
    scope: business.scope,
    onStream: (id, fn) => streams[id] = fn,
  );
  FixtureStore store(String owner, String directory) =>
      FixtureStore(owner, handle);

  setUp(() async {
    calls = [];
    streams.clear();
    state = {
      'scope': 'owner:1',
      'signedIn': true,
      'name': 'Guest A',
      'engine': 'local',
      'localReady': true,
      'model': 'Qwen',
      'voice': true,
      'roles': [
        {'id': 'a', 'name': 'Alice'},
        {'id': 'b', 'name': 'Bob'},
      ],
      'capabilities': ['voice', 'market'],
    };
    native = {
      'state': (_) => state,
      'history': (args) => history('${args['scope']}/${args['role']}'),
      'cancel': (_) => true,
      'stopVoice': (_) => true,
    };
    handle = (call) async {
      calls.add(call);
      final handler = native[call.method];
      if (handler == null) throw UnimplementedError(call.method);
      return handler(call.arguments as Map);
    };
    messenger.setMockMethodCallHandler(channel, handle);
    business = Business(
      createStore: store,
      createTransport: transport,
      createChatTurn: () => agent = ModelFixture(),
    );
    await business.refresh();
    expect(business.ready, isTrue);
    expect(business.messages.single.text, 'owner:1/a');
  });

  tearDown(() {
    business.dispose();
    messenger.setMockMethodCallHandler(channel, null);
  });

  test(
    'service install consumes one owner-bound approval even on failure',
    () async {
      state['capabilities'] = ['androidPlugins', 'flutterPages'];
      state['signedIn'] = true;
      await business.refresh();
      var installed = 0;
      const device = MethodChannel('phub/device/v1');
      addTearDown(() => messenger.setMockMethodCallHandler(device, null));
      messenger.setMockMethodCallHandler(device, (call) async {
        final args = call.arguments as Map;
        if (args['action'] == 'resolve') return {'ticket': 'grant-1'};
        if (args['action'] == 'install') {
          installed++;
          throw PlatformException(code: 'failed');
        }
        return {};
      });
      Future<Map> invoke(String action, String id) => business.androidCall(
        'hostManagement',
        {'page': 'serviceCatalog', 'action': action, 'id': id},
      );
      await expectLater(
        invoke('install', 'grant-1'),
        throwsA(isA<PlatformException>()),
      );
      await invoke('resolve', 'service');
      await expectLater(
        invoke('install', 'grant-1'),
        throwsA(isA<PlatformException>()),
      );
      await expectLater(
        invoke('install', 'grant-1'),
        throwsA(isA<PlatformException>()),
      );
      await invoke('resolve', 'service');
      await invoke('cancel', 'service');
      await expectLater(
        invoke('install', 'grant-1'),
        throwsA(isA<PlatformException>()),
      );
      expect(installed, 1);
    },
  );

  test('device catalog can only advance with the server cursor and drops it on cancel', () async {
    state['capabilities'] = ['androidPlugins', 'flutterPages'];
    await business.refresh();
    const port = MethodChannel('phub/device/v1');
    addTearDown(() => messenger.setMockMethodCallHandler(port, null));
    final sent = <Object?>[];
    messenger.setMockMethodCallHandler(port, (call) async {
      final args = call.arguments as Map;
      if (args['action'] == 'cancel') return {};
      expect(args['action'], 'catalog');
      sent.add(args['cursor']);
      return {'services': [], 'nextCursor': 'page-${sent.length}'};
    });
    Future<Map> invoke(String action, {String? cursor}) => business.androidCall(
      'hostManagement',
      {'page': 'serviceCatalog', 'action': action, 'cursor': ?cursor},
    );
    await invoke('catalog');
    await expectLater(
      invoke('more', cursor: 'forged'),
      throwsA(isA<PlatformException>()),
    );
    await invoke('more');
    await invoke('cancel');
    await expectLater(invoke('more'), throwsA(isA<PlatformException>()));
    expect(sent, [null, 'page-1']);
  });

  test('cloud errors distinguish rate limits, credit and availability', () {
    final messages = {
      for (final code in [
        'payment_required',
        'rate_limited',
        'provider_unavailable',
        'unknown',
      ])
        businessError(PlatformException(code: code)),
    };
    expect(messages, hasLength(4));
  });

  test('market filters the verified catalog and never trusts a private installation', () async {
    native['market'] = (_) => [
      for (final build in ['A', 'B'])
        {
          'id': build,
          'title': 'Demo',
          'kind': 'Godot',
          'installed': true,
          'private': build == 'A',
        },
      {'id': 'c', 'title': 'nothing'},
    ];
    final rows = await business.items(false, ' goDOT ');
    expect(rows.map((r) => r.id), ['A', 'B']);
    expect(rows.map((r) => r.installed), [false, true]);
    await expectLater(
      business.items(false, 'a' * 257),
      throwsA(isA<PlatformException>()),
    );
  });
  test(
    'download inventory rejects ambiguous handles and sorts latest first',
    () async {
      native['downloads'] = (_) => [
        {'id': 'a', 'title': 'older', 'verifiedAt': 10},
        {'id': 'b', 'title': 'newer', 'verifiedAt': 20},
      ];
      expect((await business.items(true, '')).map((r) => r.id), ['b', 'a']);
      native['downloads'] = (_) => [
        {'id': 'a', 'title': 'one'},
        {'id': 'a', 'title': 'two'},
      ];
      await expectLater(
        business.items(true, ''),
        throwsA(isA<PlatformException>()),
      );
    },
  );

  test(
    'replays list sorts all platform snapshots and rejects stale deletion',
    () async {
      state['capabilities'] = ['flutterPages'];
      await business.refresh();
      native['hostManagement'] = (_) => {
        'items': [
          {'id': 'old', 'created': 2},
          {'id': 'new', 'created': 3},
        ],
      };
      const page = {'page': 'apps.replays'};
      final list = await business.androidCall('hostManagement', {
        ...page,
        'action': 'list',
      });
      expect(list['items'].first['id'], 'new');
      await expectLater(
        business.androidCall('hostManagement', {
          ...page,
          'action': 'delete',
          'id': 'other',
        }),
        throwsA(isA<PlatformException>()),
      );
      expect(requests('hostManagement'), hasLength(1));
    },
  );

  test('replay cannot save an unoffered seat or step', () async {
    state['capabilities'] = ['flutterPages'];
    await business.refresh();
    native['hostManagement'] = (_) => {
      'step': 2,
      'count': 4,
      'offers': [
        {'seat': 'A'},
      ],
    };
    const page = {'page': 'apps.replays', 'id': 'game', 'step': 2};
    await business.androidCall('hostManagement', {...page, 'action': 'read'});
    for (final (seat, step) in [('B', 2), ('A', 3)]) {
      await expectLater(
        business.androidCall('hostManagement', {
          ...page,
          'action': 'saveMemory',
          'step': step,
          'seat': seat,
          'text': 'note',
        }),
        throwsA(isA<PlatformException>()),
      );
    }
    expect(requests('hostManagement'), hasLength(1));
  });

  test('grant changes are sent once and reload the current account', () async {
    state['capabilities'] = ['accountPages', 'profile.auth'];
    await business.refresh();
    var calls = 0;
    native['hostAccount'] = (_) {
      calls++;
      if (calls == 2) return {'ok': true};
      return {
        'grants': [
          if (calls == 1)
            {
              'appId': 'one',
              'name': 'App',
              'granted': ['auth_base'],
            },
        ],
      };
    };
    await business.androidCall('hostAccount', {
      'page': 'profile.auth',
      'action': 'read',
    });
    final value = await business.androidCall('hostAccount', {
      'page': 'profile.auth',
      'action': 'revoke',
      'appId': 'one',
      'permission': 'auth_base',
    });
    expect(value['grants'], isEmpty);
    expect(calls, 3);
    await expectLater(
      business.androidCall('hostAccount', {
        'page': 'profile.auth',
        'action': 'marketLogin',
        'enabled': true,
      }),
      throwsA(isA<PlatformException>()),
    );
    expect(calls, 3);
  });

  test(
    'Google login cannot be requested when the login page did not offer it',
    () async {
      state['capabilities'] = ['accountPages', 'login'];
      state['signedIn'] = false;
      await business.refresh();
      native['hostAccount'] = (_) => {'google': false};
      await business.androidCall('hostAccount', {
        'page': 'login',
        'action': 'read',
      });
      await expectLater(
        business.androidCall('hostAccount', {
          'page': 'login',
          'action': 'google',
        }),
        throwsA(isA<PlatformException>()),
      );
      expect(requests('hostAccount'), hasLength(1));
    },
  );

  test('only the current grant list authorizes revocation', () async {
    state['capabilities'] = ['flutterPages'];
    await business.refresh();
    native['hostAccount'] = (_) => {
      'grants': [
        {
          'appId': 'a',
          'name': 'A',
          'granted': ['auth_base', 'auth_user'],
        },
      ],
    };
    const action = {
      'page': 'profile.auth',
      'action': 'revoke',
      'appId': 'a',
      'permission': 'auth_user',
    };
    await business.androidCall('hostAccount', {
      'page': 'profile.auth',
      'action': 'read',
    });
    await expectLater(
      business.androidCall('hostAccount', {
        ...action,
        'permission': 'auth_phone',
      }),
      throwsA(isA<PlatformException>()),
    );
    state['scope'] = 'owner:2';
    await business.refresh();
    await expectLater(
      business.androidCall('hostAccount', action),
      throwsA(isA<PlatformException>()),
    );
    expect(requests('hostAccount'), hasLength(1));
  });

  test('recovery transmits no password or resume intent and preferences reject invalid choices', () async {
    state['capabilities'] = ['flutterPages'];
    state['signedIn'] = false;
    await business.refresh();
    native['hostAccount'] = (_) => {};
    native['hostSettings'] = (_) => {};
    await business.androidCall('hostAccount', {
      'page': 'login',
      'action': 'recover',
      'email': ' test@example.com ',
      'password': 'discard',
      'resumeMarket': true,
    });
    expect(requests('hostAccount').single.arguments, {
      'scope': 'owner:1',
      'page': 'login',
      'action': 'recover',
      'email': 'test@example.com',
    });
    await expectLater(
      business.androidCall('hostSettings', {
        'page': 'profile.language',
        'action': 'set',
        'value': 'dark',
      }),
      throwsA(isA<PlatformException>()),
    );
    expect(requests('hostSettings'), isEmpty);
  });

  test(
    'service inventory groups only a unique identical retired protocol',
    () async {
      state['capabilities'] = ['androidPlugins', 'services'];
      await business.refresh();
      final rows = [
        for (final id in ['legacy', 'new'])
          {
            'id': id,
            'title': id,
            'device': true,
            'retired': id == 'legacy',
            'apiVersion': 1,
            'apiDigest': 'api',
            'profileDigest': 'profile',
            'version': id,
          },
      ];
      native['services'] = (_) => rows;
      expect(
        (await business.connectedItems(true)).single['legacyId'],
        'legacy',
      );
      rows.add({...rows.last, 'id': 'another'});
      expect(await business.connectedItems(true), hasLength(3));
    },
  );

  test('account reset drops an old history error and a fresh read retries the same owner', () async {
    final delayed = Completer<List>();
    native['history'] = (args) =>
        args['scope'] == 'owner:1' ? delayed.future : history('new');
    final pending = business.selectRole('b');
    await Future<void>.delayed(Duration.zero);
    state['scope'] = 'owner:2';
    await business.refresh();
    delayed.completeError(PlatformException(code: 'offline'));
    await pending;
    expect(business.messages.single.text, 'new');
    expect(business.error, isNull);
    native['history'] = (_) => throw PlatformException(code: 'offline');
    await business.selectRole('b');
    expect(business.error, isNotNull);
    native['history'] = (_) => history('retried');
    await business.refresh();
    expect(business.messages.single.text, 'retried');
    expect(business.error, isNull);
  });

  test('a committed install retires both inventories and blocks conflicting removals', () async {
    native['market'] = (_) => [
      {'id': 'offer', 'target': 'app', 'title': 'update', 'available': true},
    ];
    native['downloads'] = (_) => [
      {'id': 'old', 'target': 'app', 'title': 'old'},
    ];
    final done = Completer<bool>();
    native['download'] = (_) => done.future;
    native['remove'] = (_) => true;
    await business.items(true, '');
    await business.items(false, '');
    final install = business.changeItem(false, 'offer');
    await expectLater(
      business.changeItem(true, 'old'),
      throwsA(isA<PlatformException>()),
    );
    done.complete(true);
    expect(await install, isTrue);
    await expectLater(
      business.changeItem(true, 'old'),
      throwsA(isA<PlatformException>()),
    );
    expect(requests('remove'), isEmpty);
  });

  test('an old install cannot invalidate another owner’s inventory', () async {
    native['market'] = (_) => [
      {'id': 'offer', 'target': 'app', 'title': 'update', 'available': true},
    ];
    final done = Completer<bool>();
    native['download'] = (_) => done.future;
    await business.items(false, '');
    final install = business.changeItem(false, 'offer');
    state['scope'] = 'owner:next';
    await business.refresh();
    await business.items(false, '');
    done.complete(true);
    await expectLater(install, throwsA(isA<PlatformException>()));
    native['download'] = (_) => true;
    expect(await business.changeItem(false, 'offer'), isTrue);
  });

  test(
    'market snapshots cannot install stale offers or remove unlisted records',
    () async {
      final old = Completer<List>();
      native['market'] = (args) => args['query'] == 'old'
          ? old.future
          : [
              {'id': 'new', 'title': 'new', 'available': true},
            ];
      native['download'] = (_) => true;
      native['remove'] = (_) => true;
      final first = business.items(false, 'old');
      await business.items(false, 'new');
      old.complete([
        {'id': 'old', 'title': 'old', 'available': true},
      ]);
      await expectLater(first, throwsA(isA<PlatformException>()));
      for (final (remove, id) in [(false, 'old'), (true, 'new')]) {
        await expectLater(
          business.changeItem(remove, id),
          throwsA(isA<PlatformException>()),
        );
      }
      final done = Completer<bool>();
      native['download'] = (_) => done.future;
      final install = business.changeItem(false, 'new');
      await expectLater(
        business.changeItem(false, 'new'),
        throwsA(isA<PlatformException>()),
      );
      done.complete(true);
      expect(await install, true);
      expect(requests('download'), hasLength(1));
      expect(requests('remove'), isEmpty);
      state['scope'] = 'owner:2';
      await business.refresh();
      await expectLater(
        business.changeItem(false, 'new'),
        throwsA(isA<PlatformException>()),
      );
    },
  );

  test('expired account reads retire grants and never retry a write', () async {
    state['capabilities'] = ['flutterPages'];
    await business.refresh();
    native['hostAccount'] = (_) => {
      'grants': [
        {
          'appId': 'a',
          'name': 'A',
          'granted': ['auth_base'],
        },
      ],
    };
    await business.androidCall('hostAccount', {
      'page': 'profile.auth',
      'action': 'read',
    });
    native['hostAccount'] = (_) =>
        throw PlatformException(code: 'unauthorized');
    await expectLater(
      business.androidCall('hostAccount', {
        'page': 'profile.redeem',
        'action': 'redeem',
        'code': 'valid',
      }),
      throwsA(isA<PlatformException>()),
    );
    native['hostAccount'] = (_) => {};
    await expectLater(
      business.androidCall('hostAccount', {
        'page': 'profile.auth',
        'action': 'revoke',
        'appId': 'a',
        'permission': 'auth_base',
      }),
      throwsA(isA<PlatformException>()),
    );
    expect(requests('hostAccount'), hasLength(2));
  });

  test('profile writes require a revision and exactly one avatar operation at most', () async {
    state['capabilities'] = ['flutterPages'];
    await business.refresh();
    native['hostAccount'] = (_) => {};
    const draft = {
      'page': 'profile.profile',
      'action': 'save',
      'name': ' a ',
      'bio': ' b ',
      'version': 'v2',
    };
    for (final extra in [
      {'version': ''},
      {'selection': 'photo', 'remove': true},
      {'bio': 'x' * 201},
    ]) {
      await expectLater(
        business.androidCall('hostAccount', {...draft, ...extra}),
        throwsA(isA<PlatformException>()),
      );
    }
    await business.androidCall('hostAccount', {...draft, 'ignored': 'unused'});
    expect(requests('hostAccount').single.arguments, {
      ...draft,
      'scope': 'owner:1',
      'name': 'a',
      'bio': 'b',
    });
  });

  test(
    'a temporary state failure restores drafts only for the verified owner',
    () async {
      business.draft = 'keep';
      final read = native['state']!;
      native['state'] = (_) => throw PlatformException(code: 'failed');
      await business.refresh();
      expect(business.ready, isFalse);
      expect(business.draft, isEmpty);
      native['state'] = read;
      await business.refresh();
      expect(business.draft, 'keep');
      native['state'] = (_) => throw PlatformException(code: 'failed');
      await business.refresh();
      state['scope'] = 'owner:2';
      native['state'] = read;
      await business.refresh();
      expect(business.draft, isEmpty);
      state['scope'] = 'owner:1';
      await business.refresh();
      expect(business.draft, isEmpty);
    },
  );

  test('private commands use a scoped receipt and never reach context, transport or history', () async {
    business.dispose();
    business = Business(createStore: store, createTransport: transport);
    state['roles'] = [
      {'id': 'phub.builtin.xiaopi', 'name': '小皮'},
    ];
    state['privateServices'] = [
      {
        'id': 'counter',
        'command': '/Points',
        'reply': '得分 {0}',
        'minimum': 0,
        'maximum': 99,
      },
    ];
    state['engine'] = 'custom';
    state['customReady'] = true;
    await business.refresh();
    for (final command in ['/score', '  /pOiNtS  ', '/Points']) {
      await business.send(command);
      expect(business.error, isNotNull);
    }
    expect(requests('readCounter'), isEmpty);
    state['engine'] = 'local';
    await business.refresh();
    await business.send('/Points');
    expect(requests('readCounter'), isEmpty);
    business.score = {'serviceId': 'counter', 'session': 'A', 'reading': true};
    native['readCounter'] = (args) => {'value': 7, 'answer': '8'};
    await business.send('/Points');
    expect(business.error, isNotNull);
    native['readCounter'] = (args) => {'value': 100, 'answer': '100'};
    await business.send('/Points');
    expect(business.error, isNotNull);
    native['readCounter'] = (args) {
      business.score = null;
      return {'value': 7, 'answer': '7'};
    };
    await business.send('/Points');
    expect(business.error, isNotNull);
    business.score = {'serviceId': 'counter', 'session': 'B', 'reading': true};
    native['readCounter'] = (args) => {'value': 7, 'answer': '7'};
    await business.send('/Points');
    expect(business.error, isNull);
    expect(business.messages.last.text, '得分 7');
    expect(business.messages.last.temporary, isTrue);
    expect(business.messages.reversed.skip(1).first.temporary, isTrue);
    expect(requests('readCounter'), hasLength(4));
    final payload = requests('readCounter').last.arguments as Map;
    expect(payload['serviceId'], 'counter');
    expect(payload['session'], 'B');
    for (final key in [
      'text',
      'history',
      'scene',
      'system',
      'attachment',
      'prompt',
    ]) {
      expect(payload.containsKey(key), isFalse);
    }
    for (final method in [
      'roleData',
      'modelAccess',
      'fixtureGenerate',
      'append',
      'speakText',
    ]) {
      expect(requests(method), isEmpty);
    }
  });

  test(
    'native context and matching deltas pass through a real Rig session once',
    () async {
      business.dispose();
      native['history'] = (_) => [
        {'role': 'user', 'text': '上个问题'},
        {'role': 'assistant', 'text': '历史回答'},
      ];
      business = Business(createStore: store, createTransport: transport);
      await business.refresh();
      final pieces = <String>[];
      business.streaming.addListener(() => pieces.add(business.partial));
      native['roleData'] = (args) => {
        'role': args['role'],
        'name': 'Alice',
        'prompt': '言简意赅',
        'scenarioEdit': '下雪',
        'revision': 5,
        'engine': 'local',
      };
      native['fixtureGenerate'] = (args) async {
        await delta(args['requestId'], '雪');
        await delta(args['requestId'], '停了');
        return {'text': '雪停了'};
      };
      await business.send('天气如何');
      expect(business.error, isNull);
      expect(requests('roleData').single.arguments['scope'], 'owner:1');
      final args = requests('fixtureGenerate').single.arguments as Map;
      expect(args['system'], contains('言简意赅'));
      expect(args['system'], contains('下雪'));
      expect(args['system'], contains('以当前角色的身份'));
      expect(args['history'], hasLength(2));
      expect(args['contextRevision'], 5);
      expect(args['modelText'], '天气如何');
      expect(pieces, ['雪', '雪停了']);
      expect(business.messages.last.text, '雪停了');
      expect(business.messages.last.steps.single.phase, StepPhase.done);
      expect(business.streaming.text, isEmpty);
    },
  );

  test('chat rechecks background work after leaving model settings', () async {
    state['capabilities'] = ['flutterPages', 'profile.model'];
    await business.refresh();
    var working = true;
    native['hostSettings'] = (args) {
      expect(args['page'], 'profile.model');
      return {'working': working};
    };
    native['settings'] = (_) => true;
    await business.androidCall('hostSettings', {
      'page': 'profile.model',
      'action': 'benchmark',
      'id': 'qwen',
    });
    Future<void> select() => business.configure({'engine': 'local'});
    await expectLater(
      select(),
      throwsA(isA<PlatformException>().having((e) => e.code, 'code', 'busy')),
    );
    expect(requests('settings'), isEmpty);
    working = false;
    await select();
    expect(requests('hostSettings').map((e) => e.arguments['action']), [
      'benchmark',
      'read',
      'read',
    ]);
    expect(requests('settings'), hasLength(1));
  });

  test(
    'engine selection excludes concurrent transfers until written',
    () async {
      state['capabilities'] = ['flutterPages', 'profile.model'];
      await business.refresh();
      final pending = Completer<bool>();
      native['settings'] = (_) => pending.future;
      native['hostSettings'] = (_) => {'working': true};
      final selecting = business.configure({'engine': 'local'});
      await Future<void>.delayed(Duration.zero);
      try {
        await expectLater(
          business.androidCall('hostSettings', {
            'page': 'profile.model',
            'action': 'download',
            'id': 'qwen',
          }),
          throwsA(
            isA<PlatformException>().having((e) => e.code, 'code', 'busy'),
          ),
        );
        expect(requests('hostSettings'), isEmpty);
      } finally {
        pending.complete(true);
        await selecting;
      }
    },
  );

  test('model selection rejects stale and unknown routes before cancelling or writing', () async {
    native['settings'] = (args) {
      state['engine'] = args['engine'];
      return true;
    };
    state.addAll({
      'models': {
        'local': 'Qwen lite',
        'cloud': 'cloud-demo',
        'custom': 'my-api',
      },
      'signedIn': false,
      'cloudReady': true,
      'customReady': false,
      'localReady': false,
    });
    await business.refresh();
    expect(business.cloudReady, false);
    Future<void> refused(String engine, String code) => expectLater(
      business.configure({'engine': engine}),
      throwsA(isA<PlatformException>().having((e) => e.code, 'code', code)),
    );
    await refused('cloud', 'unauthorized');
    await refused('custom', 'unavailable');
    await refused('bad', 'invalid');
    await refused('local', 'model_missing');
    expect(requests('settings'), isEmpty);
    expect(requests('cancel'), isEmpty);
    state.addAll({'signedIn': true, 'customReady': true, 'localReady': true});
    await business.refresh();
    for (final engine in ['custom', 'cloud', 'local']) {
      await business.configure({'engine': engine});
      expect(business.model, (state['models'] as Map)[engine]);
    }
    expect(requests('settings'), hasLength(3));
  });

  test(
    'guest inventory can edit local roles and protects the built-in role',
    () async {
      state['capabilities'] = ['flutterPages', 'roles'];
      await business.refresh();
      native['hostRoles'] = (_) => {
        'rows': [
          {'id': 'builtin', 'builtin': true},
          {'id': 'local:guest', 'name': 'Guest'},
        ],
      };
      final page = await business.androidCall('hostRoles', {
        'page': 'roles',
        'action': 'list',
      });
      final rows = page['rows'] as List;
      expect(rows.first['builtin'], isTrue);
      expect(rows.first['local'], isTrue);
      expect(rows.last['local'], isTrue);
      expect(rows.last['editable'], isTrue);
    },
  );

  test(
    'role pages retain first cards, merge tags and reject stale cursors',
    () async {
      state['capabilities'] = ['localRoles'];
      await business.refresh();
      final cursors = <Object?>[];
      native['hostRoles'] = (args) {
        cursors.add(args['cursor']);
        return {
          'rows': [
            if (cursors.length == 1)
              {
                'id': 'one',
                'tags': ['#Music', '已下载'],
              },
            {'id': 'two', 'name': cursors.length == 1 ? 'old' : 'new'},
          ],
          if (cursors.length == 1) ...{
            'nextCursor': 'page2',
            'labels': [
              {
                'target_id': 'one',
                'tags': ['music', 'Hi'],
              },
            ],
            'reactions': [
              {'id': 'one', 'liked': true, 'likes': 2},
            ],
          },
        };
      };
      Future<Map> list(bool more) => business.androidCall('hostRoles', {
        'page': 'role.directory',
        'action': 'list',
        'more': more,
      });
      expect((await list(false))['more'], true);
      final page = await list(true);
      final rows = page['rows'] as List;
      expect(rows.map((r) => r['id']), ['one', 'two']);
      expect(rows.first['tags'], ['Music', 'Hi']);
      expect(rows.first['likes'], 2);
      expect(rows.last['name'], 'new');
      expect(page['more'], false);
      await expectLater(list(true), throwsA(isA<PlatformException>()));
      await list(false);
      state['scope'] = 'owner:2';
      await business.refresh();
      await expectLater(list(true), throwsA(isA<PlatformException>()));
      expect(cursors, [null, 'page2', null]);
    },
  );

  test('directory presentation joins installed fields only by role id and rejects remote authority', () async {
    state['capabilities'] = ['localRoles'];
    await business.refresh();
    native['hostRoles'] = (_) => {
      'rows': [
        {
          'id': 'two',
          'name': 'B',
          'local': true,
          'editable': true,
          'builtin': true,
          'revision': 'fake',
        },
        {'id': 'one', 'name': 'A', 'likes': 14, 'prompt': 'server'},
      ],
      'installedRows': [
        {
          'id': 'one',
          'name': 'edited',
          'revision': '42',
          'prompt': 'mine',
          'greeting': 'hi',
          'likes': 0,
        },
        {'id': 'local:hidden', 'name': 'private'},
      ],
      'nextCursor': 'continuation',
    };
    final page = await business.androidCall('hostRoles', {
      'page': 'role.directory',
      'action': 'list',
    });
    expect(page['more'], true);
    expect(page.containsKey('installedRows'), false);
    final rows = page['rows'] as List;
    expect(rows.length, 2);
    expect(rows.first['local'], false);
    expect(rows.first['editable'], false);
    expect(rows.first['builtin'], false);
    expect(rows.first.containsKey('revision'), false);
    expect(rows.last['name'], 'edited');
    expect(rows.last['prompt'], 'mine');
    expect(rows.last['greeting'], 'hi');
    expect(rows.last['revision'], '42');
    expect(rows.last['likes'], 14);
    expect(rows.last['editable'], true);
  });

  test(
    'directory writes reject guests, local IDs, and stale installs before IO',
    () async {
      state['capabilities'] = ['localRoles'];
      native['hostRoles'] = (_) => {};
      Future<void> denied(String action, String id, String code) async {
        await expectLater(
          business.androidCall('hostRoles', {
            'page': 'role.directory',
            'action': action,
            'id': id,
          }),
          throwsA(isA<PlatformException>().having((e) => e.code, 'code', code)),
        );
      }

      await business.refresh();
      await denied('install', 'local:draft', 'invalid');
      await denied('update', 'missing', 'invalid');
      await denied('install', 'a', 'invalid');
      state['signedIn'] = false;
      await business.refresh();
      await denied('install', 'remote', 'unauthorized');
      expect(requests('hostRoles'), isEmpty);
    },
  );

  test('only one role write may commit and a delayed result cannot cross account scopes', () async {
    state['capabilities'] = ['localRoles'];
    await business.refresh();
    final gate = Completer<Map>();
    native['hostRoles'] = (_) => gate.future;
    const args = {
      'page': 'role.edit',
      'action': 'save',
      'id': 'a',
      'revision': 'v2',
    };
    final pending = business.androidCall('hostRoles', args);
    final retry = business.androidCall('hostRoles', args);
    final outcomes = Future.wait(
      [pending, retry].map((future) async {
        try {
          await future;
          return 'committed';
        } on PlatformException catch (e) {
          return e.code;
        }
      }),
    );
    state['scope'] = 'owner:2';
    await business.refresh();
    gate.complete({});
    expect(await outcomes, ['account_changed', 'busy']);
    expect(requests('hostRoles'), hasLength(1));
  });

  test('only Rust history survives restart and model access never sees prompt data', () async {
    final directory = await Directory.systemTemp.createTemp('phub-business-');
    addTearDown(() => directory.delete(recursive: true));
    state['storageKey'] = 'stable-account';
    state['chatDirectory'] = directory.path;
    state['voice'] = false;
    native['roleData'] = (args) => {
      'name': 'Alice',
      'role': args['role'],
      'prompt': '角色修改',
      'revision': 'editor-v3',
      'engine': 'local',
    };
    native['history'] = (_) => [
      {'role': 'user', 'text': 'old'},
      {'role': 'assistant', 'text': 'legacy'},
    ];
    native['fixtureGenerate'] = (args) {
      expect(args['system'], contains('角色修改'));
      expect(args['history'], isEmpty);
      return {'text': 'new answer'};
    };
    calls.clear();
    native['modelAccess'] = (_) => {'path': '/test.gguf', 'profile': 'qwen'};
    Future<void> restart() async {
      business.dispose();
      business = Business(
        createTransport: () => FixtureTransport(handle, checkAccess: true),
      );
      await business.refresh();
      expect(business.error, isNull);
    }

    await restart();
    await business.send('new question');
    expect(business.error, isNull);
    await restart();
    expect(business.messages.map((m) => m.text), [
      'new question',
      'new answer',
    ]);
    await business.send('/time');
    expect(business.error, isNull);
    expect(requests('fixtureGenerate'), hasLength(1));
    expect(requests('history'), isEmpty);
    expect(
      (requests('modelAccess').single.arguments as Map).keys,
      unorderedEquals([
        'engine',
        'role',
        'requestId',
        'hasImage',
        'scope',
        'revision',
      ]),
    );
    expect(requests('modelAccess').single.arguments['revision'], 'editor-v3');
    await restart();
    expect(business.messages.last.steps.last.name, 'local_time');
    expect(business.messages, hasLength(4));
    state['scope'] = 'owner:2';
    state['storageKey'] = 'other-account';
    await business.refresh();
    expect(business.messages, isEmpty);
  });

  test('stream deltas and typing stay local to the conversation', () async {
    final response = Completer<Map>();
    native['fixtureGenerate'] = (_) => response.future;
    var updates = 0;
    business.addListener(() => updates++);
    business.draft = 'hello';
    final typing = updates;
    final turn = business.send('hello');
    final before = updates;
    agent.status(const ChatStep('role-chat', StepPhase.done));
    expect(business.chatStatus.value.single.name, 'role-chat');
    await delta(requests('fixtureGenerate').single.arguments['requestId'], 'a');
    expect(business.streaming.text, 'a');
    final during = updates;
    response.complete({'text': 'answer'});
    await turn;
    expect(typing, 0);
    expect(during, before);
    expect(business.streaming.text, isEmpty);
  });

  test(
    'Lexicon import validates before installation and preserves the switch',
    () async {
      state['capabilities'] = [
        'hostPreferences',
        'profile.lexicon',
        'chatScene',
      ];
      await business.refresh();
      final csv = utf8.encode('关键词,回复\n加油|鼓励,稳住');
      final actions = <String>[];
      native['hostSettings'] = (args) {
        expect(args['page'], 'profile.lexicon');
        expect(args['scope'], 'owner:1');
        actions.add(args['action'] as String);
        if (args['action'] == 'import') return {'csv': csv};
        if (args['action'] == 'install') {
          expect(args['csv'], orderedEquals(csv));
        }
        return {
          'enabled': args['action'] != 'install',
          if (args['action'] != 'remove') 'csv': csv,
        };
      };
      Future<Map> settings(String action) =>
          business.androidCall('hostSettings', {
            'page': 'profile.lexicon',
            'action': action,
            if (action == 'set') 'enabled': true,
          });
      final imported = await settings('import');
      expect(imported['count'], 2);
      expect(imported['enabled'], false);
      expect((await settings('set'))['enabled'], true);
      final removed = await settings('remove');
      expect(removed['count'], 0);
      expect(removed['enabled'], true);
      expect(actions, ['import', 'install', 'set', 'remove']);
      await expectLater(settings('install'), throwsA(isA<PlatformException>()));
    },
  );

  test(
    'Lexicon import keeps the last valid file and never crosses owners',
    () async {
      state['capabilities'] = [
        'hostPreferences',
        'profile.lexicon',
        'chatScene',
      ];
      await business.refresh();
      final pick = Completer<Map>();
      native['hostSettings'] = (args) => switch (args['action']) {
        'read' => {'enabled': true, 'csv': utf8.encode('蓝莓派,香喷喷')},
        'import' => pick.future,
        _ => throw StateError('unexpected write'),
      };
      native['fixtureGenerate'] = (_) => {'text': '模型答复'};
      Future<Map> settings(String action) => business.androidCall(
        'hostSettings',
        {'page': 'profile.lexicon', 'action': action},
      );
      expect((await settings('read'))['count'], 1);
      pick.complete({'csv': utf8.encode('关键词,回复\n蓝莓派,<bad>')});
      expect((await settings('import'))['badRow'], 2);
      await business.send('蓝莓派');
      final args = requests('fixtureGenerate').single.arguments as Map;
      expect(args['scene'], contains('香喷喷'));
      expect(business.messages.last.text, '模型答复');
      final delayed = Completer<Map>();
      native['hostSettings'] = (_) => delayed.future;
      final pending = settings('import');
      state['scope'] = 'owner:2';
      await business.refresh();
      delayed.complete({'csv': utf8.encode('蓝莓派,另一个示例')});
      await expectLater(pending, throwsA(isA<PlatformException>()));
      native['hostSettings'] = (_) => {'enabled': false};
      await business.send('蓝莓派');
      expect(
        (requests('fixtureGenerate').last.arguments as Map).containsKey(
          'scene',
        ),
        isFalse,
      );
    },
  );

  test(
    'streams only matching deltas and commits the final text once',
    () async {
      final reply = Completer<Map>();
      native['fixtureGenerate'] = (_) => reply.future;
      business.draft = ' hello ';
      final pending = business.send(business.draft);
      await business.send('duplicate');
      final args = requests('fixtureGenerate').single.arguments as Map;
      final id = args['requestId'] as String;
      expect(args, {
        'scope': 'owner:1',
        'role': 'a',
        'requestId': id,
        'engine': 'local',
        'text': 'hello',
      });
      expect(business.busy, isTrue);
      expect(business.draft, isEmpty);
      await delta('old', 'wrong turn');
      await delta(id, '你');
      await delta(id, '好');
      expect(business.partial, '你好');
      expect(business.messages.last.role, 'user');
      reply.complete({'text': '你好！'});
      await pending;
      await delta(id, 'late');
      expect(business.messages.map((line) => line.text), [
        'owner:1/a',
        'hello',
        '你好！',
      ]);
      expect(business.partial, isEmpty);
      expect(business.busy, isFalse);
    },
  );

  test(
    'cancellation restores a draft and ignores replies during the next turn',
    () async {
      final first = Completer<Map>();
      native['fixtureGenerate'] = (_) => first.future;
      final pending = business.send('old');
      final id =
          requests('fixtureGenerate').single.arguments['requestId'] as String;
      final oldAgent = agent;
      oldAgent.status(
        const ChatStep('local_time', StepPhase.running, tool: true),
      );
      await delta(id, 'partial');
      await business.cancel();
      expect(business.chatStatus.value, isEmpty);
      expect(requests('cancel').single.arguments, {
        'scope': 'owner:1',
        'requestId': id,
      });
      expect(business.draft, 'old');
      expect(business.messages.single.text, 'owner:1/a');
      final second = Completer<Map>();
      native['fixtureGenerate'] = (_) => second.future;
      final next = business.send('new');
      first.complete({'text': 'old answer'});
      await pending;
      oldAgent.status(const ChatStep('local_time', StepPhase.done, tool: true));
      expect(business.chatStatus.value, isEmpty);
      await delta(id, 'old delta');
      expect(business.partial, isEmpty);
      expect(business.busy, isTrue);
      second.complete({'text': 'new answer'});
      await next;
      expect(business.messages.map((line) => line.text), [
        'owner:1/a',
        'new',
        'new answer',
      ]);
    },
  );

  test(
    'drafts are per role and stale history cannot replace the selected thread',
    () async {
      business.draft = 'a draft';
      final delayed = Completer<List>();
      native['history'] = (args) =>
          args['role'] == 'b' ? delayed.future : history('current');
      final pending = business.selectRole('b');
      await Future<void>.delayed(Duration.zero);
      expect(business.roleId, 'b');
      expect(business.draft, isEmpty);
      business.draft = 'b draft';
      await business.selectRole('a');
      delayed.complete(history('stale'));
      await pending;
      expect(business.draft, 'a draft');
      expect(business.messages.single.text, 'current');
      expect(business.loadingHistory, isFalse);
      await business.selectRole('unknown');
      expect(business.roleId, 'a');
    },
  );

  test('history expands to a bounded window and clear targets only the selected role', () async {
    native['history'] = (args) => history('row', args['limit'] as int);
    native['clear'] = (_) => true;
    await business.refresh();
    expect(business.hasMore, isTrue);
    for (var i = 0; i < 5; i++) {
      await business.moreHistory();
    }
    expect(business.messages, hasLength(200));
    expect(business.hasMore, isFalse);
    expect(requests('history').skip(1).map((e) => e.arguments['limit']), [
      50,
      100,
      150,
      200,
    ]);
    await business.clear();
    expect(requests('clear').single.arguments, {
      'scope': 'owner:1',
      'role': 'a',
    });
    expect(business.messages, isEmpty);
  });

  test('native identity change cancels the previous turn and invalidates all drafts', () async {
    business.draft = 'private a';
    await business.selectRole('b');
    final reply = Completer<Map>();
    native['fixtureGenerate'] = (_) => reply.future;
    final pending = business.send('private b');
    final id =
        requests('fixtureGenerate').single.arguments['requestId'] as String;
    await delta(id, 'private partial');
    state['scope'] = 'owner:2';
    await deliver('stateChanged');
    expect(requests('cancel').single.arguments, {
      'scope': 'owner:1',
      'requestId': id,
    });
    reply.complete({'text': 'old owner reply'});
    await pending;
    await delta(id, 'old owner delta');
    expect(business.scope, 'owner:2');
    expect(business.roleId, 'a');
    expect(business.messages.single.text, 'owner:2/a');
    expect(business.partial, isEmpty);
    expect(business.draft, isEmpty);
    await business.selectRole('b');
    expect(business.draft, isEmpty);
  });

  test(
    'logout clears private state and rejects a late market response',
    () async {
      final results = Completer<List>();
      native['market'] = (_) => results.future;
      native['logout'] = (_) {
        state['scope'] = 'guest:1';
        state['signedIn'] = false;
        state['capabilities'] = <String>[];
        return true;
      };
      final pending = business.items(false, 'game');
      business.draft = 'private';
      await business.account('logout');
      expect(requests('market').single.arguments, {
        'scope': 'owner:1',
        'query': 'game',
      });
      expect(requests('logout').single.arguments, {'scope': 'owner:1'});
      expect(business.signedIn, isFalse);
      expect(business.supports('market'), isFalse);
      expect(business.draft, isEmpty);
      expect(business.messages.single.text, 'guest:1/a');
      results.complete([
        {'id': 'download-id', 'title': 'private'},
      ]);
      await expectLater(
        pending,
        throwsA(
          isA<PlatformException>().having(
            (e) => e.code,
            'code',
            'account_changed',
          ),
        ),
      );
    },
  );

  test(
    'an uninstalled role cannot finish writing into its replacement',
    () async {
      final reply = Completer<Map>();
      native['fixtureGenerate'] = (_) => reply.future;
      final pending = business.send('alice question');
      state['roles'] = [
        {'id': 'b', 'name': 'Bob'},
      ];
      await business.refresh();
      reply.complete({'text': 'alice answer'});
      await pending;
      expect(business.roleId, 'b');
      expect(business.messages.map((line) => line.text), ['owner:1/b']);
      expect(business.busy, isFalse);
    },
  );

  test(
    'a logout waiting for turn cancellation must not log out the next owner',
    () async {
      final reply = Completer<Map>();
      final stopped = Completer<bool>();
      native['fixtureGenerate'] = (_) => reply.future;
      native['cancel'] = (_) => stopped.future;
      native['logout'] = (_) => true;
      final turn = business.send('question');
      final logout = business.account('logout');
      expect(requests('cancel'), hasLength(1));
      state['scope'] = 'owner:2';
      await business.refresh();
      stopped.complete(true);
      try {
        await logout;
      } on PlatformException catch (e) {
        expect(e.code, 'account_changed');
      }
      reply.complete({'text': 'old answer'});
      await turn;
      expect(requests('logout'), isEmpty);
      expect(business.scope, 'owner:2');
    },
  );

  test(
    'failed send restores the unsent text without surfacing native details',
    () async {
      native['fixtureGenerate'] = (_) =>
          throw PlatformException(code: 'offline', message: 'secret');
      await business.send('retry');
      expect(business.draft, 'retry');
      expect(business.messages.single.text, 'owner:1/a');
      expect(business.error, isNot(contains('secret')));
      expect(business.busy, isFalse);
    },
  );
  test(
    'separate threads of one role never share context, drafts or deletion',
    () async {
      state['capabilities'] = ['conversations', 'threads', 'newThread'];
      native['conversations'] = (_) => [
        {'role': 'a', 'text': 'default', 'updatedAt': 1},
        {'role': 'a', 'thread': 'other', 'text': 'new', 'updatedAt': 2},
        {'role': 'a', 'thread': 'other', 'text': 'duplicate', 'updatedAt': 1},
        {'role': 'a', 'thread': '', 'text': 'invalid', 'updatedAt': 0},
        {'role': 'deleted', 'thread': 'gone', 'text': 'hidden', 'updatedAt': 0},
      ];
      native['history'] = (a) =>
          (a['thread'] as String? ?? '').startsWith('rig:')
          ? []
          : history(a['thread'] as String? ?? 'original');
      native['fixtureGenerate'] = (a) => {'text': 'reply'};
      native['clear'] = (_) => true;
      await business.refresh();
      expect((await business.conversations()).map((e) => e.text), [
        'default',
        'new',
      ]);
      business.draft = 'home draft';
      expect(await business.newThread('a'), isTrue);
      expect(business.messages, isEmpty);
      final fresh = business.thread;
      expect(fresh, startsWith('rig:'));
      expect(business.draft, isEmpty);
      business.draft = 'second draft';
      await business.selectRole('a');
      expect(business.draft, 'home draft');
      await business.selectRole('a', thread: fresh);
      expect(business.draft, 'second draft');
      await business.selectRole('a', thread: 'other');
      expect(business.messages.single.text, 'other');
      await business.send('hey');
      expect(
        requests('fixtureGenerate').single.arguments.containsKey('thread'),
        isFalse,
      );
      await business.clear();
      expect(requests('clear').single.arguments, {
        'scope': 'owner:1',
        'role': 'a',
        'thread': 'other',
      });
      expect(business.thread, isNull);
      expect(business.messages.single.text, 'original');
      expect(business.draft, 'home draft');
      expect(requests('history').last.arguments.containsKey('thread'), isFalse);
    },
  );
  test(
    'failed or late creation cannot select the default by mistake',
    () async {
      state['capabilities'] = ['threads', 'newThread'];
      await business.refresh();
      await expectLater(
        business.newThread('missing'),
        throwsA(isA<PlatformException>()),
      );
      final pending = business.newThread('a');
      await business.selectRole('b');
      expect(await pending, isFalse);
      expect(business.roleId, 'b');
      expect(business.thread, isNull);
    },
  );
  test(
    'late history in the same role cannot switch the active thread or account',
    () async {
      state['capabilities'] = ['threads'];
      await business.refresh();
      final delayed = Completer<List>();
      native['history'] = (a) => a['thread'] == 'first'
          ? delayed.future
          : history(a['thread'] as String? ?? 'default');
      final pending = business.selectRole('a', thread: 'first');
      await Future<void>.delayed(Duration.zero);
      business.draft = 'draft A';
      await business.selectRole('a', thread: 'second');
      delayed.complete(history('late'));
      await pending;
      expect(business.messages.single.text, 'second');
      expect(business.draft, isEmpty);
      state['scope'] = 'owner:2';
      await business.refresh();
      expect(business.thread, isNull);
      expect(business.draftKeys, isEmpty);
      expect(business.messages.single.text, 'default');
    },
  );
}
