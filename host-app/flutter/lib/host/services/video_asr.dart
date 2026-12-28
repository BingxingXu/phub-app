import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';
import 'speech_api.dart';
import 'tiny_asr.dart';

/// One private mailbox per preparation. Native media workers (including the
/// Windows helper process) publish one 16 kHz mono PCM window at a time.
/// Neither credentials nor original video paths cross the boundary.
class VideoAsr {
  VideoAsr(this.config, this.language, this.current);
  final SpeechConfig? config;
  final String language;
  final bool Function() current;
  final dir = Directory.systemTemp.createTempSync('phub-asr-');
  final _api = SpeechApi();
  Timer? _timer;
  bool _busy = false, _closed = false;
  File _file(String name) => File('${dir.path}/$name');
  String start() {
    _timer = Timer.periodic(const Duration(milliseconds: 200), (_) => _read());
    return dir.path;
  }

  Future<void> _read() async {
    if (_busy || _closed) return;
    final input = _file('input.pcm');
    if (!current() || !dir.existsSync()) {
      close();
      return;
    }
    if (!input.existsSync()) return;
    _busy = true;
    try {
      if (await input.length() > 90000 * 32) throw const FormatException();
      final raw = await input.readAsBytes();
      await input.delete();
      final result = raw.isEmpty
          ? []
          : config == null
          ? await TinyAsr.timed(raw, language)
          : await _remote(raw);
      if (!_closed && current()) {
        await (await _file(
          'result.tmp',
        ).writeAsString(jsonEncode(result))).rename(_file('result.json').path);
      }
    } catch (_) {
      if (!_closed) close();
    } finally {
      _busy = false;
    }
  }

  Future<List<List<Object>>> _remote(Uint8List raw) async {
    final rows = <List<Object>>[];
    const step = 10 * 32000;
    for (int i = 0; i < raw.length; i += step) {
      final end = (i + step).clamp(0, raw.length);
      final part = Uint8List.sublistView(raw, i, end);
      if (Int16List.sublistView(part).every((v) => v.abs() < 32)) continue;
      final file = await _file('segment.wav').writeAsBytes(wav(part));
      try {
        if (_closed || !current()) throw StateError('cancelled');
        final text = await _api.transcribe(config!, file, allowSilence: true);
        if (text.trim().isNotEmpty) rows.add([i ~/ 32, end ~/ 32, text.trim()]);
      } finally {
        if (await file.exists()) await file.delete();
      }
    }
    return rows;
  }

  static Uint8List wav(Uint8List pcm) {
    final b = ByteData(44 + pcm.length)
      ..setUint32(0, 0x52494646)
      ..setUint32(4, pcm.length + 36, Endian.little)
      ..setUint32(8, 0x57415645)
      ..setUint32(12, 0x666d7420)
      ..setUint32(16, 16, Endian.little)
      ..setUint16(20, 1, Endian.little)
      ..setUint16(22, 1, Endian.little)
      ..setUint32(24, 16000, Endian.little)
      ..setUint32(28, 32000, Endian.little)
      ..setUint16(32, 2, Endian.little)
      ..setUint16(34, 16, Endian.little)
      ..setUint32(36, 0x64617461)
      ..setUint32(40, pcm.length, Endian.little);
    return b.buffer.asUint8List()..setRange(44, 44 + pcm.length, pcm);
  }

  void close() {
    if (_closed) return;
    _closed = true;
    _timer?.cancel();
    _api.close();
    try {
      dir.deleteSync(recursive: true);
    } on FileSystemException {
      /* Native worker already stopped. */
    }
  }
}
