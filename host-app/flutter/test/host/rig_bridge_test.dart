@DefaultAsset('package:phub_desktop/host/services/rig_image.dart')
library;

import 'dart:convert';
import 'dart:ffi';
import 'dart:io';

import 'package:ffi/ffi.dart';
import 'package:flutter_test/flutter_test.dart';

@Native<Pointer<Utf8> Function(Pointer<Utf8>, Size)>(symbol: 'phub_task_call')
external Pointer<Utf8> _call(Pointer<Utf8> input, int length);
@Native<Void Function(Pointer<Utf8>)>(symbol: 'phub_task_free')
external void _free(Pointer<Utf8> output);

void main() {
  late Directory root;
  final pages = <String, Map<String, String>>{};
  Map invoke(Map envelope) => using((arena) {
    final input = jsonEncode(envelope).toNativeUtf8(allocator: arena);
    final out = _call(input, input.length);
    if (out == nullptr) throw StateError('No task response');
    try {
      return jsonDecode(out.toDartString()) as Map;
    } finally {
      _free(out);
    }
  });

  Map request(
    Map raw, {
    String page = 'a',
    String app = 'game',
    String owner = 'one',
  }) {
    final scope = {
      'root': root.path,
      'instance': page,
      'owner': owner,
      'app': app,
    };
    pages.putIfAbsent(page, () => scope);
    return invoke({...scope, 'cmd': 'request', 'raw': jsonEncode(raw)});
  }

  setUp(() {
    root = Directory.systemTemp.createTempSync('rig-');
    expect(
      request({
        'op': 'install',
        'app': 'other',
        'owner': 'two',
        'id': 'demo',
        'files': {'SKILL.md': '---\nname: demo\n---\n回答用户。'},
      })['ok'],
      isTrue,
    );
  });
  tearDown(() {
    for (final scope in pages.values) {
      invoke({...scope, 'cmd': 'close'});
    }
    pages.clear();
    root.deleteSync(recursive: true);
  });
  test('only the trusted page identity selects Skill files', () {
    const list = {'op': 'list'};
    expect(request(list, app: 'other')['error'], 'denied');
    expect(request(list, owner: 'two')['error'], 'denied');
    expect(request(list, page: 'b', app: 'other')['skills'], isEmpty);
    expect(request(list, page: 'c', owner: 'two')['skills'], isEmpty);
    expect(request(list, page: 'd')['skills'], ['demo']);
  });

  test('invalid and oversized requests fail before dispatch', () {
    expect(request({'op': 'write', 'text': 'x' * 66000})['ok'], isFalse);
    expect(request({'op': 'pump'})['ok'], isFalse);
  });

  test('another launch cannot poll or cancel a running task', () {
    final id = request({
      'op': 'run',
      'skill': 'demo',
      'prompt': 'go',
      'mcp': true,
      'tools': ['measure'],
    })['task'];
    expect(id, isA<String>());
    final cancel = {'op': 'cancel', 'task': id};
    final poll = {'op': 'poll', 'task': id};
    expect(request(poll, page: 'b')['error'], 'missing_task');
    expect(request(cancel, page: 'b')['error'], 'missing_task');
    expect(request(cancel)['ok'], isTrue);
    expect(
      request(poll)['events'],
      contains(containsPair('code', 'cancelled')),
    );
  });
}
