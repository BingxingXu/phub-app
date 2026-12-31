import 'dart:typed_data';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/chat_recorder.dart';

void main() {
  test('signed peaks, short clips and one minute maximum', () {
    final pcm = VoiceBuffer();
    pcm.add(Uint8List.fromList([0, 128]));
    expect(pcm.peak, 32768);
    expect(
      pcm.wav,
      throwsA(
        isA<PlatformException>().having((e) => e.code, 'code', 'record_short'),
      ),
    );
    pcm.add(Uint8List(62 * 32000));
    final wav = pcm.wav();
    expect(wav.length, 44 + 60 * 32000);
    expect(String.fromCharCodes(wav.take(4)), 'RIFF');
    final header = ByteData.sublistView(wav);
    expect(header.getUint32(24, Endian.little), 16000);
    expect(header.getUint32(40, Endian.little), 60 * 32000);
    expect(header.getInt16(44, Endian.little), -32768);
  });
}
