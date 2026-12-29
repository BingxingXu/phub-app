import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:phub_desktop/host/services/speech_api.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final tts = SpeechConfig.edit(
    SpeechKind.tts,
    address: 'https://tts.example/v1/audio/speech',
    model: 'synth',
    voice: 'a',
    key: 'key1',
  );
  final asr = SpeechConfig.edit(
    SpeechKind.asr,
    address: 'https://asr.example/v1/',
    model: 'recognize',
    key: 'key2',
  );
  test('speech settings persist independently by owner and service', () async {
    FlutterSecureStorage.setMockInitialValues({});
    final prefs = SpeechPreferences('one');
    await prefs.save(SpeechKind.tts, tts);
    await prefs.save(SpeechKind.asr, asr);
    final same = SpeechPreferences('one');
    await same.load();
    expect(same.active(SpeechKind.tts)?.label, 'synth-a');
    expect(same.active(SpeechKind.asr)?.label, 'recognize');
    await same.save(SpeechKind.tts, tts, enabled: false);
    await same.save(SpeechKind.asr, null);
    final guest = SpeechPreferences('other');
    await guest.load();
    expect(guest[SpeechKind.tts], isNull);
    final reopened = SpeechPreferences('one');
    await reopened.load();
    expect(reopened.active(SpeechKind.tts), isNull);
    expect(reopened[SpeechKind.tts]?.label, 'synth-a');
    expect(reopened[SpeechKind.asr], isNull);
  });
  test(
    'never reuse credentials at a changed endpoint or accept insecure URLs',
    () {
      for (final url in [
        'https://other.example/v1',
        'http://tts.example/v1',
        'https://user@tts.example/v1',
        'https://tts.example/?key=x',
      ]) {
        expect(
          () => SpeechConfig.edit(
            SpeechKind.tts,
            address: url,
            model: 'new',
            voice: 'b',
            key: '',
            previous: tts,
          ),
          throwsA(isA<PlatformException>()),
        );
      }
    },
  );
  test(
    'speech synthesis uses JSON and transcription uses a multipart file',
    () async {
      final dir = await Directory.systemTemp.createTemp('phub-api-test');
      addTearDown(() => dir.delete(recursive: true));
      final file = await File('${dir.path}/personal-name.wav')
          .writeAsString('testaudio');
      final api = SpeechApi(
        client: MockClient((req) async {
          expect(req.method, 'POST');
          expect(req.followRedirects, false);
          if (req.url.host == 'tts.example') {
            expect(req.url.path, '/v1/audio/speech');
            expect(req.headers['authorization'], 'Bearer key1');
            expect(jsonDecode(utf8.decode(req.bodyBytes)), {
              'model': 'synth',
              'voice': 'a',
              'input': '你好',
              'response_format': 'mp3',
            });
            return http.Response.bytes([1, 2], 200);
          }
          expect(
            req.url.toString(),
            'https://asr.example/v1/audio/transcriptions',
          );
          expect(req.headers['authorization'], 'Bearer key2');
          expect(
            req.headers['content-type'],
            startsWith('multipart/form-data'),
          );
          expect(req.body, contains('name="model"'));
          expect(req.body, contains('recognize'));
          expect(req.body, contains('filename="audio.wav"'));
          expect(req.body, isNot(contains('personal-name')));
          expect(req.body, contains('testaudio'));
          return http.Response.bytes(utf8.encode('{"text":"识别结果"}'), 200);
        }),
      );
      addTearDown(api.close);
      expect(await api.synthesize(tts, '你好'), [1, 2]);
      expect(await api.transcribe(asr, file), '识别结果');
    },
  );
  test(
    'video ASR streams only the selected WAV window, without a second file',
    () async {
      final api = SpeechApi(
        client: MockClient((request) async {
          final body = latin1.decode(request.bodyBytes);
          expect(body, contains('filename="audio.wav"'));
          expect(body, contains('RIFF${".".padRight(40, ".")}testdata'));
          return http.Response('{"text":""}', 200);
        }),
      );
      addTearDown(api.close);
      final header = Uint8List.fromList(ascii.encode('RIFF'.padRight(44, '.')));
      expect(
        await api.transcribeWav(
          asr,
          header,
          Stream.fromIterable([ascii.encode('test'), ascii.encode('data')]),
          8,
        ),
        '',
      );
      expect(
        () => api.transcribeWav(asr, header, const Stream.empty(), 320002),
        throwsA(isA<PlatformException>()),
      );
    },
  );

  test('authentication failures exclude server response details', () async {
    final api = SpeechApi(
      client: MockClient(
        (_) async => http.Response('secret server message', 401),
      ),
    );
    addTearDown(api.close);
    await expectLater(
      api.synthesize(tts, 'hello'),
      throwsA(
        isA<PlatformException>()
            .having((e) => e.code, 'code', 'speech_auth')
            .having((e) => e.message, 'message', isNull),
      ),
    );
  });
}
