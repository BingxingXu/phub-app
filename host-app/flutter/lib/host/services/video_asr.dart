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
  static const _maxResultBytes = 1 << 20; // Smallest native mailbox limit.
  static const _readSize = 16 * 1024;
  Timer? _timer, _deadline;
  bool _busy = false, _closed = false;
  File _file(String name) => File('${dir.path}/$name');
  String start() {
    if (_closed) throw StateError('closed');
    _timer ??= Timer.periodic(
      const Duration(milliseconds: 200),
      (_) => _read(),
    );
    return dir.path;
  }

  bool get authorized =>
      !_closed && config?.enabled != false && current() && dir.existsSync();

  // Producers wait for the last result before publishing another window. A new
  // input while we own the current one means the previous request is obsolete.
  void _checkWindow() {
    if (!authorized ||
        _file('input.pcm').existsSync() ||
        _file('result.json').existsSync()) {
      throw StateError('cancelled');
    }
  }

  Future<void> _read() async {
    // Poll consent even while the transport is waiting for a server reply.
    if (!authorized) {
      close();
      return;
    }
    if (_busy || _file('result.json').existsSync()) return;
    final published = _file('input.pcm');
    if (!published.existsSync()) return;
    _busy = true;
    // All native producers stop waiting after four minutes.
    _deadline = Timer(const Duration(minutes: 4), close);
    try {
      final input = await published.rename(_file('working.pcm').path);
      final bytes = await input.length();
      if (bytes.isOdd || bytes > 90000 * 32) throw const FormatException();
      _checkWindow();
      final result = config == null
          ? await TinyAsr.timedFile(input, language)
          : await _remote(input, bytes);
      _checkWindow();
      await input.delete();
      final encoded = utf8.encode(jsonEncode(result));
      if (encoded.length > _maxResultBytes) throw const FormatException();
      final staged = await _file('result.tmp').writeAsBytes(encoded);
      _checkWindow();
      // No async gap between the final consent check and the atomic commit.
      staged.renameSync(_file('result.json').path);
    } catch (_) {
      close();
    } finally {
      _deadline?.cancel();
      _deadline = null;
      _busy = false;
      // A Windows open handle may have prevented deletion during cancellation.
      if (_closed && dir.existsSync()) _removeDirectory();
    }
  }

  Stream<List<int>> _audio(RandomAccessFile reader, int start, int end) async* {
    await reader.setPosition(start);
    while (start < end) {
      _checkWindow();
      final bytes = await reader.read((end - start).clamp(1, _readSize));
      if (bytes.isEmpty) throw const FormatException();
      _checkWindow();
      yield bytes;
      start += bytes.length;
    }
  }

  Future<List<List<Object>>> _remote(File input, int length) async {
    final rows = <List<Object>>[];
    const step = 10 * 32000;
    var remaining = _maxResultBytes - 2;
    final reader = await input.open();
    try {
      final buffer = Uint8List(_readSize);
      for (int i = 0; i + 32 <= length; i += step) {
        final end = (i + step).clamp(0, length);
        await reader.setPosition(i);
        bool audible = false;
        for (int offset = i; offset < end; offset += buffer.length) {
          _checkWindow();
          final n = (end - offset).clamp(0, buffer.length);
          if (await reader.readInto(buffer, 0, n) != n) {
            throw const FormatException();
          }
          if (Int16List.sublistView(buffer, 0, n).any((v) => v.abs() >= 32)) {
            audible = true;
            break;
          }
        }
        if (!audible) continue;
        _checkWindow();
        final text = await _api.transcribeWav(
          config!,
          _header(end - i),
          _audio(reader, i, end),
          end - i,
        );
        _checkWindow();
        if (text.isEmpty) continue;
        if (text.length > remaining) throw const FormatException();
        final row = <Object>[i ~/ 32, end ~/ 32, text];
        remaining -=
            utf8.encode(jsonEncode(row)).length + (rows.isEmpty ? 0 : 1);
        if (remaining < 0) throw const FormatException();
        rows.add(row);
      }
    } finally {
      await reader.close();
    }
    return rows;
  }

  static Uint8List wav(Uint8List pcm) {
    return Uint8List(44 + pcm.length)
      ..setAll(0, _header(pcm.length))
      ..setAll(44, pcm);
  }

  static Uint8List _header(int bytes) {
    final b = ByteData(44)
      ..setUint32(0, 0x52494646)
      ..setUint32(4, bytes + 36, Endian.little)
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
      ..setUint32(40, bytes, Endian.little);
    return b.buffer.asUint8List();
  }

  void close() {
    if (_closed) return;
    _closed = true;
    _timer?.cancel();
    _deadline?.cancel();
    _api.close();
    _removeDirectory();
  }

  void _removeDirectory() {
    try {
      dir.deleteSync(recursive: true);
    } on FileSystemException {
      /* Native worker already stopped. */
    }
  }
}
