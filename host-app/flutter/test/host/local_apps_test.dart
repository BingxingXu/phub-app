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
