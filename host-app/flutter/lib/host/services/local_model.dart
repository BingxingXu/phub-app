@DefaultAsset('package:phub_desktop/host/services/rig_image.dart')
library;

import 'dart:convert';
import 'dart:ffi';
import 'dart:io';
import 'dart:ui' as ui;

import 'package:ffi/ffi.dart';
import 'package:flutter/services.dart' show PlatformException, Uint8List;

@Native<
  Pointer<Void> Function(
    Pointer<Void>,
    Pointer<Utf8>,
    Size,
    Pointer<Uint8>,
    Size,
  )
>(symbol: 'phub_local_start')
external Pointer<Void> _start(
  Pointer<Void> api,
  Pointer<Utf8> request,
  int size,
  Pointer<Uint8> pixels,
  int bytes,
);
@Native<Int32 Function(Pointer<Void>, Pointer<Uint8>)>(
  symbol: 'phub_local_poll',
)
external int _poll(Pointer<Void> session, Pointer<Uint8> out);
@Native<Void Function(Pointer<Void>)>(symbol: 'phub_local_free')
external void _free(Pointer<Void> session);

// Libraries stay loaded while detached Rust workers finish cancelled turns.
// No model input or provider metadata participates in library resolution.
final _library = switch (Platform.operatingSystem) {
  'android' => DynamicLibrary.open('libphub_llm.so'),
  'ios' => DynamicLibrary.process(),
  'windows' => DynamicLibrary.executable(),
  'macos' => DynamicLibrary.open(
    '${File(Platform.resolvedExecutable).parent.parent.path}/Frameworks/libPHubLlama.dylib',
  ),
  _ => throw UnsupportedError('llama.cpp'),
};
final _api = _library
    .lookupFunction<Pointer<Void> Function(), Pointer<Void> Function()>(
      'phub_llama_v2',
    )();

Future<Uint8List> _rgb(Uint8List jpeg, Map<String, Object?> request) async {
  final codec = await ui.instantiateImageCodec(jpeg);
  try {
    final image = (await codec.getNextFrame()).image;
    try {
      if (image.width > 512 || image.height > 512) {
        throw PlatformException(code: 'invalid');
      }
      request['width'] = image.width;
      request['height'] = image.height;
      final rgba = (await image.toByteData())!.buffer.asUint8List();
      final rgb = Uint8List(image.width * image.height * 3);
      for (int i = 0, j = 0; i < rgb.length; i += 3, j += 4) {
        rgb[i] = rgba[j];
        rgb[i + 1] = rgba[j + 1];
        rgb[i + 2] = rgba[j + 2];
      }
      return rgb;
    } finally {
      image.dispose();
    }
  } finally {
    codec.dispose();
  }
}

final _exact = RegExp(
  r'选项[：:]|只(?:说|输出|回答|返回|照抄)|选择题|计算|JSON',
  caseSensitive: false,
);
final _task = RegExp(
  r'详细|解释|分析|介绍|总结|列出|步骤|攻略|故事|写一|写个|翻译|代码|为什么|怎么|如何|举例|长文|计划|推荐|\d+\s*[字句行段条个]',
);

Future<Map> runLocalModel(
  Map provider,
  Map input,
  Uint8List? jpeg,
  void Function(String) delta,
  bool Function() cancelled,
) async {
  final text = input['modelText'] as String;
  final system = input['system'] as String;
  final precise =
      jpeg != null || _exact.hasMatch(text) || _exact.hasMatch(system);
  final request = <String, Object?>{
    'path': provider['path'],
    'profile': provider['profile'],
    'system': system,
    'history': input['history'],
    'modelText': text,
    'precise': precise,
    'brief':
        !precise &&
        text.length <= 48 &&
        RegExp('[一-鿿]').hasMatch(text) &&
        !_task.hasMatch(text) &&
        !_task.hasMatch(system),
  };
  Uint8List? pixels;
  if (jpeg != null) {
    if (provider['projector'] == null) {
      throw PlatformException(code: 'vision_missing');
    }
    request['projector'] = provider['projector'];
    pixels = await _rgb(jpeg, request);
  }
  if (cancelled()) throw PlatformException(code: 'cancelled');
  final session = using((arena) {
    final data = jsonEncode(request).toNativeUtf8(allocator: arena);
    final rgb = pixels == null
        ? nullptr.cast<Uint8>()
        : arena<Uint8>(pixels.length);
    if (pixels != null) rgb.asTypedList(pixels.length).setAll(0, pixels);
    return _start(_api, data, data.length, rgb, pixels?.length ?? 0);
  });
  if (session == nullptr) throw PlatformException(code: 'local_inference');
  final out = calloc<Uint8>(4096);
  try {
    final result = StringBuffer();
    final decoder = utf8.decoder.startChunkedConversion(_Output(result, delta));
    while (!cancelled()) {
      final n = _poll(session, out);
      if (n == 0) {
        await Future<void>.delayed(const Duration(milliseconds: 12));
        continue;
      }
      if (n == -5) {
        decoder.close();
        final answer = result.toString().trim();
        if (answer.isEmpty) throw PlatformException(code: 'local_inference');
        return {'text': answer};
      }
      if (n < 0) {
        throw PlatformException(
          code: switch (n) {
            -2 => 'local_context',
            -3 => 'cancelled',
            -4 => 'vision_missing',
            _ => 'local_inference',
          },
        );
      }
      decoder.add(out.asTypedList(n));
    }
    throw PlatformException(code: 'cancelled');
  } finally {
    _free(session);
    calloc.free(out);
  }
}

class _Output extends StringConversionSinkBase {
  _Output(this.buffer, this.delta);
  final StringBuffer buffer;
  final void Function(String) delta;
  @override
  void addSlice(String str, int start, int end, bool isLast) {
    if (start == end) return;
    final piece = str.substring(start, end);
    buffer.write(piece);
    delta(piece);
  }

  @override
  void close() {}
}
