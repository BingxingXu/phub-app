import 'dart:io';
import 'dart:ui' as ui;

import 'package:cached_network_image_ce/cached_network_image.dart'
    show FileInfo, FileResponse, FileSource;
// The package's analyzer stub omits the IO client and cache directory hooks.
// ignore: implementation_imports
import 'package:cached_network_image_ce/src/cache/default_cache_manager.dart'
    show DefaultCacheManager;
import 'package:http/http.dart' as http;
import 'package:http/io_client.dart';

/// Public URLs include the revision. Keep the original URL as the cache key,
/// even when the server redirects to a temporary download URL.
final marketIconCache = MarketIconCache();

class MarketIconCache extends DefaultCacheManager {
  MarketIconCache({
    super.cacheDirectoryProvider,
    http.Client Function()? client,
  }) : super(
         maxCacheSizeInBytes: 32 * 1024 * 1024,
         httpClientFactory: () => MarketIconClient(
           client?.call() ??
               IOClient(
                 HttpClient()..connectionTimeout = const Duration(seconds: 10),
               ),
         ),
       );

  // Don't pin an interrupted disk write or an HTML error page to a versioned URL.
  @override
  Stream<FileResponse> getFileStream(
    String url, {
    String? key,
    Map<String, String>? headers,
    bool withProgress = false,
  }) async* {
    for (var attempt = 0; ; attempt++) {
      var retry = false;
      await for (final result in super.getFileStream(
        url,
        key: key,
        headers: headers,
        withProgress: withProgress,
      )) {
        if (result is FileInfo) {
          try {
            final buffer = await ui.ImmutableBuffer.fromFilePath(
              result.file.path,
            );
            try {
              (await ui.ImageDescriptor.encoded(buffer)).dispose();
            } finally {
              buffer.dispose();
            }
          } catch (_) {
            await removeFile(key ?? url);
            if (attempt != 0 || result.source != FileSource.Cache) rethrow;
            retry = true;
            break;
          }
        }
        yield result;
      }
      if (!retry) return;
    }
  }
}

/// The disk budget alone does not bound an individual streamed response.
class MarketIconClient extends http.BaseClient {
  MarketIconClient(this._client);
  final http.Client _client;

  @override
  Future<http.StreamedResponse> send(http.BaseRequest request) async {
    final response = await _client
        .send(request)
        .timeout(const Duration(seconds: 15));
    var size = 0;
    final stream = response.stream.timeout(const Duration(seconds: 10)).map((
      chunk,
    ) {
      size += chunk.length;
      if (size > 2 * 1024 * 1024) throw const FormatException('Oversized icon');
      return chunk;
    });
    return http.StreamedResponse(
      stream,
      response.statusCode,
      contentLength: response.contentLength,
      headers: response.headers,
      request: response.request,
      reasonPhrase: response.reasonPhrase,
    );
  }

  @override
  void close() => _client.close();
}
