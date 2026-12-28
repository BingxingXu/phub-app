import 'dart:convert';
import 'dart:io';
import 'package:crypto/crypto.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/runner.dart';

void main() {
  test(
    'unknown artwork does not hide other apps or reuse stale files',
    () async {
      final root = Directory.systemTemp.createTempSync();
      addTearDown(() => root.deleteSync(recursive: true));
      final icon = File('${root.path}/studio.png');
      final bytes = [137, 80, 78, 71, 13, 10, 26, 10, 1];
      icon.writeAsBytesSync(bytes);
      final catalog = File('${root.path}/preview-catalog.json');
      final row = {
        'id': 'studio',
        'kind': 'lynx',
        'mode': 'standard',
        'method': 'ready',
        'title': 'Studio',
        'icon': 'new-icon',
        'description': 'Preview',
      };
      Future<void> load() async {
        catalog.writeAsStringSync(
          jsonEncode([
            row,
            {...row, 'id': 'other', 'icon': 'radio'},
          ]),
        );
        await MiniApp.load(root);
        expect(MiniApp.values.map((app) => app.id), ['studio', 'other']);
        expect(MiniApp.values.last.icon, PreviewIcon.radio);
      }

      await load();
      expect(MiniApp.values.first.icon, PreviewIcon.play);
      expect(MiniApp.values.first.art, isNull);
      row['artSha256'] = sha256.convert(bytes).toString();
      await load();
      expect(MiniApp.values.first.art, bytes);
      icon.writeAsBytesSync([...bytes, 2]);
      await load();
      expect(MiniApp.values.first.art, isNull);
    },
  );

  test('empty distributions and malformed catalogs never add previews', () async {
    final root = Directory.systemTemp.createTempSync();
    addTearDown(() => root.deleteSync(recursive: true));
    await MiniApp.load(root);
    expect(MiniApp.values, isEmpty);
    const row =
        '{"id":"studio","kind":"lynx","mode":"standard","method":"ready","title":"Studio","icon":"play","description":"Preview"}';
    final catalog = File('${root.path}/preview-catalog.json');
    for (final content in [
      '[$row]',
      '[$row,$row]',
      '[${row.replaceAll("studio", "../app")}]',
      '[1]',
    ]) {
      catalog.writeAsStringSync(content);
      await MiniApp.load(root);
      expect(MiniApp.values.length, content == '[$row]' ? 1 : 0);
    }
  });
}
