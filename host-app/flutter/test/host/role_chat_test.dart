import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/rig_skill.dart';
import 'package:phub_desktop/host/services/role_chat.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  Future<Map> read() async => {
    'role': 'alice',
    'name': 'Alice',
    'original': '默认角色设定',
    'prompt': '只讲冷笑话',
    'scenario': '下雨',
    'scenarioEdit': '下雪',
    'greeting': '开场白',
    'engine': 'local',
    'history': [
      {'role': 'user', 'text': '你好'},
      {'role': 'assistant', 'text': '你好呀'},
    ],
  };
  test(
    'English time question uses the phone clock instead of old turns',
    () async {
      final events = <ChatStep>[];
      final reply = await RoleChatTurn().run(
        {'role': 'alice', 'text': 'What time is it now?'},
        (args) async => {'text': args['toolReply'] ?? 'model guess'},
        (_) {},
        events.add,
        readContext: read,
      );
      expect(events.last.name, 'local_time');
      expect(reply['text'], events.last.result);
    },
  );

  test('role FFI commits the exact MCP response once', () async {
    final turn = RoleChatTurn();
    final labels = <ChatStep>[];
    final chunks = <String>[];
    var calls = 0;
    final result = await turn.run(
      {'role': 'alice', 'text': '现在几点？', 'scene': 'scenario'},
      (args) async {
        calls++;
        expect(args['text'], '现在几点？');
        expect(args['system'], contains('scenario'));
        expect(args['system'], contains('只讲冷笑话'));
        expect(args['system'], contains('下雪'));
        expect(args['system'], isNot(contains('下雨')));
        expect(args['system'], isNot(contains('默认角色设定')));
        expect(args['system'], isNot(contains('开场白')));
        expect(args['history'], (await read())['history']);
        expect(args.containsKey('scene'), isFalse);
        expect(args['toolReply'], matches(RegExp(r'现在是 \d\d:\d\d。')));
        expect(args['system'], contains('以当前角色的身份'));
        return {'text': args['toolReply']};
      },
      chunks.add,
      labels.add,
      readContext: read,
    );
    expect(calls, 1);
    expect(chunks.join(), result['text']);
    expect(labels.last.name, 'local_time');
    expect(labels.last.phase, StepPhase.done);
    expect(labels.last.result, result['text']);
  });

  test(
    'built-in persona and first greeting survive an empty Windows profile',
    () async {
      final row = {
        'role': 'phub.builtin.xiaopi',
        'name': '小皮',
        'greeting': '初次问候',
        'history': [],
      };
      final ctx = await RoleChatContext.load(row, {
        'role': row['role'],
        'text': 'hi',
      });
      expect(ctx.system, contains('企鹅帽'));
      expect(ctx.system, contains('初次问候'));
      expect(ctx.system.split('你是小皮'), hasLength(2));
      await expectLater(
        RoleChatContext.load(row, {'role': 'other', 'text': 'hi'}),
        throwsA(isA<RigFailure>()),
      );
    },
  );

  test(
    'never promotes history or approved memories to system instructions',
    () async {
      final source = await read();
      source['memories'] = ['玩家经历'];
      source['history'] = [
        {'role': 'user', 'text': 'x' * 24000},
        {'role': 'assistant', 'text': '超长'},
        {'role': 'user', 'text': '旧的提问', 'image': 'secret'},
        {'role': 'assistant', 'text': '旧的回答'},
        {'role': 'user', 'text': '/score', 'temporary': true},
        {'role': 'assistant', 'text': '特殊回复', 'temporary': true},
      ];
      final ctx = await RoleChatContext.load(source, {
        'role': 'alice',
        'text': '这次的问题',
      });
      expect(ctx.system, isNot(contains('玩家经历')));
      expect(ctx.question, contains('玩家经历'));
      expect(ctx.history, [
        ['旧的提问', '旧的回答'],
      ]);
      expect(ctx.system, isNot(contains('旧的提问')));
    },
  );

  test(
    'rejects orphaned history and ignores temporary turns for greeting',
    () async {
      final source = await read();
      const args = {'role': 'alice', 'text': 'hi'};
      source['history'] = [
        {'role': 'assistant', 'text': 'wrong account'},
      ];
      await expectLater(
        RoleChatContext.load(source, args),
        throwsA(isA<RigFailure>()),
      );
      source['history'] = [
        {'role': 'user', 'text': '/score', 'temporary': true},
        {'role': 'assistant', 'text': 'secret', 'temporary': true},
      ];
      final ctx = await RoleChatContext.load(source, args);
      expect(ctx.history, isEmpty);
      expect(ctx.system, contains('开场白'));
      expect(ctx.system, isNot(contains('secret')));
    },
  );

  test('cancellation drops late model results', () async {
    final turn = RoleChatTurn();
    final called = Completer<void>();
    final reply = Completer<Map>();
    final chunks = <String>[];
    final result = turn.run(
      {'role': 'alice', 'text': '普通对话'},
      (args) {
        expect(args['system'], isNot(contains('local_time')));
        called.complete();
        return reply.future;
      },
      chunks.add,
      (_) {},
      readContext: read,
    );
    final check = expectLater(result, throwsA(isA<RigFailure>()));
    await called.future;
    turn.cancel();
    turn.delta('late');
    reply.complete({'text': 'late'});
    await check;
    expect(chunks, isEmpty);
  });
}
