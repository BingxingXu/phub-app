import 'dart:async';
import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:phub_desktop/host/pages/image_studio.dart';
import 'package:phub_desktop/host/services/rig_image.dart';

void main() {
  testWidgets(
    'edit can wait past the old limit while analysis remains bounded',
    (tester) async {
      final response = Completer<String>();
      final edit = response.future.timeout(ImageAction.edit.timeout);
      final analysis = response.future.timeout(ImageAction.analyze.timeout);
      final timedOut = expectLater(analysis, throwsA(isA<TimeoutException>()));
      await tester.pump(const Duration(minutes: 10));
      await timedOut;
      await tester.pump(const Duration(minutes: 6));
      response.complete('ok');
      await tester.pump();
      expect(await edit, 'ok');
      expect(ImageAction.edit.timeout, const Duration(minutes: 17));
      expect(ImageAction.analyze.timeout, const Duration(minutes: 10));
    },
  );
  test(
    'a timeout warns about possible charges and does not expose server details',
    () {
      for (final code in ['timeout', 'http_504']) {
        final message = studioError(
          PlatformException(code: code, message: 'private'),
        );
        expect(message, contains('未自动重试'));
        expect(message, isNot(contains('private')));
      }
    },
  );
  test('report shows headings and keeps incomplete formatting literal', () {
    final span = studioReport('**首选 A**\n说明 **肩线**。**未闭合');
    expect(span.toPlainText(), '首选 A\n说明 肩线。**未闭合');
  });
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  test(
    'custom HTTPS path posts once per action and never follows redirects',
    () async {
      final photo = base64Decode('iVBORw0KGgoAAAANSUhEUgAAAAEAAAAB');
      final paths = <String>[];
      final mock = MockClient((request) async {
        expect(request.method, 'POST');
        expect(request.followRedirects, isFalse);
        expect(request.url.host, 'studio.invalid');
        expect(request.headers['Authorization'], 'Bearer test-key');
        paths.add(request.url.path);
        if (request.url.path == '/v1/chat/completions') {
          final content = jsonDecode(
            utf8.decode(request.bodyBytes),
          )['messages'][0]['content'];
          expect(
            content[1]['image_url']['url'],
            'data:image/png;base64,${base64Encode(photo)}',
          );
          return http.Response(
            '{"choices":[{"message":{"content":"ok"}}]}',
            200,
          );
        }
        expect(
          request.headers['content-type'],
          startsWith('multipart/form-data;'),
        );
        expect(
          latin1.decode(request.bodyBytes),
          contains(latin1.decode(photo)),
        );
        if (paths.length == 2) {
          return http.Response(
            '{"data":[{"b64_json":"${base64Encode(photo)}"}]}',
            200,
          );
        }
        return http.Response('upstream timeout', 504);
      });
      final transport = http.runWithClient(StudioTransport.new, () => mock);
      addTearDown(transport.close);
      Future<ImageResult> send(ImageAction action) => transport.run(
        action,
        'test',
        photo,
        model: 'mock',
        base: 'https://studio.invalid/v1/',
        key: 'test-key',
      );
      expect((await send(ImageAction.analyze)).text, 'ok');
      expect((await send(ImageAction.edit)).image, photo);
      await expectLater(
        send(ImageAction.edit),
        throwsA(
          isA<PlatformException>().having((e) => e.code, 'code', 'http_504'),
        ),
      );
      expect(paths, [
        '/v1/chat/completions',
        '/v1/images/edits',
        '/v1/images/edits',
      ]);
    },
  );
  test(
    'authenticated host gets finalized JSON or multipart, never a file path',
    () async {
      final transport = StudioTransport();
      final photo = await photoForModel(
        base64Decode(
          'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=',
        ),
      );
      addTearDown(() {
        transport.close();
        messenger.setMockMethodCallHandler(StudioTransport.channel, null);
      });
      final calls = <String>[];
      messenger.setMockMethodCallHandler(StudioTransport.channel, (call) async {
        expect(call.method, 'submit');
        final args = call.arguments as Map;
        expect(args.keys, unorderedEquals(['action', 'body', 'contentType']));
        final body = args['body'] as Uint8List;
        calls.add(args['action'] as String);
        if (args['action'] == 'analyze') {
          expect(args['contentType'], startsWith('application/json'));
          expect(jsonDecode(utf8.decode(body))['model'], 'vision');
          return utf8.encode('{"choices":[{"message":{"content":"藏蓝"}}]}');
        }
        expect(
          args['contentType'],
          startsWith('multipart/form-data; boundary='),
        );
        final multipart = latin1.decode(body);
        expect(multipart, contains('name="image"; filename="reference.png"'));
        expect(multipart, contains(latin1.decode(photo)));
        expect(multipart, contains('1024x1024'));
        return utf8.encode('{"data":[{"b64_json":"${base64Encode(photo)}"}]}');
      });
      expect(
        (await transport.run(
          ImageAction.analyze,
          'analyze',
          photo,
          model: 'vision',
        )).text,
        '藏蓝',
      );
      final edited = await transport.run(
        ImageAction.edit,
        'edit',
        photo,
        model: 'edit',
      );
      expect(await photoForModel(edited.image!, output: true), photo);
      expect(calls, ['analyze', 'edit']);
      await expectLater(
        transport.run(
          ImageAction.edit,
          'edit',
          photo,
          model: 'edit',
          base: 'http://test.invalid',
          key: 'test',
        ),
        throwsFormatException,
      );
    },
  );
  test('the host accepts only instructions, never a caller-selected server or photo', () {
    final raw = {'version': 1, 'analysis': 'a', 'edit': 'b'};
    expect(StudioRequest.parse(jsonEncode(raw)).edit, 'b');
    for (final extra in [
      {'key': 'bad'},
      {'url': 'bad'},
      {'version': 2},
      {'edit': ''},
      {'analysis': 'x' * 2001},
    ]) {
      expect(
        () => StudioRequest.parse(jsonEncode({...raw, ...extra})),
        throwsFormatException,
      );
    }
  });
  test('Dart FFI loads Rig and preserves the reference on both paths', () {
    final png = base64Decode('iVBORw0KGgo=');
    final edit = imagePlan(ImageAction.edit, 'im', 'try', png);
    expect(edit['image'], base64Encode(png));
    final analyze = imagePlan(ImageAction.analyze, 'vl', 'describe', png);
    expect(
      analyze['messages'][0]['content'][1]['image_url']['url'],
      'data:image/png;base64,iVBORw0KGgo=',
    );
    expect(
      () => imagePlan(ImageAction.edit, 'im', '', png),
      throwsFormatException,
    );
  });
}
