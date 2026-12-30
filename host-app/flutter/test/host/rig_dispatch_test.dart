import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:phub_desktop/host/services/rig_media.dart';
import 'package:phub_desktop/host/services/rig_service.dart';
import 'package:phub_desktop/host/services/rig_skill.dart';
import 'package:phub_desktop/host/services/rig_store.dart';
import 'package:phub_desktop/host/services/rig_tools.dart';

import 'rig_skill_test.dart' show tool;

const doc = '---\nname: demo\n---\nRead the reference.';
const palette = {
  'name': 'palette',
  'description': 'Palette',
  'inputSchema': {'type': 'object'},
};
RigJson invoke(String name, [RigJson args = const {}]) {
  final body = tool(name);
  body['choices'][0]['message']['tool_calls'][0]['function']['arguments'] =
      jsonEncode(args);
  return body;
}

class FakeBackend extends RigBackend {
  final requests = <RigJson>[], answers = <RigJson>[];
  final generated = <Uint8List?>[];
  final sample = Uint8List.fromList([137, 80, 78, 71, ...List.filled(13, 0)]);
  @override
  Future<Uint8List> generate(String prompt, Uint8List? source) async {
    generated.add(source);
    return sample;
  }

  int closed = 0;
  @override
  Future<RigJson> complete(RigJson body) async {
    requests.add(body);
    return answers.isEmpty ? {'local': 'ready'} : answers.removeAt(0);
  }

  @override
  Future<Uint8List> post(String op, String mime, Uint8List body) =>
      throw StateError('unexpected network');
  @override
  Stream<String> stream(RigJson body) => throw StateError('unexpected stream');
  @override
  Future<String> search(String query) async => 'found $query';
  @override
  Future<String> inspect(String prompt, List<Uint8List> frames) async =>
      '${frames.length} frames $prompt';
  @override
  void close() {
    closed++;
  }
}

void main() {
  late Directory root;
  late RigStore store;
  late RigService service;
  late FakeBackend model;
  Future<RigJson> send(String op, [RigJson body = const {}]) =>
      service.dispatch({'op': op, ...body});
  Future<RigJson> run([RigJson options = const {}]) =>
      send('run', {'skill': 'demo', 'prompt': 'start', ...options});
  Future<RigJson> next(RigJson start) async {
    expect(start['ok'], true, reason: '$start');
    for (var n = 0; n < 1000; n++) {
      final result = await send('poll', {'task': start['task']});
      expect(result['ok'], true, reason: '$result');
      for (final event in result['events']) {
        if (['done', 'error', 'call'].contains(event['type'])) return event;
      }
      await Future<void>.delayed(const Duration(milliseconds: 3));
    }
    fail('no event');
  }

  setUp(() async {
    root = await Directory.systemTemp.createTemp('rig-scope-');
    store = RigStore(root, 'owner', 'app');
    model = FakeBackend();
    service = RigService(store, (_) => model);
    await store.install('demo', {
      'SKILL.md': doc,
      'references/a.md': 'private-blue',
    });
  });
  tearDown(() async {
    service.dispose();
    await root.delete(recursive: true);
  });
  test('persistent skills are scoped to both app and owner, invalid updates are atomic', () async {
    expect(await RigStore(root, 'owner', 'app').read('demo', 'SKILL.md'), doc);
    expect(await RigStore(root, 'other', 'app').list(), isEmpty);
    expect(await RigStore(root, 'owner', 'other').load('demo'), null);
    expect(
      (await send('write', {
        'id': 'demo',
        'path': 'references/../a.md',
        'text': 'bad',
      }))['error'],
      'invalid_path',
    );
    expect(
      (await send('install', {
        'id': 'demo',
        'files': {'SKILL.md': doc.replaceFirst('demo', 'other')},
      }))['error'],
      'invalid_skill',
    );
    expect(await store.read('demo', 'references/a.md'), 'private-blue');
    expect((await send('remove', {'id': 'demo'}))['removed'], true);
    expect((await run())['error'], 'missing_skill');
  });
  test('only listed tools are offered and reserved, missing and duplicate names fail closed', () async {
    for (final name in [
      'inspect_image',
      'video_inspect',
      'edit_image',
      'unknown',
    ]) {
      expect(
        (await next(
          await run({
            'tools': [name],
          }),
        ))['code'],
        'unavailable_tool',
      );
    }
    for (final name in ['web_search', 'skill_reference', 'palette']) {
      final def = {...palette, 'name': name};
      expect(
        (await next(
          await run({
            'tools': [name],
            'callbacks': [def, def],
          }),
        ))['code'],
        'tool_conflict',
      );
    }
    expect(model.requests, isEmpty);
    expect(
      (await next(
        await run({
          'callbacks': [palette],
        }),
      ))['text'],
      'ready',
    );
    expect(
      jsonEncode(model.requests.single['tools']),
      isNot(contains('palette')),
    );
  });
  test('Rust loads a reference, resolves a callback once and calls scoped builtins', () async {
    model.answers.addAll([
      invoke('skill_reference', {'path': 'references/a.md'}),
      invoke('palette'),
      invoke('file_write', {'id': 'note', 'text': 'saved'}),
      invoke('web_search', {'query': 'ocean'}),
    ]);
    final start = await run({
      'tools': ['palette', 'file_write', 'web_search'],
      'callbacks': [palette],
    });
    final callback = await next(start);
    expect(callback['name'], 'palette', reason: '$callback');
    expect(jsonEncode(model.requests.last), contains('private-blue'));
    final resolve = {
      'task': start['task'],
      'call': callback['call'],
      'result': 'sky-blue',
    };
    expect((await send('resolve', resolve))['ok'], true);
    expect((await send('resolve', resolve))['error'], 'stale_call');
    expect((await next(start))['text'], 'ready');
    expect(jsonEncode(model.requests.last), contains('sky-blue'));
    expect(jsonEncode(model.requests.last), contains('found ocean'));
    expect(await store.note('note'), 'saved');
    expect(await RigStore(root, 'owner', 'else').note('note'), null);
  });
  test(
    'cancel pending call, reject foreign task and suppress late results',
    () async {
      model.answers.add(invoke('palette'));
      final start = await run({
        'tools': ['palette'],
        'callbacks': [palette],
        'conversation': 'one',
      });
      final event = await next(start);
      expect(event['type'], 'call');
      final task = {'task': start['task']};
      final other = RigService(store, (_) => model);
      addTearDown(other.dispose);
      expect(
        (await other.dispatch({'op': 'poll', ...task}))['error'],
        'missing_task',
      );
      expect((await run({'conversation': 'one'}))['error'], 'busy');
      expect((await send('cancel', task))['ok'], true);
      expect(
        (await send('resolve', {...task, 'call': event['call']}))['error'],
        'stale_call',
      );
      expect((await next(start))['code'], 'cancelled');
      expect(model.closed, 1);
      expect(model.requests, hasLength(1));
    },
  );
  test(
    'cancellation before first poll removes undelivered tool calls',
    () async {
      final start = await run({
        'mcp': true,
        'tools': ['palette'],
      });
      final task = {'task': start['task']};
      expect((await send('cancel', task))['ok'], true);
      final events = List<Map>.from((await send('poll', task))['events']);
      expect(events.where((event) => event['type'] == 'call'), isEmpty);
      expect(events.last['code'], 'cancelled');
      expect(model.requests, isEmpty);
    },
  );
  test('history is committed per conversation, can be cleared', () async {
    for (final key in ['a', 'b', 'a', 'a']) {
      if (model.requests.length == 3) {
        expect(
          (await send('clear', {'skill': 'demo', 'conversation': 'a'}))['ok'],
          true,
        );
      }
      expect(
        (await next(
          await run({
            'conversation': key,
            'prompt': 'turn${model.requests.length}',
          }),
        ))['text'],
        'ready',
      );
      expect(
        jsonEncode(model.requests.last),
        model.requests.length == 3 || model.requests.length == 1
            ? contains('turn0')
            : isNot(contains('turn0')),
      );
    }
  });
  test('MCP handshake, filtered paged discovery and structured response via callback', () async {
    model.answers.add(invoke('palette'));
    final start = await run({
      'mcp': true,
      'tools': ['palette'],
    });
    for (final method in [
      'initialize',
      'notifications/initialized',
      'tools/list',
      'tools/list',
      'tools/call',
    ]) {
      final call = await next(start);
      expect(call['name'], 'mcp', reason: '$call');
      final packet = call['args'];
      expect(packet['method'], method);
      final result = switch (method) {
        'initialize' => {
          'protocolVersion': '2025-06-18',
          'capabilities': {'tools': {}},
        },
        'tools/list' =>
          packet['params']['cursor'] == 'more'
              ? {
                  'tools': [palette],
                }
              : {
                  'tools': [
                    {'name': 'hidden'},
                  ],
                  'nextCursor': 'more',
                },
        'tools/call' => {
          'structuredContent': {'color': 'mcp-blue'},
        },
        _ => {},
      };
      if (method == 'tools/call') expect(packet['params']['name'], 'palette');
      expect(
        (await send('resolve', {
          'task': start['task'],
          'call': call['call'],
          'result': {'jsonrpc': '2.0', 'id': packet['id'], 'result': result},
        }))['ok'],
        true,
      );
    }
    expect((await next(start))['text'], 'ready');
    expect(
      jsonEncode(model.requests.first['tools']),
      isNot(contains('hidden')),
    );
    expect(jsonEncode(model.requests.last), contains('mcp-blue'));
  });
  test('chunked Markdown preserves UTF-8 offsets and adjacent files', () async {
    final text = '蓝色☀️' * 4800;
    final data = utf8.encode(text);
    const block = 24576;
    for (int i = 0; i < data.length; i += block) {
      final end = (i + block).clamp(0, data.length);
      final result = await send('upload', {
        'upload': 'draft',
        'id': 'demo',
        'kind': 'markdown',
        'path': 'references/new.md',
        'offset': i,
        'end': end == data.length,
        'data': base64Encode(data.sublist(i, end)),
      });
      expect(result['ok'], true, reason: '$result');
    }
    final bytes = BytesBuilder();
    while (true) {
      final part = await send('read', {
        'id': 'demo',
        'path': 'references/new.md',
        'offset': bytes.length,
      });
      bytes.add(base64Decode(part['data']));
      expect(part['offset'], bytes.length);
      if (part['end'] == true) break;
    }
    expect(utf8.decode(bytes.takeBytes()), text);
    expect(await store.read('demo', 'SKILL.md'), doc);
    expect(await store.read('demo', 'references/a.md'), 'private-blue');
  });
  test('edit and inspect use only the attached image, output is a private artifact', () async {
    final input = Uint8List.fromList([137, 80, 78, 71, ...List.filled(14, 4)]);
    final upload = await send('upload', {
      'kind': 'image',
      'upload': 'photo',
      'offset': 0,
      'data': base64Encode(input),
      'end': true,
    });
    model.answers.addAll([
      invoke('inspect_image', {'question': 'describe'}),
      invoke('edit_image', {'prompt': 'blue'}),
    ]);
    final result = await next(
      await run({
        'image': upload['id'],
        'tools': ['inspect_image', 'edit_image'],
      }),
    );
    expect(result['type'], 'done', reason: '$result');
    expect(jsonEncode(model.requests.last), contains('1 frames describe'));
    expect(model.generated.single, input);
    final id = result['artifacts'].single['id'];
    expect(id, isNot(upload['id']));
    expect(await store.picture(id), model.sample);
    expect(await store.picture(upload['id']), input);
    await expectLater(
      RigStore(root, 'owner', 'other').picture(id),
      throwsA(isA<RigFailure>()),
    );
    expect((await send('deleteAsset', {'id': id}))['removed'], true);
    expect((await send('asset', {'id': id}))['error'], 'missing_image');
  });
  test('a second image tool in the same turn cannot charge again', () async {
    final tools = RigTools(store, model, RigCancellation(), (_) {}).available();
    await tools['generate_image']!.call({'prompt': 'still life'});
    await expectLater(
      tools['generate_image']!.call({'prompt': 'again'}),
      throwsA(
        isA<RigFailure>().having((e) => e.code, 'code', 'generation_limit'),
      ),
    );
    expect(model.generated, [null]);
  });
  test('video only reads supplied frames in timestamp order', () async {
    await store.image(
      'frame',
      Uint8List.fromList([137, 80, 78, 71, ...List.filled(12, 0)]),
    );
    final tools = RigTools(store, model, RigCancellation(), (_) {});
    Future<Object?> inspect(List<int> times) async => tools
        .available(
          frames: [
            for (final ms in times) {'id': 'frame', 'ms': ms},
          ],
        )['video_inspect']!
        .call({'question': 'count'});
    expect(await inspect([0, 500]), contains('0, 500'));
    await expectLater(
      inspect([500, 0]),
      throwsA(isA<RigFailure>().having((e) => e.code, 'code', 'invalid_frame')),
    );
  });
  test(
    'asset download uses a single GET without credentials or redirects',
    () async {
      int calls = 0;
      final client = MockClient((req) async {
        calls++;
        expect(req.method, 'GET');
        expect(req.followRedirects, false);
        expect(req.headers.containsKey('authorization'), false);
        return http.Response.bytes(List.filled(32, 1), 200);
      });
      Future<Uint8List> get(String host) => generatedImageBytes({
        'data': [
          {'url': 'https://$host/x?X-Amz-Signature=test'},
        ],
      }, client);
      const host = '0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com';
      await expectLater(get('$host.invalid'), throwsA(isA<RigFailure>()));
      expect(await get(host), hasLength(32));
      expect(calls, 1);
    },
  );
}
