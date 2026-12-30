import 'dart:async';
import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/rig_skill.dart';

const doc = '---\nname: demo\n---\nRead the current task.';
String frame(RigJson delta, [String? finish]) =>
    'data: ${jsonEncode({
      'id': 'x',
      'created': 0,
      'object': 'chat.completion.chunk',
      'model': 'm',
      'choices': [
        {'index': 0, 'delta': delta, 'finish_reason': finish},
      ],
    })}\n\n';
void main() {
  test(
    'Rig SSE streams text, including a turn containing a tool invocation',
    () async {
      var calls = 0;
      final events = <RigJson>[];
      final result = await runRigSkill(
        id: 'demo',
        prompt: 'run',
        read: (id, p) => doc,
        history: [
          ['prior', 'answer'],
        ],
        model: (_) async => fail('expected SSE'),
        tools: {
          'sample': RigTool('test', {
            'type': 'object',
          }, (_) => 'response-from-tool'),
        },
        progress: events.add,
        stream: (request) async* {
          expect(request['stream'], true);
          expect(request['messages'][1]['content'], 'answer');
          if (calls++ == 0) {
            yield frame({
              'role': 'assistant',
              'tool_calls': [
                {
                  'index': 0,
                  'id': 'call1',
                  'type': 'function',
                  'function': {'name': 'sample', 'arguments': '{}'},
                },
              ],
            });
            yield frame({}, 'tool_calls');
          } else {
            expect(jsonEncode(request), contains('response-from-tool'));
            yield frame({'role': 'assistant', 'content': '真'});
            yield frame({'content': '好'});
            yield frame({}, 'stop');
          }
          yield 'data: [DONE]\n\n';
        },
      );
      expect(calls, 2);
      expect(result, '真好');
      expect(
        events.where((e) => e['type'] == 'delta').map((e) => e['text']).join(),
        '真好',
      );
      expect(events.where((e) => e['type'] == 'tool').map((e) => e['phase']), [
        'start',
        'end',
      ]);
    },
  );
  test('cancellation interrupts host IO and prevents further events', () async {
    final stop = RigCancellation(),
        started = Completer<void>(),
        late = Completer<RigJson>();
    final run = runRigSkill(
      id: 'demo',
      prompt: 'ask',
      read: (id, path) => doc,
      model: (_) {
        started.complete();
        return late.future;
      },
      tools: {},
      cancellation: stop,
    );
    await started.future;
    stop.cancel();
    await expectLater(
      run,
      throwsA(isA<RigFailure>().having((e) => e.code, 'code', 'cancelled')),
    );
    late.complete({'local': 'late'});
  });
}
