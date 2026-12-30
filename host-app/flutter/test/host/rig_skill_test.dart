import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:phub_desktop/host/services/rig_skill.dart';
import 'package:phub_desktop/host/services/rig_image.dart';

RigJson tool(String name) => {
  'id': 'call',
  'object': 'chat.completion',
  'created': 0,
  'model': 'm',
  'choices': [
    {
      'index': 0,
      'finish_reason': 'tool_calls',
      'message': {
        'role': 'assistant',
        'content': null,
        'tool_calls': [
          {
            'type': 'function',
            'id': 'one',
            'function': {'name': name, 'arguments': '{}'},
          },
        ],
      },
    },
  ],
};
void main() {
  test(
    'Dart FFI resolves independent providers and executes the registered tool',
    () async {
      Future<String> run(String name) async {
        var n = 0;
        return runRigSkill(
          id: name,
          prompt: 'measure',
          read: (id, file) {
            expect(id, name);
            expect(file, 'SKILL.md');
            return '---\nname: $id\n---\nMeasure item $name';
          },
          tools: {
            'measure': RigTool('Measure', {
              'type': 'object',
            }, (args) async => 'result-$name'),
          },
          model: (body) async {
            expect(jsonEncode(body), contains('Measure item $name'));
            if (n++ == 0) return tool('measure');
            expect(jsonEncode(body), contains('result-$name'));
            return {'local': 'finished-$name'};
          },
        );
      }

      expect(await Future.wait([run('a'), run('b')]), [
        'finished-a',
        'finished-b',
      ]);
      await expectLater(
        runRigSkill(
          id: 'bad',
          prompt: 'q',
          read: (_, _) => null,
          tools: {},
          model: (_) async => fail('no model'),
        ),
        throwsFormatException,
      );
    },
  );
  test('version 2 has no tools or endpoints from the caller, only inspect_image can access the selected photo', () async {
    final req = {
      'version': 2,
      'analysis': 'compare',
      'edit': 'test',
      'skill': {
        'id': 'demo',
        'files': {'SKILL.md': '---\nname: demo\n---\nAssess.'},
      },
    };
    expect(
      () => StudioRequest.parse(
        jsonEncode({
          ...req,
          'tools': ['shell'],
        }),
      ),
      throwsFormatException,
    );
    final skill = StudioRequest.parse(jsonEncode(req)).skill!;
    var calls = 0;
    final client = MockClient((request) async {
      final body = utf8.decode(request.bodyBytes);
      expect(jsonDecode(body)['model'], 'test-model');
      switch (calls++) {
        case 0:
          expect(body, contains('inspect_image'));
          expect(body, isNot(contains('base64,')));
          return http.Response(jsonEncode(tool('inspect_image')), 200);
        case 1:
          expect(body, contains('base64,'));
          return http.Response(
            '{"choices":[{"message":{"content":"navy"}}]}',
            200,
          );
        default:
          expect(body, contains('navy'));
          expect(body, isNot(contains('base64,')));
          return http.Response('{"local":"done"}', 200);
      }
    });
    final t = http.runWithClient(StudioTransport.new, () => client);
    addTearDown(t.close);
    final result = await t.run(
      ImageAction.analyze,
      'check',
      base64Decode('iVBORw0KGgo='),
      skill: skill,
      base: 'https://studio.invalid/v1',
      key: 'mock',
      model: 'test-model',
    );
    expect(result.text, 'done');
    expect(calls, 3);
  });
}
