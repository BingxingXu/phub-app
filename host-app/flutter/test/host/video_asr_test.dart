import 'dart:async';
import 'dart:io';
import 'dart:typed_data';
import 'dart:convert';

import 'package:flutter/foundation.dart' show debugPrint;
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/io_client.dart';
import 'package:phub_desktop/host/services/speech_api.dart';
import 'package:path_provider_platform_interface/path_provider_platform_interface.dart';
import 'package:phub_desktop/host/services/video_asr.dart';
import 'package:phub_desktop/host/services/tiny_asr.dart';

class Storage extends PathProviderPlatform {
  final dir = Directory.systemTemp.createTempSync('asr-storage-');
  @override
  Future<String> getApplicationSupportPath() async => dir.path;
}

// The opt-in transport test binds only a local ephemeral port.
class _Loopback extends HttpOverrides {}

class _StreamingSink extends http.BaseClient {
  final sizes = <int>[];
  int largestChunk = 0, total = 0;
  int audioBytes = 0;
  void Function()? onAudio;
  final received = Completer<void>();
  Completer<void>? response;
  bool closed = false;
  String transcript = 'ok';

  @override
  void close() => closed = true;

  @override
  Future<http.StreamedResponse> send(http.BaseRequest request) async {
    final file = (request as http.MultipartRequest).files.single;
    sizes.add(file.length);
    await for (final chunk in request.finalize()) {
      if (chunk.length > largestChunk) largestChunk = chunk.length;
      total += chunk.length;
      if (chunk.length >= 1024) {
        audioBytes += chunk.length;
        onAudio?.call();
      }
    }
    if (!received.isCompleted) received.complete();
    await response?.future;
    return http.StreamedResponse(
      Stream.value(utf8.encode(jsonEncode({'text': transcript}))),
      200,
    );
  }
}

void _publish(
  String path,
  int seconds, {
  bool silent = false,
  int tail = 0,
  Set<int> silentWindows = const {},
}) {
  final tmp = File('$path/input.tmp');
  final output = tmp.openSync(mode: FileMode.write);
  try {
    final part = Uint8List(32000);
    for (int i = 0; i < seconds; i++) {
      part[0] = silent || silentWindows.contains(i ~/ 10) ? 0 : 80;
      output.writeFromSync(part);
    }
    if (tail > 0) output.writeFromSync(part, 0, tail);
  } finally {
    output.closeSync();
  }
  tmp.renameSync('$path/input.pcm');
}

Future<void> _until(bool Function() done, {int seconds = 4}) async {
  final timer = Stopwatch()..start();
  while (!done() && timer.elapsed < Duration(seconds: seconds)) {
    await Future<void>.delayed(const Duration(milliseconds: 10));
  }
  expect(done(), isTrue);
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final config = SpeechConfig.edit(
    SpeechKind.asr,
    address: 'https://asr.example/v1/',
    model: 'test',
    key: 'unused',
  );
  VideoAsr remote(_StreamingSink sink, [bool Function()? allowed]) {
    final session = http.runWithClient(
      () => VideoAsr(config, 'en', allowed ?? () => true),
      () => sink,
    );
    addTearDown(session.close);
    return session;
  }

  test('revoking while a response is held closes the transport before another window', () async {
    var allowed = true;
    final sink = _StreamingSink()..response = Completer<void>();
    final session = remote(sink, () => allowed);
    final path = session.start();
    _publish(path, 30);
    await sink.received.future.timeout(const Duration(seconds: 3));
    allowed = false;
    await Future<void>.delayed(const Duration(milliseconds: 500));
    final interrupted = sink.closed;
    // Even if the user grants access later, a late response belongs to the old task.
    allowed = true;
    sink.response!.complete();
    await Future<void>.delayed(const Duration(milliseconds: 300));
    expect(interrupted, isTrue);
    expect(sink.sizes, [320044]);
    expect(Directory(path).existsSync(), isFalse);
  });

  test('revoke inside an upload stops delivery of later PCM chunks', () async {
    var allowed = true;
    final sink = _StreamingSink()
      ..onAudio = () {
        allowed = false;
      };
    final path = remote(sink, () => allowed).start();
    _publish(path, 20);
    await _until(() => sink.closed);
    expect(sink.audioBytes, 16 * 1024);
    expect(sink.sizes, [320044]);
    expect(Directory(path).existsSync(), isFalse);
  });

  test(
    'a replacement input cannot be uploaded or consumed as the previous window',
    () async {
      final sink = _StreamingSink()..response = Completer<void>();
      final path = remote(sink).start();
      _publish(path, 20);
      await sink.received.future.timeout(const Duration(seconds: 3));
      _publish(path, 20);
      sink.response!.complete();
      await _until(() => sink.closed || File('$path/result.json').existsSync());
      expect(sink.sizes, [320044]);
      expect(File('$path/result.json').existsSync(), isFalse);
    },
  );

  test('explicit cancellation discards a late first reply without sending a second window', () async {
    final sink = _StreamingSink()..response = Completer<void>();
    final session = remote(sink);
    final path = session.start();
    _publish(path, 90);
    await sink.received.future.timeout(const Duration(seconds: 3));
    session.close();
    sink.response!.complete();
    await Future<void>.delayed(const Duration(milliseconds: 300));
    expect(sink.sizes, [320044]);
    expect(sink.closed, isTrue);
    expect(Directory(path).existsSync(), isFalse);
  });

  test('only complete millisecond intervals are uploaded', () async {
    final sink = _StreamingSink();
    final path = remote(sink).start();
    _publish(path, 10, tail: 2);
    final result = File('$path/result.json');
    await _until(result.existsSync);
    expect(sink.sizes, [320044]);
    expect(jsonDecode(result.readAsStringSync()), [
      [0, 10000, 'ok'],
    ]);
  });

  for (final tail in [1, 32]) {
    test(
      'odd or oversized PCM is rejected before any request (tail $tail)',
      () async {
        final sink = _StreamingSink();
        final path = remote(sink).start();
        _publish(path, tail == 1 ? 10 : 90, tail: tail);
        await _until(() => sink.closed);
        expect(sink.sizes, isEmpty);
        expect(Directory(path).existsSync(), isFalse);
      },
    );
  }

  test(
    'a result is never overwritten before the native producer consumes it',
    () async {
      final sink = _StreamingSink();
      final path = remote(sink).start();
      final result = File('$path/result.json')..writeAsStringSync('[]');
      _publish(path, 2);
      await Future<void>.delayed(const Duration(milliseconds: 450));
      expect(sink.sizes, isEmpty);
      expect(result.readAsStringSync(), '[]');
      result.deleteSync();
      await _until(result.existsSync);
      expect(sink.sizes, [64044]);
    },
  );

  test(
    'a transcript exceeding the native mailbox limit stops further uploads',
    () async {
      final sink = _StreamingSink()..transcript = 'x' * (1 << 20);
      final path = remote(sink).start();
      _publish(path, 20);
      await _until(() => sink.closed || File('$path/result.json').existsSync());
      expect(sink.sizes, [320044]);
      expect(Directory(path).existsSync(), isFalse);
    },
  );

  test('remote ASR skips a silent window and streams the final partial window', () async {
    final sink = _StreamingSink();
    final session = remote(sink);
    final path = session.start();
    final result = File('$path/result.json');
    final timer = Stopwatch()..start();
    _publish(path, 85, silentWindows: {1});
    while (!await result.exists() && timer.elapsedMilliseconds < 5000) {
      await Future<void>.delayed(const Duration(milliseconds: 10));
    }
    final rows = jsonDecode(await result.readAsString()) as List;
    expect(sink.sizes, [...List.filled(7, 320044), 160044]);
    expect(sink.largestChunk, 16 * 1024);
    expect(rows[1], [20000, 30000, 'ok']);
    expect(rows.last, [80000, 85000, 'ok']);
    expect(Directory(path).listSync().map((file) => file.path), [result.path]);
    // The mailbox polls every 200 ms. This includes that wait, not the network.
    final metrics = 'ASR requests=${sink.sizes.length} bytes=${sink.total} '
        'peak=${sink.largestChunk} ms=${timer.elapsedMilliseconds}';
    if (const bool.fromEnvironment('PHUB_TIMELINE_BENCH')) {
      debugPrint(metrics);
    } else {
      printOnFailure(metrics);
    }
  });

  if (const bool.fromEnvironment('TINYASR_SYNTHETIC')) {
    test('loopback HTTP cancellation blocks further uploads and discards the response', () async {
      final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
      addTearDown(() => server.close(force: true));
      final client = HttpOverrides.runWithHttpOverrides(
        () => HttpClient()..findProxy = (_) => 'DIRECT',
        _Loopback(),
      );
      final config = SpeechConfig(
        base: 'http://127.0.0.1:${server.port}/v1',
        model: 'local-test',
        key: 'fixture',
        voice: '',
        enabled: true,
      );
      var granted = true;
      final session = http.runWithClient(
        () => VideoAsr(config, 'en', () => granted),
        () => IOClient(client),
      );
      addTearDown(session.close);
      final pending = Completer<void>();
      var requests = 0;
      var count = 0;
      server.listen((request) async {
        requests++;
        await for (final bytes in request) {
          count += bytes.length;
        }
        if (!pending.isCompleted) pending.complete();
        try {
          await Future<void>.delayed(const Duration(milliseconds: 800));
          request.response.write('{"text":"late"}');
          await request.response.close();
        } on IOException {
          // The transport is expected to have closed during the delayed reply.
        }
      });
      final path = session.start();
      _publish(path, 90);
      await pending.future.timeout(const Duration(seconds: 4));
      granted = false;
      await _until(() => !Directory(path).existsSync(), seconds: 2);
      granted = true;
      await Future<void>.delayed(const Duration(seconds: 1));
      expect(requests, 1);
      expect(count, inInclusiveRange(320044, 321044));
      expect(File('$path/result.json').existsSync(), isFalse);
    });

    test('native file mode handles a 90 second silent mailbox and reopens for the next window', () async {
      final store = Storage();
      final original = PathProviderPlatform.instance;
      addTearDown(() => PathProviderPlatform.instance = original);
      PathProviderPlatform.instance = store;
      addTearDown(() => store.dir.delete(recursive: true));
      final session = VideoAsr(null, 'en', () => true);
      addTearDown(session.close);
      final folder = session.start();
      for (final seconds in [90, 1]) {
        _publish(folder, seconds, silent: true);
        final result = File('$folder/result.json');
        await _until(
          () => result.existsSync() || !Directory(folder).existsSync(),
          seconds: 60,
        );
        expect(jsonDecode(result.readAsStringSync()), isEmpty);
        result.deleteSync();
      }
    }, timeout: const Timeout(Duration(minutes: 2)));
  }
  const fixture = String.fromEnvironment('TINYASR_FIXTURE');
  if (fixture.isEmpty) return;
  test('both language choices via native video mailbox', () async {
    final store = Storage();
    final original = PathProviderPlatform.instance;
    addTearDown(() => PathProviderPlatform.instance = original);
    PathProviderPlatform.instance = store;
    addTearDown(() => store.dir.delete(recursive: true));
    for (final lang in ['zh-Hans', 'en']) {
      final session = VideoAsr(null, lang, () => true);
      final folder = session.start();
      try {
        for (final _ in [1, 2]) {
          final data = TinyAsr.pcm(
            File('$fixture/${lang == "en" ? "en" : "1"}.wav').readAsBytesSync(),
          );
          final pcm = Int16List.fromList(
            data.map((v) => (v * 32768).round()).toList(),
          );
          File('$folder/input.tmp')
              .writeAsBytesSync(Uint8List.view(pcm.buffer));
          File('$folder/input.tmp').renameSync('$folder/input.pcm');
          final f = File('$folder/result.json');
          for (int i = 0; i < 120 && !f.existsSync(); i++) {
            await Future.delayed(const Duration(milliseconds: 100));
          }
          final rows = jsonDecode(f.readAsStringSync());
          if (lang == 'zh-Hans') expect(rows.last[2], contains('模型'));
          expect(rows.last[1], lessThanOrEqualTo(pcm.length ~/ 16));
          expect(
            rows.toString().toLowerCase(),
            contains(lang == 'en' ? 'speech recognition' : '语音识别'),
          );
          for (final r in rows) {
            expect(r[0], lessThan(r[1]));
          }
          f.deleteSync();
        }
      } finally {
        session.close();
      }
      expect(Directory(folder).existsSync(), false);
    }
  });
}
