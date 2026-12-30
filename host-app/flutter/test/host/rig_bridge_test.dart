import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/rig_bridge.dart';

import 'package:phub_desktop/host/services/rig_skill.dart' show RigFailure;

import 'rig_service_test.dart' show doc, frame;

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('phub/rig/v1');
  const scope = {'owner': 'A', 'app': 'B', 'instance': 'C'};
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  Future<dynamic> native(String method, Map<String, dynamic> args) async {
    final response = Completer<ByteData?>();
    await messenger.handlePlatformMessage(
      channel.name,
      channel.codec.encodeMethodCall(MethodCall(method, args)),
      response.complete,
    );
    return channel.codec.decodeEnvelope((await response.future)!);
  }

  Future<Map<String, dynamic>> request(
    Map<String, dynamic> body, {
    String app = 'B',
    String instance = 'C',
  }) async => jsonDecode(
    await native('request', {
      ...scope,
      'app': app,
      'instance': instance,
      'raw': jsonEncode(body),
    }),
  );
  test(
    'native scope overrides payload, streams via channel and closes a launch',
    () async {
      final root = await Directory.systemTemp.createTemp('rig-channel');
      await installRigBridge(directory: root.path);
      addTearDown(() async {
        for (final identity in [
          scope,
          {...scope, 'app': 'other'},
          {...scope, 'instance': 'new'},
        ]) {
          await native('close', identity);
        }
        messenger.setMockMethodCallHandler(channel, null);
        channel.setMethodCallHandler(null);
        await root.delete(recursive: true);
      });
      final posted = <Map>[], cancelled = <String>[];
      messenger.setMockMethodCallHandler(channel, (call) async {
        final args = call.arguments as Map;
        if (call.method == 'cancel') {
          cancelled.add(args['task']);
          return null;
        }
        posted.add(args);
        for (final chunk in [
          frame({'role': 'assistant', 'content': '你好'}),
          frame({}, 'stop'),
          'data: [DONE]\n\n',
        ]) {
          await native('chunk', {'task': args['task'], 'data': chunk});
        }
        return Uint8List(0);
      });
      expect(
        (await request({
          'op': 'install',
          'app': 'other',
          'id': 'demo',
          'files': {'SKILL.md': doc},
        }))['ok'],
        true,
      );
      expect((await request({'op': 'list'}, app: 'other'))['skills'], isEmpty);
      expect((await request({'op': 'list'}, instance: 'new'))['skills'], [
        'demo',
      ]);
      expect((await request({'op': 'list'}, app: ''))['error'], 'denied');
      expect(
        (await request({'op': 'write', 'text': 'x' * 66000}))['error'],
        'too_large',
      );
      final start = await request({
        'op': 'run',
        'skill': 'demo',
        'stream': true,
        'prompt': 'go',
        'owner': 'other',
      });
      final task = start['task'];
      final poll = {'op': 'poll', 'task': task};
      expect((await request(poll, instance: 'new'))['error'], 'missing_task');
      final events = <Map>[];
      for (int i = 0; i < 500; i++) {
        events.addAll(List<Map>.from((await request(poll))['events']));
        if (events.any((e) => e['type'] == 'done' || e['type'] == 'error')) {
          break;
        }
        await Future<void>.delayed(const Duration(milliseconds: 5));
      }
      expect(events.last['text'], '你好', reason: '$events');
      expect(events.where((e) => e['type'] == 'delta').single['text'], '你好');
      expect(posted.single['owner'], 'A');
      expect(posted.single['instance'], 'C');
      expect(posted.single['op'], 'stream');
      expect(cancelled, [task]);
      await native('close', scope);
      await native('chunk', {'task': task, 'data': 'late'});
      expect((await request(poll))['error'], 'missing_task');
    },
  );

  for (final cancel in [false, true]) {
    test(
      'SSE finish before native completion serializes the next tool (cancel=$cancel)',
      () async {
        final root = await Directory.systemTemp.createTemp('rig-finish');
        await installRigBridge(directory: root.path);
        final backend = NativeRigBackend('turn', 'A', 'C');
        final release = Completer<void>();
        final ops = <String>[];
        addTearDown(() async {
          if (!release.isCompleted) release.complete();
          backend.shutdown();
          messenger.setMockMethodCallHandler(channel, null);
          channel.setMethodCallHandler(null);
          await root.delete(recursive: true);
        });
        messenger.setMockMethodCallHandler(channel, (call) async {
          if (call.method == 'cancel') return null;
          final op = call.arguments['op'] as String;
          ops.add(op);
          if (op == 'stream') {
            await native('chunk', {'task': 'turn', 'data': 'data: [DONE]\n\n'});
            await release.future;
          }
          return Uint8List(1);
        });
        expect(await backend.stream({}).first, contains('[DONE]'));
        final next = backend.post('generate', 'application/json', Uint8List(1));
        await Future<void>.delayed(Duration.zero);
        expect(ops, ['stream']);
        if (cancel) backend.close();
        release.complete();
        if (cancel) {
          await expectLater(
            next,
            throwsA(
              isA<RigFailure>().having((e) => e.code, 'code', 'cancelled'),
            ),
          );
          expect(ops, ['stream']);
        } else {
          expect(await next, hasLength(1));
          expect(ops, ['stream', 'generate']);
        }
      },
    );
  }
}
