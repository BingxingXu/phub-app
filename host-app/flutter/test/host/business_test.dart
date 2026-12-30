import 'dart:async';
import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/business.dart';

void main() {
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  const channel = MethodChannel('phub/business/v1');
  late Business business;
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

  Future<void> delta(String id, String text, {String scope = 'owner:1'}) =>
      deliver('delta', {'scope': scope, 'requestId': id, 'text': text});

  setUp(() async {
    calls = [];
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
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      final handler = native[call.method];
      if (handler == null) throw UnimplementedError(call.method);
      return handler(call.arguments as Map);
    });
    business = Business();
    await business.refresh();
    expect(business.ready, isTrue);
    expect(business.messages.single.text, 'owner:1/a');
  });

  tearDown(() {
    business.dispose();
    messenger.setMockMethodCallHandler(channel, null);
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

  test('stream deltas and typing stay local to the conversation', () async {
    final response = Completer<Map>();
    native['send'] = (_) => response.future;
    var updates = 0;
    business.addListener(() => updates++);
    business.draft = 'hello';
    final typing = updates;
    final turn = business.send('hello');
    final before = updates;
    await delta(requests('send').single.arguments['requestId'], 'a');
    final during = updates;
    response.complete({'text': 'answer'});
    await turn;
    expect(typing, 0);
    expect(during, before);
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
      native['send'] = (_) => {'text': '模型答复'};
      Future<Map> settings(String action) => business.androidCall(
        'hostSettings',
        {'page': 'profile.lexicon', 'action': action},
      );
      expect((await settings('read'))['count'], 1);
      pick.complete({'csv': utf8.encode('关键词,回复\n蓝莓派,<bad>')});
      expect((await settings('import'))['badRow'], 2);
      await business.send('蓝莓派');
      final args = requests('send').single.arguments as Map;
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
        (requests('send').last.arguments as Map).containsKey('scene'),
        isFalse,
      );
    },
  );

  test(
    'streams only matching deltas and commits the final text once',
    () async {
      final reply = Completer<Map>();
      native['send'] = (_) => reply.future;
      business.draft = ' hello ';
      final pending = business.send(business.draft);
      await business.send('duplicate');
      final args = requests('send').single.arguments as Map;
      final id = args['requestId'] as String;
      expect(args, {
        'scope': 'owner:1',
        'role': 'a',
        'requestId': id,
        'text': 'hello',
      });
      expect(business.busy, isTrue);
      expect(business.draft, isEmpty);
      await delta('old', 'wrong turn');
      await delta(id, 'wrong owner', scope: 'owner:0');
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
      native['send'] = (_) => first.future;
      final pending = business.send('old');
      final id = requests('send').single.arguments['requestId'] as String;
      await delta(id, 'partial');
      await business.cancel();
      expect(requests('cancel').single.arguments, {
        'scope': 'owner:1',
        'requestId': id,
      });
      expect(business.draft, 'old');
      expect(business.messages.single.text, 'owner:1/a');
      final second = Completer<Map>();
      native['send'] = (_) => second.future;
      final next = business.send('new');
      first.complete({'text': 'old answer'});
      await pending;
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

  test(
    'history expands to a bounded window and clear targets only the selected role',
    () async {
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
    },
  );

  test(
    'native identity change cancels the previous turn and invalidates all drafts',
    () async {
      business.draft = 'private a';
      await business.selectRole('b');
      final reply = Completer<Map>();
      native['send'] = (_) => reply.future;
      final pending = business.send('private b');
      final id = requests('send').single.arguments['requestId'] as String;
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
    },
  );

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
      native['send'] = (_) => reply.future;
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
      native['send'] = (_) => reply.future;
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
      native['send'] = (_) =>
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
      native['newThread'] = (_) => 'other';
      native['history'] = (a) => history(a['thread'] as String? ?? 'original');
      native['send'] = (a) => {'text': 'reply'};
      native['clear'] = (_) => true;
      await business.refresh();
      expect((await business.conversations()).map((e) => e.text), [
        'default',
        'new',
      ]);
      business.draft = 'home draft';
      expect(await business.newThread('a'), isTrue);
      expect(business.messages.single.text, 'other');
      expect(business.draft, isEmpty);
      business.draft = 'second draft';
      await business.selectRole('a');
      expect(business.draft, 'home draft');
      await business.selectRole('a', thread: 'other');
      expect(business.draft, 'second draft');
      await business.send('hey');
      expect(requests('send').single.arguments['thread'], 'other');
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
      native['newThread'] = (_) => '';
      await expectLater(
        business.newThread('a'),
        throwsA(isA<PlatformException>()),
      );
      final creation = Completer<String>();
      native['newThread'] = (_) => creation.future;
      final pending = business.newThread('a');
      await business.selectRole('b');
      creation.complete('stale');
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
