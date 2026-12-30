// Opt-in live FFI acceptance. Never included in normal offline test runs.
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/rig_http.dart';
import 'package:phub_desktop/host/services/rig_service.dart';
import 'package:phub_desktop/host/services/rig_store.dart';

void main() {
  test(
    'live Rig agent: registered callback followed by one generated image',
    () async {
      final env = Platform.environment;
      final dir = Directory(env['RIG_OUTPUT']!);
      final vault = RigStore(dir, 'test', 'test');
      final service = RigService(
        vault,
        (_) =>
            HttpRigBackend(Uri.parse(env['RIG_BASE']!), env['RIG_TEST_KEY']!),
      );
      addTearDown(service.dispose);
      await vault.install('poster', {
        'SKILL.md': '---\nname: poster\n---\nFirst call palette to get two colors. Then call generate_image exactly once, using them. Respond briefly with the ID returned by the tool. Never invent an ID.',
      });
      final start = await service.dispatch({
        'op': 'run',
        'skill': 'poster',
        'stream': true,
        'prompt': 'Create a clean editorial photo of a ceramic teapot and a single citrus fruit, soft studio light. Use palette first, then generate_image.',
        'tools': ['palette', 'generate_image'],
        'callbacks': [
          {
            'name': 'palette',
            'description': 'Get the approved colors',
            'inputSchema': {
              'type': 'object',
              'properties': {},
              'additionalProperties': false,
            },
          },
        ],
      });
      expect(start['ok'], true);
      final id = start['task'];
      final tools = <String>[];
      while (true) {
        final batch = await service.dispatch({'op': 'poll', 'task': id});
        expect(batch['ok'], true);
        for (final event in batch['events']) {
          if (event['type'] == 'call') {
            expect(event['name'], 'palette');
            await service.dispatch({
              'op': 'resolve',
              'task': id,
              'call': event['call'],
              'result': ['navy blue', 'apricot'],
            });
          } else if (event['type'] == 'tool' && event['phase'] == 'start') {
            tools.add(event['name']);
            stdout.writeln('tool: ${event["name"]}');
          } else if (event['type'] == 'error') {
            fail('agent failure: ${event["code"]}');
          } else if (event['type'] == 'artifact') {
            final bytes = await vault.picture(event['artifact']['id']);
            await File('${dir.path}/mac-tool.png').writeAsBytes(bytes);
            stdout.writeln('image stored: ${bytes.length} bytes');
          } else if (event['type'] == 'done') {
            expect(tools, ['palette', 'generate_image']);
            expect(event['artifacts'], hasLength(1));
            expect(event['text'], isNotEmpty);
            return;
          }
        }
        await Future<void>.delayed(const Duration(milliseconds: 150));
      }
    },
    timeout: const Timeout(Duration(minutes: 26)),
  );
}
