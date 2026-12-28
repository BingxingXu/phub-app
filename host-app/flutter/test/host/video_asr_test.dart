import 'dart:io';
import 'dart:typed_data';
import 'dart:convert';
import 'package:flutter_test/flutter_test.dart';
import 'package:path_provider_platform_interface/path_provider_platform_interface.dart';
import 'package:phub_desktop/host/services/video_asr.dart';
import 'package:phub_desktop/host/services/tiny_asr.dart';

class Storage extends PathProviderPlatform {
  final dir = Directory.systemTemp.createTempSync('asr-storage-');
  @override
  Future<String> getApplicationSupportPath() async => dir.path;
}

void main() {
  const fixture = String.fromEnvironment('TINYASR_FIXTURE');
  if (fixture.isEmpty) return;

  TestWidgetsFlutterBinding.ensureInitialized();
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
          File(
            '$folder/input.tmp',
          ).writeAsBytesSync(Uint8List.view(pcm.buffer));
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
