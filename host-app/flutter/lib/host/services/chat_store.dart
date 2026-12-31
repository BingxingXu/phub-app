import 'dart:convert';
import 'dart:math';
import 'dart:typed_data';

import 'package:flutter/services.dart' show PlatformException;
import 'package:path_provider/path_provider.dart';

import 'chat_ffi.dart';
import 'chat_state.dart';
import 'role_chat.dart';

String createThread() {
  final random = Random.secure();
  return 'rig:${base64Url.encode(List.generate(24, (_) => random.nextInt(256)))}';
}

List<ChatStep> storedSteps(String? raw) => raw == null
    ? const []
    : [
        for (final s in jsonDecode(raw) as List)
          ChatStep(
            s['name'],
            StepPhase.values.byName(s['phase']),
            tool: s['tool'],
            result: s['result'],
          ),
      ];

class ChatStore {
  ChatStore(this.owner, this.directory);
  final String owner, directory;
  Future<dynamic> _call(
    String op,
    ChatKey? key, [
    Map<String, Object?> fields = const {},
  ]) async {
    final path = directory.isNotEmpty
        ? directory
        : (await getApplicationSupportDirectory()).path;
    final result = await chatData({
      'directory': path,
      'owner': owner,
      'op': op,
      if (key != null) ...{'role': key.role, 'thread': key.thread ?? ''},
      ...fields,
    });
    if (result is Map && result['conflict'] == true) {
      throw PlatformException(code: 'cancelled');
    }
    return result;
  }

  Future<Map> read(ChatKey key, int limit) async =>
      await _call('read', key, {'limit': limit});
  Future<Uint8List> media(ChatKey key, String token, String kind) async =>
      base64Decode(
        await _call(kind, key, {'id': int.parse(token.substring(4))}),
      );

  Future<String> append(
    ChatKey key,
    int revision,
    String question,
    String answer,
    List<ChatStep> steps, {
    Uint8List? jpeg,
    Uint8List? wav,
    int durationMs = 0,
  }) async {
    final result = await _call('append', key, {
      'id': revision,
      'question': question,
      'answer': answer,
      'updatedAt': DateTime.now().millisecondsSinceEpoch,
      if (jpeg != null) 'media': base64Encode(jpeg),
      if (wav != null) 'wav': base64Encode(wav),
      'durationMs': durationMs,
      'steps': [
        for (final step in steps)
          {
            'name': step.name,
            'phase': step.phase.name,
            'tool': step.tool,
            'result': ?step.result,
          },
      ],
    });
    return 'rig:${result['id']}';
  }

  Future<void> clear(ChatKey key, {int? revision}) async {
    final id = revision ?? (await read(key, 1))['id'];
    if (id != 0) await _call('clear', key, {'id': id});
  }

  Future<void> move(ChatKey key, ChatKey target, int revision) async {
    await _call('move', key, {
      'id': revision,
      'destination': target.role,
      'handle': target.thread ?? '',
    });
  }

  Future<List<Map>> list(
    Map<String, String> names, {
    bool archive = false,
  }) async {
    final rows = (await _call('list', null) as List).cast<Map>();
    return [
      for (final row in rows)
        if (archive || names.containsKey(row['role']))
          {
            ...row,
            if (row['thread'] == '') 'thread': null,
            if (archive) 'name': names[row['role']] ?? row['role'],
          },
    ];
  }
}
