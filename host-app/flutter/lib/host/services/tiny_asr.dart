@DefaultAsset('package:phub_desktop/host/services/tiny_asr.dart')
library;

import 'dart:async';
import 'dart:convert';
import 'dart:ffi';
import 'dart:io';
import 'dart:isolate';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:ffi/ffi.dart';
import 'package:flutter/services.dart' show rootBundle;
import 'package:path_provider/path_provider.dart';

typedef _Ptr = Pointer<Void>;
typedef _Str = Pointer<Utf8>;
@Native<_Ptr Function(_Str, _Str, _Str, Size)>(symbol: 'tinyasr_load_file')
external _Ptr _load(_Str model, _Str vad, _Str error, int size);
@Native<Void Function(_Ptr, Uint32)>(symbol: 'tinyasr_set_threads')
external void _threads(_Ptr m, int n);
@Native<_Ptr Function(_Ptr, _Str, Uint32, _Str, Size)>(
  symbol: 'tinyasr_file_new',
)
external _Ptr _open(_Ptr model, _Str language, int beam, _Str error, int size);
@Native<Void Function(_Ptr, Pointer<Float>, Size)>(symbol: 'tinyasr_file_push')
external void _push(_Ptr file, Pointer<Float> data, int n);
@Native<Int32 Function(_Ptr, _Str, Size)>(symbol: 'tinyasr_file_push_pcm16')
external int _pushPcm16(_Ptr file, _Str path, int bytes);
@Native<_Str Function(_Ptr)>(symbol: 'tinyasr_file_next')
external _Str _next(_Ptr file);
@Native<Void Function(_Ptr)>(symbol: 'tinyasr_file_finish')
external void _finish(_Ptr file);
@Native<Void Function(_Ptr)>(symbol: 'tinyasr_file_free')
external void _close(_Ptr file);
@Native<Void Function(_Ptr)>(symbol: 'tinyasr_free')
external void _free(_Ptr m);

class TinyAsr {
  static const revision = '39021c5372df3d311c9968583c60331e03ab097b';
  static const _files = {
    'en-ru-uk.tzf': (
      38257705,
      '78ab8bfdf294829dcc804ec9403283bb9ce4e69483ea59812c49ea5934b7ee69',
      '5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53',
    ),
    'zh.tzf': (
      49852403,
      '77e634e6b16298862169df056b9f279dc9d4fd13f982eccc4f690c86a35e1bdd',
      '5c381dab6ed388ac485c957835e3fe0d67edaebf00c98163b0666dabab478eea',
    ),
    'silero_vad.onnx': (
      2204103,
      'f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31',
      '4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13',
    ),
  };
  static Future<Directory> _folder() async => Directory(
    '${(await getApplicationSupportDirectory()).path}/tinyasr/$revision',
  );
  static Future<bool> _valid(File f, String name) async {
    final spec = _files[name]!;
    return await f.exists() &&
        await f.length() == spec.$1 &&
        (await sha256.bind(f.openRead()).first).toString() == spec.$2;
  }

  static String model(String language) =>
      language == 'en' ? 'en-ru-uk.tzf' : 'zh.tzf';
  static Iterable<String> files(String language) => [
    model(language),
    'silero_vad.onnx',
  ];
  static Future<void> install(String language) async {
    final dir = await _folder();
    for (final name in files(language)) {
      final dest = File('${dir.path}/$name');
      if (await _valid(dest, name)) continue;
      final asset = await rootBundle.load('native/tinyasr/models/$name.gz');
      await Isolate.run(() => unpack(dir, name, asset));
    }
  }

  static Future<void> unpack(Directory dir, String name, ByteData asset) async {
    await dir.create(recursive: true);
    final tmp = await dir.createTemp('extract-');
    try {
      final bytes = Uint8List.sublistView(asset);
      if (sha256.convert(bytes).toString() != _files[name]!.$3) {
        throw StateError('TinyASR asset: $name');
      }
      final output = File('${tmp.path}/$name');
      await Stream<List<int>>.value(bytes)
          .transform(gzip.decoder)
          .pipe(output.openWrite());
      if (!await _valid(output, name)) throw StateError('TinyASR: $name');
      await output.rename('${dir.path}/$name');
    } finally {
      await tmp.delete(recursive: true);
    }
  }

  static Future<String> recognize(
    File audio, {
    Directory? models,
    String language = 'zh-Hans',
  }) async {
    final folder = models ?? await _folder();
    for (final name in files(language)) {
      if (!await _valid(File('${folder.path}/$name'), name)) {
        throw StateError('TinyASR models');
      }
    }
    if (await audio.length() > 32 * 1024 * 1024) throw const FormatException();
    return Isolate.run(
      () => decode(folder, pcm(audio.readAsBytesSync()), language),
    );
  }

  // Convert PCM16 WAV to the mono 16 kHz float stream required by TinyASR.
  static Float32List pcm(Uint8List bytes) {
    final data = ByteData.sublistView(bytes);
    int u32(int i) => data.getUint32(i, Endian.little);
    int u16(int i) => data.getUint16(i, Endian.little);
    if (bytes.length < 44 || u32(0) != 0x46464952 || u32(8) != 0x45564157) {
      throw const FormatException();
    }
    int rate = 0, channels = 0;
    for (int i = 12; i + 8 <= bytes.length;) {
      final tag = u32(i), len = u32(i + 4);
      i += 8;
      if (i + len > bytes.length) throw const FormatException();
      if (tag == 0x20746d66) {
        if (len < 16 || u16(i) != 1 || u16(i + 14) != 16) {
          throw const FormatException();
        }
        channels = u16(i + 2);
        rate = u32(i + 4);
        if (channels < 1 ||
            channels > 2 ||
            rate < 8000 ||
            rate > 96000 ||
            u16(i + 12) != channels * 2) {
          throw const FormatException();
        }
      }
      if (tag == 0x61746164 && rate != 0) {
        final n = len ~/ (channels * 2);
        if (n < 2 || len % (channels * 2) != 0 || n > rate * 300) {
          throw const FormatException();
        }
        final out = Float32List(n * 16000 ~/ rate);
        for (var j = 0; j < out.length; j++) {
          final k = i + (j * rate ~/ 16000) * channels * 2;
          final value = data.getInt16(k, Endian.little);
          out[j] = channels == 1
              ? value / 32768
              : (value + data.getInt16(k + 2, Endian.little)) / 65536;
        }
        return out;
      }
      i += len + (len & 1);
    }
    throw const FormatException();
  }

  /// The native TinyASR worker streams PCM from the decoder's private file.
  static Future<List<List<Object>>> timedFile(
    File input,
    String language, {
    Directory? models,
  }) async {
    final bytes = await input.length();
    if (bytes == 0) return [];
    if (bytes.isOdd || bytes > 90000 * 32) throw const FormatException();
    if (models == null) await install(language);
    final dir = models ?? await _folder();
    return Isolate.run(() {
      final lines = <List<Object>>[];
      decode(dir, Float32List(0), language, lines, input.path, bytes);
      return lines;
    });
  }

  static Future<List<List<Object>>> timed(
    Uint8List raw,
    String language, {
    Directory? models,
  }) async {
    if (models == null) await install(language);
    final dir = models ?? await _folder();
    return Isolate.run(() {
      final samples = Int16List.sublistView(raw);
      final audio = Float32List(samples.length);
      for (var i = 0; i < samples.length; i++) {
        audio[i] = samples[i] / 32768;
      }
      final lines = <List<Object>>[];
      decode(dir, audio, language, lines);
      return lines;
    });
  }

  static String decode(
    Directory dir,
    Float32List audio,
    String language, [
    List<List<Object>>? lines,
    String? pcmPath,
    int pcmBytes = 0,
  ]) => using((arena) {
    _Str str(String s) => s.toNativeUtf8(allocator: arena);
    final err = arena<Uint8>(512).cast<Utf8>();
    final model = _load(
      str('${dir.path}/${TinyAsr.model(language)}'),
      str('${dir.path}/silero_vad.onnx'),
      err,
      512,
    );
    if (model == nullptr) throw StateError(err.toDartString());
    try {
      _threads(model, 3);
      final file = _open(model, str(language), 0, err, 512);
      if (file == nullptr) throw StateError(err.toDartString());
      try {
        final text = StringBuffer();
        void drain() {
          while (true) {
            final piece = _next(file);
            if (piece == nullptr) break;
            for (final word in jsonDecode(piece.toDartString()) as List) {
              if (word['join'] != true && text.isNotEmpty) text.write(' ');
              text.write(word['text']);
              if (lines != null) {
                final limit = pcmPath == null
                    ? audio.length ~/ 16
                    : pcmBytes ~/ 32;
                final value = word['text'] as String;
                if (limit == 0 || value.trim().isEmpty) continue;
                final start = ((word['start'] as num) * 1000).round().clamp(
                  0,
                  limit - 1,
                );
                final end = ((word['end'] as num) * 1000).round().clamp(
                  start + 1,
                  limit,
                );
                final previous = lines.isEmpty ? '' : lines.last[2] as String;
                final span = lines.isEmpty ? 0 : end - (lines.last[0] as int);
                if (lines.isEmpty ||
                    start - (lines.last[1] as int) > 700 ||
                    span > 10000 ||
                    (span > 3000 && RegExp(r'[，,；;、]$').hasMatch(previous)) ||
                    RegExp(r'[。！？.!?]$').hasMatch(previous)) {
                  lines.add([start, end, value]);
                } else {
                  lines.last[1] = end;
                  lines.last[2] =
                      '${lines.last[2]}${word['join'] == true ? '' : ' '}$value';
                }
              }
            }
          }
        }

        if (pcmPath != null && _pushPcm16(file, str(pcmPath), pcmBytes) != 1) {
          throw const FormatException('Invalid video audio window');
        }
        final block = arena<Float>(16000);
        for (int i = 0; i < audio.length; i += 16000) {
          final n = (audio.length - i).clamp(0, 16000);
          block.asTypedList(n).setRange(0, n, audio, i);
          _push(file, block, n);
          drain();
        }
        _finish(file);
        drain();
        return text.toString().trim();
      } finally {
        _close(file);
      }
    } finally {
      _free(model);
    }
  });
}
