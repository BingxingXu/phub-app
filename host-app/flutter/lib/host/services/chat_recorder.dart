import 'dart:async';
import 'dart:math';
import 'dart:typed_data';

import 'package:flutter/services.dart';
import 'package:record/record.dart';

/// Mono PCM16 at 16 kHz, matching the ASR and playback formats.
class VoiceBuffer {
  final _pcm = BytesBuilder();
  int peak = 0;
  void add(Uint8List bytes) {
    final n = min(bytes.length, 60 * 32000 - _pcm.length);
    final samples = ByteData.sublistView(bytes, 0, n);
    peak = 0;
    for (var i = 0; i + 1 < n; i += 2) {
      peak = max(peak, samples.getInt16(i, Endian.little).abs());
    }
    _pcm.add(Uint8List.sublistView(bytes, 0, n));
  }

  Uint8List wav() {
    final size = _pcm.length;
    if (size < 16000) throw PlatformException(code: 'record_short');
    if (size.isOdd) throw PlatformException(code: 'failed');
    final data = Uint8List(44 + size);
    data.setAll(0, 'RIFF'.codeUnits);
    data.setAll(8, 'WAVEfmt '.codeUnits);
    data.setAll(36, 'data'.codeUnits);
    ByteData.sublistView(data)
      ..setUint32(4, size + 36, Endian.little)
      ..setUint32(16, 16, Endian.little)
      ..setUint16(20, 1, Endian.little)
      ..setUint16(22, 1, Endian.little)
      ..setUint32(24, 16000, Endian.little)
      ..setUint32(28, 32000, Endian.little)
      ..setUint16(32, 2, Endian.little)
      ..setUint16(34, 16, Endian.little)
      ..setUint32(40, size, Endian.little);
    data.setAll(44, _pcm.takeBytes());
    return data;
  }
}

class ChatRecorder {
  _Capture? _active;
  int get peak => _active?.buffer.peak ?? 0;

  Future<bool> start() async {
    if (_active != null) return false;
    final capture = _active = _Capture();
    try {
      if (!await capture.device.hasPermission()) {
        throw PlatformException(code: 'microphone');
      }
      if (capture.cancelled) return false;
      final stream = await capture.device.startStream(
        const RecordConfig(
          encoder: AudioEncoder.pcm16bits,
          sampleRate: 16000,
          numChannels: 1,
        ),
      );
      capture.subscription = stream.listen(
        capture.buffer.add,
        onError: (Object e) {
          capture.failed = true;
        },
      );
      if (capture.cancelled) return false;
      capture.ready = true;
      return true;
    } finally {
      if (!capture.ready) await _close(capture);
    }
  }

  Future<void> _close(_Capture capture) async {
    capture.ready = false;
    try {
      await capture.subscription?.cancel();
    } finally {
      try {
        await capture.device.dispose();
      } finally {
        _active = null;
      }
    }
  }

  Future<void> cancel() async {
    final capture = _active;
    if (capture == null) return;
    capture.cancelled = true;
    if (capture.ready) await _close(capture);
  }

  Future<({String token, Uint8List wav})> finish() async {
    final capture = _active;
    if (capture == null || !capture.ready) {
      throw PlatformException(code: 'cancelled');
    }
    capture.ready = false;
    try {
      await capture.device.stop();
      if (capture.cancelled) throw PlatformException(code: 'cancelled');
      if (capture.failed) throw PlatformException(code: 'failed');
      final random = Random.secure();
      final token = List.generate(
        16,
        (_) => random.nextInt(256).toRadixString(16).padLeft(2, '0'),
      ).join();
      return (token: token, wav: capture.buffer.wav());
    } finally {
      await _close(capture);
    }
  }
}

class _Capture {
  final device = AudioRecorder();
  final buffer = VoiceBuffer();
  StreamSubscription<Uint8List>? subscription;
  bool cancelled = false, ready = false, failed = false;
}
