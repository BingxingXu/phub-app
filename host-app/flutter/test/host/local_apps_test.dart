import 'dart:io';
import 'dart:convert';

import 'package:archive/archive.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/local_apps.dart';

void main() {
  late Directory temp;
  late LocalApps library;
  final bytes = Uint8List.fromList([12, 0, 0, 0, 34, 25, 36, 0, 0, 0, 0, 0]);

  setUp(() {
    temp = Directory.systemTemp.createTempSync('phub-import-test-');
    library = LocalApps('one', Directory('${temp.path}/one'));
  });
  tearDown(() => temp.deleteSync(recursive: true));

  test('picker bounds input and cleans only Android selector copies', () async {
    final dir = Directory('${temp.path}/d024ad2a-af52-3ef8-8a88-206ad55b6666')
      ..createSync();
    final picked = File('${dir.path}/role.JSON')..writeAsStringSync('{}');
    expect(await LocalApps.validatePick(picked.path, ['json'], 2), picked.path);
    await expectLater(
      LocalApps.validatePick(picked.path, ['json'], 1),
      throwsFormatException,
    );
    await expectLater(
      LocalApps.validatePick(picked.path, ['wav'], 2),
      throwsFormatException,
    );
    final outside = File('${temp.path}/role.json')..writeAsStringSync('{}');
    await LocalApps.discardPickerCopy(outside.path, cacheDirectory: temp);
    expect(outside.existsSync(), isTrue);
    await LocalApps.discardPickerCopy(picked.path, cacheDirectory: temp);
    expect(dir.existsSync(), isFalse);
  });

  File package(Map<String, List<int>> entries) {
    final archive = Archive();
    entries.forEach(
      (path, data) => archive.addFile(ArchiveFile.bytes(path, data)),
    );
    return File('${temp.path}/app.zip')
      ..writeAsBytesSync(ZipEncoder().encode(archive));
  }

  test(
    'installs offline, reopens after restart, isolates users and removes',
    () async {
      final file = File('${temp.path}/Example.bundle')..writeAsBytesSync(bytes);
      await library.install(file, () => true);
      final first = (await LocalApps('one', library.root).list()).single;
      expect(first.title, 'Example');
      expect(first.id, matches(r'^local-[0-9a-f]{64}$'));
      final other = LocalApps('two', Directory('${temp.path}/two'));
      expect(await other.list(), isEmpty);
      await expectLater(other.launch(first), throwsFormatException);
      await library.install(
        package({
          'dist/main.lynx.bundle': bytes,
          'dist/app.json': utf8.encode('{"name":"Renamed"}'),
          'dist/res/a.txt': [1],
        }),
        () => true,
      );
      final updated = (await library.list()).single;
      expect(updated.title, 'Renamed');
      expect(updated.id, first.id);
      final args = await library.launch(updated);
      expect(args['bundle'], bytes);
      expect(File('${args["path"]}/res/a.txt').readAsBytesSync(), [1]);
      await library.remove(updated);
      expect(await library.list(), isEmpty);
      expect(file.existsSync(), isTrue);
    },
  );

  test(
    'binds declarations to the installation and keeps market copies separate',
    () async {
      final file = package({
        'main.lynx.bundle': bytes,
        'app.json': utf8.encode('{"networkHosts":["api.example.com"]}'),
      });
      final entry = await library.install(file, () => true);
      final copy = await library.install(
        file,
        () => true,
        offer: PublicPackage(
          'https://example.com/distribution/v1/apps/project/manifest',
          'release',
          'build',
        ),
      );
      expect(entry.id, isNot(copy.id));
      final restored = (await library.list()).singleWhere(
        (e) => e.id == copy.id,
      );
      expect(restored.build, 'build');
      expect(
        restored.matches(
          PublicPackage(
            'https://example.com/distribution/v1/apps/project/manifest',
            'release',
            'other',
          ),
        ),
        isFalse,
      );
      expect(
        restored.matches(
          PublicPackage(
            'https://example.com/distribution/v1/apps/project/manifest',
            'release',
            'build',
          ),
        ),
        isTrue,
      );
      final args = await library.launch(entry);
      expect(jsonDecode(args['manifest'] as String)['networkHosts'], [
        'api.example.com',
      ]);
      File('${args["path"]}/app.json').writeAsStringSync('{}');
      await expectLater(library.launch(entry), throwsFormatException);
      expect((await library.launch(copy))['bundle'], bytes);
      await library.remove(copy);
      expect((await library.list()).single.id, entry.id);
    },
  );

  test(
    'rejects traversal, colliding names and changed account before publication',
    () async {
      for (final name in [
        '../outside',
        'a//b',
        'MAIN.LYNX.BUNDLE',
        'C:/escaped',
      ]) {
        final file = package({
          'main.lynx.bundle': bytes,
          name: [1],
        });
        await expectLater(
          library.install(file, () => true),
          throwsFormatException,
        );
      }
      final valid = package({'main.lynx.bundle': bytes});
      await expectLater(
        library.install(valid, () => false),
        throwsA(isA<PlatformException>()),
      );
      expect(await library.list(), isEmpty);
      expect(library.root.listSync(), isEmpty);
    },
  );
}
