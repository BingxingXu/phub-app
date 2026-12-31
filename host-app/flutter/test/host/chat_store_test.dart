import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:phub_desktop/host/services/chat_store.dart';
import 'package:phub_desktop/host/services/role_chat.dart';
import 'package:phub_desktop/host/services/role_transport.dart';
import 'package:phub_desktop/host/services/rig_skill.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  late Directory directory;
  late ChatStore store;
  const home = (role: 'a', thread: null);
  setUp(() async {
    directory = await Directory.systemTemp.createTemp('phub-chat-');
    store = ChatStore('alice', directory.path);
  });
  tearDown(() async {
    await directory.delete(recursive: true);
  });

  test('Rust atomically persists a complete turn and display-safe activity across restart', () async {
    final media = Uint8List.fromList([255, 1, 2]);
    final id = await store.append(
      home,
      0,
      '你好',
      'Hi',
      [
        const ChatStep(
          'local_time',
          StepPhase.done,
          tool: true,
          result: '12:34',
        ),
      ],
      jpeg: media,
      wav: media,
      durationMs: 450,
    );
    store = ChatStore('alice', directory.path);
    final loaded = await store.read(home, 50);
    final lines = loaded['rows'];
    expect(lines[0]['text'], '你好');
    expect(lines[0]['image'], id);
    expect(lines[0]['durationMs'], 450);
    expect(lines[1]['text'], 'Hi');
    expect(storedSteps(lines[1]['steps']).single.result, '12:34');
    for (final kind in ['image', 'recording']) {
      expect(await store.media(home, id, kind), media);
      await expectLater(
        ChatStore('bob', directory.path).media(home, id, kind),
        throwsFormatException,
      );
    }
    expect(
      (await ChatStore('bob', directory.path).read(home, 50))['rows'],
      isEmpty,
    );
    await expectLater(
      store.append(home, 0, 'stale', 'lost', []),
      throwsA(isA<PlatformException>()),
    );
    await store.clear(home);
    await expectLater(
      store.append(home, loaded['id'], 'stale', 'lost', []),
      throwsA(isA<PlatformException>()),
    );
    expect(await store.list({'a': 'Alice'}), isEmpty);
  });

  test('Rust archive rebinds a removed role after restart', () async {
    await store.append(home, 0, 'Question', 'Answer', []);
    final fresh = ChatStore('alice', directory.path);
    expect(await fresh.list({}), isEmpty);
    final archived = await fresh.list({}, archive: true);
    final target = (role: 'b', thread: createThread());
    await fresh.move(home, target, archived.single['id']);
    expect((await fresh.read(target, 50))['rows'].last['text'], 'Answer');
    expect((await store.read(home, 50))['rows'], isEmpty);
  });

  test('paginated history preserves chronological order and isolates named threads', () async {
    final other = (role: 'a', thread: createThread());
    final first = await store.append(home, 0, 'a', '1', []);
    await store.append(home, int.parse(first.substring(4)), 'b', '2', []);
    await store.append(other, 0, 'c', '3', []);
    final rows = (await store.read(home, 2))['rows'] as List;
    expect(rows.map((l) => l['text']), ['b', '2']);
    expect(await store.list({'a': 'Alice'}), hasLength(2));
    await store.clear(other);
    expect((await store.read(home, 50))['rows'], hasLength(4));
  });

  test('Cloud authorizes once more on 401 and never sends credential or media in history', () async {
    var attempts = 0;
    final transport = RoleTransport(
      client: MockClient((req) async {
        expect(req.followRedirects, isFalse);
        if (attempts++ == 0) return http.Response('', 401);
        expect(req.headers['Authorization'], 'Bearer fresh');
        expect(req.body, isNot(contains('fresh')));
        final messages =
            jsonDecode(utf8.decode(req.bodyBytes))['messages'] as List;
        expect(messages.first['content'], 'system');
        expect(messages[1]['content'], 'hello');
        expect(
          messages.last['content'][1]['image_url']['url'],
          'data:image/jpeg;base64,AQI=',
        );
        return http.Response.bytes(
          utf8.encode(
            'data: {"choices":[{"delta":{"content":"你好"}}]}\n\ndata: [DONE]\n\n',
          ),
          200,
        );
      }),
    );
    addTearDown(transport.close);
    final chunks = <String>[];
    final reply = await transport.complete(
      input: {
        'system': 'system',
        'history': [
          {'role': 'user', 'text': 'hello', 'image': 'private'},
        ],
        'modelText': 'describe',
      },
      access: (refresh) async => {
        'url': 'https://example.org/v1/chat/completions',
        'key': refresh ? 'fresh' : 'expired',
        'model': 'model',
      },
      jpeg: Uint8List.fromList([1, 2]),
      cloud: true,
      delta: chunks.add,
    );
    expect(chunks, ['你好']);
    expect(reply['text'], '你好');
    expect(attempts, 2);
  });

  test(
    'split UTF-8 SSE requires a terminal marker and accepts a JSON reply',
    () async {
      const part = 'data: {"choices":[{"delta":{"content":"雪"}}]}\r\n';
      Stream<List<int>> wire(String s) =>
          Stream.fromIterable(utf8.encode(s).map((n) => [n]));
      expect(
        await RoleTransport.decodeReply(wire('${part}data: [DONE]\n'), (_) {}),
        '雪',
      );
      await expectLater(
        RoleTransport.decodeReply(wire(part), (_) {}),
        throwsA(isA<RigFailure>()),
      );
      expect(
        await RoleTransport.decodeReply(
          wire('{"choices":[{"message":{"content":"雨"}}]}'),
          (_) {},
        ),
        '雨',
      );
    },
  );

  test(
    'stream accepts public text parts and never displays hidden reasoning',
    () async {
      final chunks = <String>[];
      final bytes = utf8.encode(
        'data: {"choices":[{"delta":{"reasoning_content":"hidden"}}]}\n'
        'data: {"choices":[{"delta":{"content":[{"type":"text","text":"你好"}]},"finish_reason":"stop"}]}\n'
        'data: [DONE]\n',
      );
      expect(
        await RoleTransport.decodeReply(Stream.value(bytes), chunks.add),
        '你好',
      );
      expect(chunks, ['你好']);
    },
  );

  test(
    'cloud key refresh cannot change the selected endpoint or model',
    () async {
      for (final change in ['model', 'url']) {
        var calls = 0;
        final transport = RoleTransport(
          client: MockClient((req) async {
            calls++;
            return http.Response('', 401);
          }),
        );
        addTearDown(transport.close);
        await expectLater(
          transport.generate(
            engine: 'cloud',
            input: {'system': 's', 'modelText': 'm', 'history': []},
            access: (retry) async => {
              'url': 'https://example.org/v1/chat/completions',
              'key': 'token',
              'model': 'saved',
              if (retry)
                change: change == 'url'
                    ? 'https://other.example.org/v1/chat/completions'
                    : 'changed',
            },
            delta: (_) => fail('unexpected content'),
          ),
          throwsA(
            isA<PlatformException>().having((e) => e.code, 'code', 'cancelled'),
          ),
        );
        expect(calls, 1);
      }
    },
  );

  test('late credentials cannot send a request after cancellation', () async {
    final transport = RoleTransport(
      client: MockClient((req) async => fail('unexpected HTTP request')),
    );
    await expectLater(
      transport.generate(
        engine: 'cloud',
        input: {'system': 's', 'modelText': 'm', 'history': []},
        access: (refresh) async {
          transport.close();
          return {
            'url': 'https://example.org/v1/chat/completions',
            'key': 'token',
            'model': 'm',
          };
        },
        delta: (_) => fail('unexpected delta'),
      ),
      throwsA(
        isA<PlatformException>().having((e) => e.code, 'code', 'cancelled'),
      ),
    );
  });

  test(
    'Only cloud credentials can refresh, with no provider fallback',
    () async {
      for (final row in [
        (401, false, 'unauthorized'),
        (429, true, 'rate_limited'),
        (503, true, 'provider_unavailable'),
      ]) {
        var requests = 0;
        final transport = RoleTransport(
          client: MockClient((req) async {
            requests++;
            return http.Response('private provider diagnostic', row.$1);
          }),
        );
        addTearDown(transport.close);
        await expectLater(
          transport.generate(
            engine: row.$2 ? 'cloud' : 'custom',
            input: {'system': 's', 'history': [], 'modelText': 'm'},
            access: (refresh) async {
              expect(refresh, isFalse);
              return {
                'key': 'key',
                'model': 'm',
                'url': 'https://example.org/chat',
              };
            },
            delta: (_) => fail('unexpected delta'),
          ),
          throwsA(
            isA<PlatformException>().having((e) => e.code, 'code', row.$3),
          ),
        );
        expect(requests, 1);
      }
    },
  );

  test(
    'Rust search policy never forwards secrets or implicit requests',
    () async {
      var count = 0;
      final transport = RoleTransport(
        client: MockClient((req) async {
          count++;
          expect(req.url.queryParameters['q'], 'weather');
          return http.Response(
            '{"results":[{"title":"weather","url":"https://example.org","content":"clear"}]}',
            200,
          );
        }),
      );
      addTearDown(transport.close);
      for (final input in [
        'hello',
        '/search password 123',
        '搜索 https://example.org',
      ]) {
        expect(
          await transport.search('https://example.org/search', input),
          isNull,
        );
      }
      expect(
        await transport.search('https://example.org/search', '搜索 weather'),
        contains('clear'),
      );
      expect(count, 1);
    },
  );
}
