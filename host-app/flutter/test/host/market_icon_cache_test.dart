import 'dart:io';
import 'dart:typed_data';

import 'package:cached_network_image_ce/cached_network_image.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:phub_desktop/host/services/market_icon_cache.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  late Directory directory;
  const first = 'https://example.org/market-icons/app/1.jpg';
  const next = 'https://example.org/market-icons/app/2.jpg';
  var requests = 0;
  final icon = File('test/fixtures/icon.png').readAsBytesSync();
  Uint8List response = icon;
  MarketIconCache create() => MarketIconCache(
    cacheDirectoryProvider: () async => directory,
    client: () => MockClient((request) async {
      requests++;
      return http.Response.bytes(response, 200);
    }),
  );
  Future<FileInfo> load(MarketIconCache cache, String url) async =>
      await cache.getFileStream(url).last as FileInfo;

  setUp(() async {
    requests = 0;
    response = icon;
    directory = await Directory.systemTemp.createTemp('phub-icons-');
    addTearDown(() => directory.delete(recursive: true));
  });

  test(
    'cold start reads disk offline and new icon versions fetch once',
    () async {
      final cache = create();
      await load(cache, first);
      await cache.dispose();
      final reopened = create();
      addTearDown(reopened.dispose);
      expect((await load(reopened, first)).source, FileSource.Cache);
      expect(requests, 1);
      await load(reopened, next);
      expect((await load(reopened, next)).source, FileSource.Cache);
      expect(requests, 2);
    },
  );

  test('corrupt cache recovers and invalid responses are evicted', () async {
    final cache = create();
    addTearDown(cache.dispose);
    final image = await load(cache, first);
    await image.file.writeAsBytes([0]);
    await load(cache, first);
    expect(requests, 2);
    response = Uint8List(10);
    await expectLater(load(cache, next), throwsA(anything));
    expect(await cache.getFileFromCache(next), isNull);
    response = Uint8List(2 * 1024 * 1024 + 1);
    await expectLater(load(cache, next), throwsFormatException);
    expect(await cache.getFileFromCache(next), isNull);
  });
}
