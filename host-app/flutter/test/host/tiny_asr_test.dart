import 'dart:io';
import 'package:phub_desktop/host/services/video_asr.dart';
import 'package:flutter/services.dart';
import 'dart:typed_data';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/tiny_asr.dart';

void main() {
  test('TinyASR rejects invalid and truncated WAV data', () {
    expect(() => TinyAsr.pcm(Uint8List(6)), throwsFormatException);
    expect(() => TinyAsr.pcm(Uint8List(50)), throwsFormatException);
  });
  test('TinyASR downmixes 32 kHz stereo PCM16 and bounds chunks', () {
    final wav = ByteData(52)
      ..setUint32(0, 0x52494646)
      ..setUint32(8, 0x57415645)
      ..setUint32(12, 0x666d7420)
      ..setUint32(16, 16, Endian.little)
      ..setUint16(20, 1, Endian.little)
      ..setUint16(22, 2, Endian.little)
      ..setUint32(24, 32000, Endian.little)
      ..setUint16(32, 4, Endian.little)
      ..setUint16(34, 16, Endian.little)
      ..setUint32(36, 0x64617461)
      ..setUint32(40, 8, Endian.little)
      ..setInt16(44, -32768, Endian.little);
    expect(TinyAsr.pcm(wav.buffer.asUint8List()), [-.5]);
    wav.setUint32(40, 1024, Endian.little);
    expect(() => TinyAsr.pcm(wav.buffer.asUint8List()), throwsFormatException);
  });
  test('Video ASR writes 16kHz mono WAV for custom API', () {
    final bytes = Uint8List.fromList([0, 128, 0, 0, 0, 64]);
    expect(TinyAsr.pcm(VideoAsr.wav(bytes)), [-1, 0, 0.5]);
  });
  const fixture = String.fromEnvironment('TINYASR_FIXTURE');
  if (fixture.isNotEmpty) {
    test('offline Mandarin WAV through bundled native assets', () async {
      TestWidgetsFlutterBinding.ensureInitialized();
      final dir = await Directory.systemTemp.createTemp('tiny-offline-');
      addTearDown(() => dir.delete(recursive: true));
      for (final name in ['zh.tzf', 'silero_vad.onnx', 'en-ru-uk.tzf']) {
        await TinyAsr.unpack(
          dir,
          name,
          await rootBundle.load('native/tinyasr/models/$name.gz'),
        );
      }
      final result = await TinyAsr.recognize(
        File('$fixture/1.wav'),
        models: dir,
      );
      expect(result, contains('语音识别'));
      expect(result, contains('本地模型'));
      final english = File('$fixture/en.wav');
      expect(
        (await TinyAsr.recognize(
          english,
          models: dir,
          language: 'en',
        )).toLowerCase(),
        contains('speech recognition'),
      );
      final pcm = TinyAsr.pcm(await english.readAsBytes());
      final raw = Int16List.fromList(
        pcm.map((v) => (v * 32768).round()).toList(),
      );
      final lines = await TinyAsr.timed(
        Uint8List.view(raw.buffer),
        'en',
        models: dir,
      );
      expect(lines.join().toLowerCase(), contains('speech recognition'));
    });
  }
}
