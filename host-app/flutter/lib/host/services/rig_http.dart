import 'dart:convert';
import 'dart:typed_data';

import 'package:http/http.dart' as http;

import 'rig_skill.dart';
import 'rig_tools.dart';

/// Optional private OpenAI-compatible endpoint configured by a Dart host.
/// Platform accounts instead use native credentialed requests.
class HttpRigBackend extends RigBackend {
  HttpRigBackend(this.endpoint, this._key, {http.Client? client, this.lookup})
    : _client = client ?? http.Client() {
    if (endpoint.scheme != 'https' ||
        endpoint.host.isEmpty ||
        endpoint.userInfo.isNotEmpty ||
        endpoint.hasQuery ||
        endpoint.hasFragment ||
        _key.trim().isEmpty) {
      throw const RigFailure('invalid_endpoint');
    }
  }
  final Uri endpoint;
  final String _key;
  final http.Client _client;
  final Future<String> Function(String)? lookup;
  @override
  Future<String> search(String query) =>
      lookup?.call(query) ?? (throw const RigFailure('search_unavailable'));
  Future<http.StreamedResponse> _send(
    String op,
    String mime,
    Uint8List body,
  ) async {
    final suffix = switch (op) {
      'chat' => 'chat/completions',
      'generate' => 'images/generations',
      'edit' => 'images/edits',
      _ => throw const RigFailure('unsupported'),
    };
    final url = Uri.parse(
      '${endpoint.toString().replaceFirst(RegExp(r"/+$"), "")}/$suffix',
    );
    final req = http.Request('POST', url)
      ..followRedirects = false
      ..headers.addAll({'Authorization': 'Bearer $_key', 'Content-Type': mime})
      ..bodyBytes = body;
    final reply = await _client.send(req);
    if (reply.statusCode != 200) {
      await reply.stream.listen(null).cancel();
      throw RigFailure('http_${reply.statusCode}');
    }
    return reply;
  }

  @override
  Future<Uint8List> post(String op, String mime, Uint8List body) async {
    final reply = await _send(op, mime, body);
    final bytes = BytesBuilder(copy: false);
    await for (final chunk in reply.stream) {
      if (bytes.length + chunk.length > 18 << 20) {
        throw const RigFailure('too_large');
      }
      bytes.add(chunk);
    }
    return bytes.takeBytes();
  }

  @override
  Stream<String> stream(RigJson body) async* {
    final reply = await _send(
      'chat',
      'application/json',
      utf8.encode(jsonEncode({...body, 'model': 'gpt-6-luna', 'stream': true})),
    );
    await for (final line
        in reply.stream
            .transform(utf8.decoder)
            .transform(const LineSplitter())) {
      if (line.startsWith('data:')) yield '$line\n\n';
    }
  }

  @override
  void close() => _client.close();
}
