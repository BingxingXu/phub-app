@DefaultAsset('package:phub_desktop/host/services/rig_image.dart')
library;

import 'dart:convert';

import 'dart:ffi';
import 'dart:isolate';
import 'dart:typed_data';

import 'package:ffi/ffi.dart';
import 'package:http/http.dart' as http;
import 'package:flutter/services.dart' show MethodChannel, PlatformException;

import 'rig_skill.dart';
import 'rig_media.dart';

@Native<IntPtr Function(Pointer<Uint8>, Size, Pointer<Uint8>, Size)>(
  symbol: 'phub_rig_image',
)
external int _image(
  Pointer<Uint8> input,
  int length,
  Pointer<Uint8> output,
  int capacity,
);

enum ImageAction {
  analyze(Duration(minutes: 10)),
  // Allow the Android host's 16-minute call plus credential lookup and decoding.
  edit(Duration(minutes: 17));

  const ImageAction(this.timeout);
  final Duration timeout;
}

class StudioRequest {
  const StudioRequest(this.analysis, this.edit, {this.skill});
  final RigSkill? skill;
  final String analysis, edit;
  factory StudioRequest.parse(String raw) {
    final v = jsonDecode(raw);
    if (v is! Map ||
        !(v['version'] == 1 && v.length == 3 ||
            v['version'] == 2 && v.length == 4 && v['skill'] != null) ||
        ![
          v['analysis'],
          if (v['version'] != 2 || v['edit'] != '') v['edit'],
        ].every(
          (s) => s is String && s.trim().isNotEmpty && s.length <= 2000,
        )) {
      throw const FormatException('Invalid image request');
    }
    return StudioRequest(
      v['analysis'],
      v['edit'],
      skill: v['version'] == 2 ? RigSkill.parse(v['skill']) : null,
    );
  }
}

// A synchronous ABI for all runtimes. Only the bounded request conversion runs here.
Map<String, dynamic> imagePlan(
  ImageAction action,
  String model,
  String prompt,
  Uint8List png,
) {
  final bytes = utf8.encode(
    jsonEncode({
      'version': 1,
      'operation': action.name,
      'model': model,
      'prompt': prompt,
      'png': base64Encode(png),
    }),
  );
  if (bytes.length > 8 << 20) throw const FormatException();
  return using((arena) {
    final input = arena<Uint8>(bytes.length);
    input.asTypedList(bytes.length).setAll(0, bytes);
    final capacity = bytes.length + 1024;
    final output = arena<Uint8>(capacity);
    final size = _image(input, bytes.length, output, capacity);
    if (size <= 0 || size > capacity) throw const FormatException();
    return jsonDecode(utf8.decode(output.asTypedList(size)))
        as Map<String, dynamic>;
  });
}

typedef ImageResult = ({String? text, Uint8List? image});
ImageResult readImageResult(ImageAction action, Uint8List bytes) {
  final body = jsonDecode(utf8.decode(bytes));
  if (action == ImageAction.analyze) {
    final text = body['choices'][0]['message']['content'] as String;
    if (text.trim().isEmpty || text.length > 16000) {
      throw const FormatException();
    }
    return (text: text.trim(), image: null);
  }
  throw const FormatException('Expected analysis response');
}

class StudioTransport {
  static const channel = MethodChannel('phub/image-studio/v1');
  final _client = http.Client();
  bool _closed = false;
  void close() {
    _closed = true;
    _client.close();
  }

  Future<ImageResult> run(
    ImageAction action,
    String prompt,
    Uint8List png, {
    required String model,
    String? base,
    String? key,
    RigSkill? skill,
  }) async {
    if (action == ImageAction.analyze && skill != null) {
      String? observation;
      final answer = await runRigSkill(
        id: skill.id,
        read: skill.read,
        prompt: png.isEmpty
            ? prompt
            : '必须先调用 inspect_image 观察本次选图，再结合观察结果回答。\n$prompt',
        tools: {
          if (png.isNotEmpty)
            'inspect_image': RigTool(
              'Inspect the current user-selected image once. No arguments.',
              {
                'type': 'object',
                'properties': <String, dynamic>{},
                'additionalProperties': false,
              },
              (args) async {
                if (args.isNotEmpty || _closed) throw const FormatException();
                observation ??= (await run(
                  action,
                  prompt,
                  png,
                  model: model,
                  base: base,
                  key: key,
                )).text!;
                return observation;
              },
            ),
        },
        model: (body) async {
          if (_closed) throw const FormatException();
          final bytes = await _post(
            action,
            {...body, 'model': model},
            base,
            key,
          );
          return jsonDecode(utf8.decode(bytes)) as RigJson;
        },
      );
      if (png.isNotEmpty && observation == null || answer.length > 16000) {
        throw const FormatException('No image inspection');
      }
      return (text: answer, image: null);
    }
    final plan = await Isolate.run(() => imagePlan(action, model, prompt, png));
    final bytes = await _post(action, plan, base, key);
    if (action == ImageAction.edit) {
      final data = await Isolate.run(
        () => jsonDecode(utf8.decode(bytes)) as RigJson,
      );
      return (text: null, image: await generatedImageBytes(data, _client));
    }
    return Isolate.run(() => readImageResult(action, bytes));
  }

  Future<Uint8List> _post(
    ImageAction action,
    RigJson plan,
    String? base,
    String? key,
  ) async {
    final path = action == ImageAction.edit
        ? '/images/edits'
        : '/chat/completions';
    final url = Uri.parse(
      '${base?.trim().replaceFirst(RegExp(r"/+$"), "") ?? "https://host.invalid/v1"}$path',
    );
    if (url.scheme != 'https' ||
        url.host.isEmpty ||
        url.userInfo.isNotEmpty ||
        url.hasQuery ||
        url.hasFragment ||
        (base != null && (key == null || key.trim().isEmpty))) {
      throw const FormatException();
    }
    final http.BaseRequest req;
    if (action == ImageAction.edit) {
      final data = base64Decode(plan.remove('image') as String);
      req = http.MultipartRequest('POST', url)
        ..fields.addAll(plan.cast<String, String>())
        ..files.add(
          http.MultipartFile.fromBytes(
            'image',
            data,
            filename: 'reference.png',
            contentType: http.MediaType('image', 'png'),
          ),
        );
    } else {
      req = http.Request('POST', url)
        ..headers['Content-Type'] = 'application/json'
        ..bodyBytes = utf8.encode(jsonEncode(plan));
    }
    req.followRedirects = false;
    if (_closed) throw const FormatException();
    final Uint8List bytes;
    if (base == null) {
      final payload = await req.finalize().toBytes();
      if (_closed) throw const FormatException();
      bytes = (await channel.invokeMethod<Uint8List>('submit', {
        'action': action.name,
        'contentType': req.headers['Content-Type'],
        'body': payload,
      }))!;
    } else {
      req.headers['Authorization'] = 'Bearer ${key!.trim()}';
      final response = await _client.send(req);
      if (response.statusCode != 200) {
        throw PlatformException(code: 'http_${response.statusCode}');
      }
      final buf = BytesBuilder(copy: false);
      await for (final part in response.stream) {
        if (buf.length + part.length > 18 << 20) throw const FormatException();
        buf.add(part);
      }
      bytes = buf.takeBytes();
    }
    return bytes;
  }
}
