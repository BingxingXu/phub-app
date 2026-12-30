import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';

import 'package:http/http.dart' as http;

import 'rig_skill.dart';
import 'rig_media.dart';
import 'rig_store.dart';

typedef RigRpc = Future<RigJson> Function(RigJson request);

/// The host selects the channel, server and credentials, never a model argument.
abstract class RigBackend {
  Future<Uint8List> post(String op, String mime, Uint8List body);
  Stream<String> stream(RigJson body);
  Future<String> search(String query);
  void close();
  Future<RigJson> json(String op, RigJson body) async {
    final data = await post(
      op,
      'application/json',
      utf8.encode(jsonEncode(body)),
    );
    return jsonDecode(utf8.decode(data)) as RigJson;
  }

  Future<RigJson> complete(RigJson body) =>
      json('chat', {...body, 'model': 'gpt-6-luna'});
  Future<Uint8List> generate(String prompt, Uint8List? source) async {
    final fields = {
      'model': 'gpt-image-2',
      'prompt': prompt,
      'size': '1024x1024',
    };
    final RigJson result;
    if (source == null) {
      result = await json('generate', fields);
    } else {
      final type = imageFormat(source);
      final request =
          http.MultipartRequest(
              'POST',
              Uri.https('host.invalid', '/images/edits'),
            )
            ..fields.addAll(fields)
            ..files.add(
              http.MultipartFile.fromBytes(
                'image',
                source,
                filename: 'reference.$type',
                contentType: http.MediaType('image', type),
              ),
            );
      final data = await request.finalize().toBytes();
      result = jsonDecode(
        utf8.decode(await post('edit', request.headers['Content-Type']!, data)),
      ) as RigJson;
    }
    return generatedImageBytes(result, downloads);
  }

  final downloads = http.Client();
  void shutdown() {
    downloads.close();
    close();
  }

  Future<String> inspect(String prompt, List<Uint8List> frames) async {
    final reply = await complete({
      'messages': [
        {
          'role': 'user',
          'content': [
            {'type': 'text', 'text': prompt},
            for (final data in frames)
              {
                'type': 'image_url',
                'image_url': {
                  'url':
                      'data:image/${imageFormat(data)};base64,${base64Encode(data)}',
                },
              },
          ],
        },
      ],
    });
    return rigText(reply['choices'][0]['message']['content'], 48000);
  }
}

String imageFormat(Uint8List bytes) => bytes.first == 137
    ? 'png'
    : bytes.first == 255
    ? 'jpeg'
    : 'webp';

/// JSON-RPC transport is provided by trusted code or an app callback. No
/// model-selected URLs, executables, bearer credentials or arbitrary methods.
class RigMcp {
  RigMcp(this.rpc, this.allowed);
  final RigRpc rpc;
  final Set<String> allowed;
  int _seq = 0;
  Future<RigJson> _call(String method, RigJson params) async {
    final id = ++_seq;
    final response = await rpc({
      'jsonrpc': '2.0',
      'id': id,
      'method': method,
      'params': params,
    });
    if (response['jsonrpc'] != '2.0' ||
        response['id'] != id ||
        response['error'] != null ||
        response['result'] is! RigJson) {
      throw const RigFailure('mcp_protocol');
    }
    return response['result'];
  }

  Future<Map<String, RigTool>> discover() async {
    final init = await _call('initialize', {
      'protocolVersion': '2025-06-18',
      'capabilities': {},
      'clientInfo': {'name': 'phub-rig', 'version': '1'},
    });
    if (init['protocolVersion'] != '2025-06-18' ||
        init['capabilities']?['tools'] == null) {
      throw const RigFailure('mcp_version');
    }
    await rpc({'jsonrpc': '2.0', 'method': 'notifications/initialized'});
    final result = <String, RigTool>{};
    String? cursor;
    for (int page = 0; page < 8; page++) {
      final listing = await _call('tools/list', {'cursor': ?cursor});
      for (final definition in listing['tools'] as List) {
        if (!allowed.contains(definition['name'])) continue;
        final name = rigName(definition['name']);
        if (result.containsKey(name)) throw const RigFailure('tool_conflict');
        result[name] = RigTool(
          rigText(definition['description'] ?? name, 2048),
          definition['inputSchema'],
          (args) async {
            if (!allowed.contains(name)) throw const RigFailure('denied');
            final value = await _call('tools/call', {
              'name': name,
              'arguments': args,
            });
            if (value['isError'] == true) {
              throw const RigFailure('mcp_tool_error');
            }
            return value['structuredContent'] ?? value['content'];
          },
        );
      }
      cursor = listing['nextCursor'];
      if (cursor == null) return result;
    }
    throw const RigFailure('mcp_limit');
  }
}

RigTool _tool(
  String description,
  List<String> keys,
  FutureOr<Object?> Function(RigJson args) execute,
) => RigTool(
  description,
  {
    'type': 'object',
    'properties': {
      for (final key in keys) key: {'type': 'string'},
    },
    'required': keys,
    'additionalProperties': false,
  },
  (args) {
    if (args.length != keys.length || keys.any((k) => args[k] is! String)) {
      throw const RigFailure('invalid_arguments');
    }
    return execute(args);
  },
);

const rigPublicTools = {
  'generate_image',
  'edit_image',
  'inspect_image',
  'video_inspect',
  'web_search',
  'file_list',
  'file_read',
  'file_write',
};

class RigTools {
  RigTools(this.store, this.backend, this.stop, this.notify);
  final RigStore store;
  final RigBackend backend;
  final RigCancellation stop;
  final RigProgress notify;
  final outputs = <RigJson>[];
  bool _generated = false;
  Future<RigJson> _generate(String prompt, String? source) async {
    if (_generated) throw const RigFailure('generation_limit');
    _generated = true;
    final ref = source == null ? null : await store.picture(source);
    stop.check();
    final bytes = await backend.generate(rigText(prompt, 3000), ref);
    stop.check();
    final id = rigToken();
    await store.image(id, bytes);
    final item = {
      'id': id,
      'type': 'image/${imageFormat(bytes)}',
      'bytes': bytes.length,
    };
    outputs.add(item);
    notify({'type': 'artifact', 'artifact': item});
    return item;
  }

  Map<String, RigTool> available({
    String? image,
    List<RigJson> frames = const [],
  }) => {
    'generate_image': _tool(
      'Generate one image from a detailed prompt. Return its artifact ID. Call only once.',
      ['prompt'],
      (a) => _generate(a['prompt'], null),
    ),
    if (image != null)
      'edit_image': _tool(
        'Edit the attached image. Return its artifact ID. Call only once.',
        ['prompt'],
        (a) => _generate(a['prompt'], image),
      ),
    if (image != null)
      'inspect_image': _tool(
        'Answer a question about the attached image.',
        ['question'],
        (a) async => backend.inspect(rigText(a['question'], 3000), [
          await store.picture(image),
        ]),
      ),
    if (frames.isNotEmpty)
      'video_inspect': _tool(
        'Inspect time-stamped frames of the attached video in chronological order.',
        ['question'],
        (a) async {
          final data = <Uint8List>[];
          int last = -1, total = 0;
          for (final f in frames) {
            final ms = f['ms'] as int;
            if (ms <= last) throw const RigFailure('invalid_frame');
            last = ms;
            final bytes = await store.picture(rigName(f['id']));
            total += bytes.length;
            if (total > 5 << 20) throw const RigFailure('too_large');
            data.add(bytes);
          }
          return backend.inspect(
            '${rigText(a["question"], 3000)}\nFrame timestamps (ms): ${frames.map((f) => f["ms"]).join(", ")}',
            data,
          );
        },
      ),
    'web_search': _tool(
      'Search using the account’s configured search provider.',
      ['query'],
      (a) async {
        final text = await backend.search(rigText(a['query'], 480));
        if (text.isEmpty) throw const RigFailure('search_unavailable');
        return text;
      },
    ),
    'file_list': _tool(
      'List this app’s text files.',
      [],
      (_) => store.list('note'),
    ),
    'file_read': _tool('Read this app’s text file by ID.', [
      'id',
    ], (a) => store.note(rigName(a['id']))),
    'file_write': _tool(
      'Save text in this app, with a short alphanumeric file ID.',
      ['id', 'text'],
      (a) async {
        await store.writeNote(rigName(a['id']), a['text']);
        return {'saved': a['id']};
      },
    ),
  };
}
