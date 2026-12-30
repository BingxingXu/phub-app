import 'dart:convert';
import 'dart:ui' as ui;
import 'dart:typed_data';

import 'package:http/http.dart' as http;

import 'rig_skill.dart';

/// Download the one-hour URL immediately. No provider task polling, redirects
/// or model headers. Inline responses remain supported for private backends.
Future<Uint8List> generatedImageBytes(
  Map<String, dynamic> response,
  http.Client client,
) async {
  final rows = response['data'];
  if (rows is! List || rows.isEmpty || rows.first is! Map) {
    throw const RigFailure('missing_image_data');
  }
  final item = rows.first as Map;
  final link = item['url'];
  final encoded = link == null
      ? item['b64_json']
      : (link is String &&
                link.startsWith('data:image/') &&
                link.contains(';base64,')
            ? link.split(',').last
            : null);
  const limit = 12 << 20;
  if (encoded is String && encoded.length <= 16 << 20) {
    final bytes = base64Decode(encoded);
    if (bytes.length < 16 || bytes.length > limit) {
      throw const RigFailure('invalid_image');
    }
    return bytes;
  }
  final uri = link is String && link.length <= 8192 ? Uri.tryParse(link) : null;
  if (uri == null ||
      uri.scheme != 'https' ||
      uri.userInfo.isNotEmpty ||
      uri.port != 443 ||
      uri.hasFragment ||
      !RegExp(r'^[a-f0-9]{32}\.r2\.cloudflarestorage\.com$')
          .hasMatch(uri.host) ||
      !uri.queryParameters.containsKey('X-Amz-Signature')) {
    throw const RigFailure('image_origin');
  }
  try {
    final request = http.Request('GET', uri)..followRedirects = false;
    final reply = await client
        .send(request)
        .timeout(const Duration(seconds: 40));
    if (reply.statusCode != 200 || (reply.contentLength ?? 0) > limit) {
      await reply.stream.listen(null).cancel();
      throw RigFailure('image_http_${reply.statusCode}');
    }
    final bytes = BytesBuilder(copy: false);
    await for (final part in reply.stream.timeout(
      const Duration(seconds: 40),
    )) {
      if (bytes.length + part.length > limit) {
        throw const RigFailure('too_large');
      }
      bytes.add(part);
    }
    if (bytes.length < 16) throw const RigFailure('invalid_image');
    return bytes.takeBytes();
  } on RigFailure {
    rethrow;
  } catch (_) {
    throw const RigFailure('image_download');
  }
}

// Stay within Lynx's inline URL budget even for noisy, portrait or alpha images.
Future<Uint8List> rigThumbnail(Uint8List bytes) async {
  final buffer = await ui.ImmutableBuffer.fromUint8List(bytes);
  try {
    final descriptor = await ui.ImageDescriptor.encoded(buffer);
    try {
      final w = descriptor.width, h = descriptor.height;
      if (w <= 0 || h <= 0 || w * h > 24000000) {
        throw const RigFailure('invalid_image');
      }
      final ratio = (288 / (w > h ? w : h)).clamp(0.0, 1.0);
      final codec = await descriptor.instantiateCodec(
        targetWidth: (w * ratio).round().clamp(1, 288),
        targetHeight: (h * ratio).round().clamp(1, 288),
      );
      try {
        final image = (await codec.getNextFrame()).image;
        try {
          final data = await image.toByteData(format: ui.ImageByteFormat.png);
          if (data == null || data.lengthInBytes > 390000) {
            throw const RigFailure('invalid_image');
          }
          return data.buffer.asUint8List(
            data.offsetInBytes,
            data.lengthInBytes,
          );
        } finally {
          image.dispose();
        }
      } finally {
        codec.dispose();
      }
    } finally {
      descriptor.dispose();
    }
  } catch (e) {
    throw const RigFailure('invalid_image');
  } finally {
    buffer.dispose();
  }
}
