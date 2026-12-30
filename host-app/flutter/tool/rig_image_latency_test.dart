// Opt in only. Two billable calls, using production serialization and downloads.
// Do not log request contents, credentials, generated IDs or signed URLs.
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:image/image.dart' as img;
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:phub_desktop/host/services/rig_http.dart';
import 'package:phub_desktop/host/services/rig_media.dart';

class _Meter extends http.BaseClient {
  final _client = http.Client();
  final clock = Stopwatch();
  final timings = <String, num>{};
  @override
  Future<http.StreamedResponse> send(http.BaseRequest request) async {
    timings.clear();
    clock.reset();
    clock.start();
    final reply = await _client.send(request);
    if (reply.statusCode != 200) {
      final data = await reply.stream.bytesToString();
      final detail = jsonDecode(data)['error'];
      final message = detail is Map ? detail['message'].toString() : '';
      final safe = message.replaceAll(
        RegExp(r'https?://\S+|[A-Za-z0-9_-]{42,}'),
        '[redacted]',
      );
      stdout.writeln(
        'HTTP ${reply.statusCode}, ${clock.elapsedMilliseconds} ms: ${safe.substring(0, safe.length.clamp(0, 200))}',
      );
      return http.StreamedResponse(const Stream.empty(), reply.statusCode);
    }
    final header = reply.headers['server-timing'] ?? '';
    for (final m in RegExp(
      r'(upstream|generation|model);\s*dur=([\d.]+)',
    ).allMatches(header)) {
      final n = num.tryParse(m[2]!);
      if (n != null) timings[m[1]!] = n;
    }
    return reply;
  }

  @override
  void close() {
    _client.close();
  }
}

class _TimingBackend extends HttpRigBackend {
  _TimingBackend(super.endpoint, super.key, this.api) : super(client: api);
  final _Meter api;
  int urlAt = 0, responseBytes = 0, downloadAt = 0;
  @override
  Future<Uint8List> post(String op, String mime, Uint8List body) async {
    stdout.writeln('Request: $op, ${body.length} bytes');
    final data = await super.post(op, mime, body);
    urlAt = api.clock.elapsedMicroseconds;
    responseBytes = data.length;
    final payload = jsonDecode(utf8.decode(data));
    final uri = Uri.parse(payload['data'][0]['url'] as String);
    expect(uri.scheme, 'https');
    expect(uri.host.endsWith('.r2.cloudflarestorage.com'), true);
    downloadAt = api.clock.elapsedMicroseconds;
    return data;
  }
}

void main() {
  test('live New API URL latency for generation and reference edit', () async {
    final env = Platform.environment;
    final out = Directory(env['RIG_OUTPUT']!);
    final api = _Meter();
    final backend = _TimingBackend(
      Uri.parse(env['RIG_BASE']!),
      env['RIG_TEST_KEY']!,
      api,
    );
    addTearDown(backend.shutdown);
    final rows = <Map<String, Object>>[];
    final mode = env['RIG_IMAGE_MODE'] ?? 'both';
    final operations = switch (mode) {
      'edit' => ['edit'],
      'generate' => ['generate'],
      'both' => ['generate', 'edit'],
      _ => throw ArgumentError('mode'),
    };
    Uint8List? source = mode == 'edit'
        ? await File(env['RIG_REFERENCE']!).readAsBytes()
        : null;
    final edge = int.tryParse(env['RIG_REFERENCE_EDGE'] ?? '');
    if (source != null && edge != null) {
      final decoded = img.decodeImage(source)!;
      final scaled = img.copyResize(
        decoded,
        width: edge,
        interpolation: img.Interpolation.linear,
      );
      source = img.encodeJpg(scaled, quality: 85);
      await File('${out.path}/ref-$edge.jpg').writeAsBytes(source);
      stdout.writeln(
        'Reference: ${scaled.width}x${scaled.height}, ${source.length} bytes',
      );
    }
    if (source != null && env['RIG_THUMBNAIL'] == '1') {
      source = await rigThumbnail(source);
    }
    for (final op in operations) {
      final total = Stopwatch()..start();
      final image = await backend.generate(
        op == 'generate'
            ? 'A still life photograph of a single small matte blue ceramic teapot beside one bright orange, on ivory paper, soft side light. Square framing, no text.'
            : 'Keep the composition, lighting, background and the orange unchanged. Change the blue ceramic teapot to a glossy deep emerald green glaze.',
        source,
      );
      final elapsed = api.clock.elapsedMicroseconds;
      total.stop();
      final row = {
        'op': op,
        'model': 'gpt-image-2',
        'url_us': backend.urlAt,
        'download_us': elapsed - backend.downloadAt,
        'end_to_end_us': total.elapsedMicroseconds,
        'response_bytes': backend.responseBytes,
        'image_bytes': image.length,
        'server_timing_ms': Map.of(api.timings),
      };
      rows.add(row);
      stdout.writeln(jsonEncode(row));
      await File('${out.path}/latency-$mode${edge ?? ''}.json')
          .writeAsString(jsonEncode(rows));
      await File('${out.path}/$op${edge ?? ''}.png').writeAsBytes(image);
      expect(image.length, greaterThan(1024));
      source = image;
    }
  }, timeout: const Timeout(Duration(minutes: 45)));
}
