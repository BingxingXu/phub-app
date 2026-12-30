import 'dart:convert';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';

import 'rig_skill.dart';

final _name = RegExp(r'^[a-zA-Z0-9_-]{1,64}$');
final _ref = RegExp(r'^references/(?:[\w-]{1,64}/)*[\w-]{1,64}\.md$');

String rigName(Object? value) {
  if (value is! String || !_name.hasMatch(value)) {
    throw const RigFailure('invalid_name');
  }
  return value;
}

String rigText(Object? value, int bytes) {
  if (value is! String ||
      value.trim().isEmpty ||
      value.contains('\x00') ||
      utf8.encode(value).length > bytes) {
    throw const RigFailure('invalid_text');
  }
  return value;
}

String _hash(String s) => sha256.convert(utf8.encode(s)).toString();
String rigToken() =>
    base64UrlEncode(List.generate(18, (_) => _rng.nextInt(256)));
final _rng = Random.secure();

/// Trusted platform code supplies owner and app. Neither the model nor RPC
/// payloads select a filesystem root. JSON is a single atomic skill snapshot.
class RigStore {
  RigStore(Directory root, String owner, String app)
    : directory = Directory(
        '${root.path}/rig-v1/${_hash(jsonEncode([owner, app]))}',
      ) {
    if (owner.isEmpty || app.isEmpty) throw const RigFailure('invalid_scope');
  }
  final Directory directory;
  File _slot(String kind, String id) =>
      File('${directory.path}/$kind-${_hash(rigName(id))}');
  static const maxSkill = 2 << 20, maxImage = 12 << 20;
  String _path(String path) {
    if (path != 'SKILL.md' && (path.length > 256 || !_ref.hasMatch(path))) {
      throw const RigFailure('invalid_path');
    }
    return path;
  }

  String _validate(String id, String path, Object? value) {
    final text = rigText(value, 65536);
    if (_path(path) == 'SKILL.md') {
      final doc = text.replaceAll('\r\n', '\n');
      final end = doc.indexOf('\n---\n', 4);
      if (!doc.startsWith('---\n') ||
          end < 4 ||
          doc.substring(end + 5).trim().isEmpty) {
        throw const RigFailure('invalid_skill');
      }
      final names = doc
          .substring(4, end)
          .split('\n')
          .where((s) => s.startsWith('name:'));
      if (names.length != 1 || names.first.substring(5).trim() != id) {
        throw const RigFailure('invalid_skill');
      }
    }
    return text;
  }

  Future<void> _put(File target, List<int> data, int limit) async {
    if (data.length > limit) throw const RigFailure('too_large');
    await directory.create(recursive: true);
    var used = 0, count = 0;
    await for (final existing in directory.list(followLinks: false)) {
      if (existing is File && existing.path != target.path) {
        used += await existing.length();
        count++;
      }
    }
    if (used + data.length > 64 << 20 || count >= 256) {
      throw const RigFailure('quota');
    }
    final temp = File('${target.path}.${rigToken()}.tmp');
    try {
      await temp.writeAsBytes(data, flush: true);
      await temp.rename(target.path);
    } finally {
      if (await temp.exists()) await temp.delete();
    }
  }

  Future<Uint8List?> _get(File file, int limit) async {
    if (await FileSystemEntity.type(file.path, followLinks: false) !=
        FileSystemEntityType.file) {
      return null;
    }
    if (await file.length() > limit) throw const RigFailure('too_large');
    return file.readAsBytes();
  }

  Future<RigSkill?> load(String id) async {
    final bytes = await _get(_slot('skill', id), maxSkill);
    if (bytes == null) return null;
    final data = jsonDecode(utf8.decode(bytes));
    if (data['id'] != id) throw const RigFailure('invalid_skill');
    return RigSkill(id, Map<String, String>.from(data['files']));
  }

  Future<void> install(String id, Map<String, dynamic> files) async {
    rigName(id);
    if (!files.containsKey('SKILL.md') || files.length > 128) {
      throw const RigFailure('invalid_skill');
    }
    for (final file in files.entries) {
      _validate(id, file.key, file.value);
    }
    await _put(
      _slot('skill', id),
      utf8.encode(jsonEncode({'id': id, 'files': files})),
      maxSkill,
    );
  }

  Future<void> write(String id, String path, String text) async {
    final old = await load(id);
    await install(id, {...?old?.files, _path(path): text});
  }

  Future<String?> read(String id, String path) async =>
      (await load(id))?.read(id, _path(path));
  Future<List<String>> list([String kind = 'skill']) async {
    final ids = <String>[];
    if (await directory.exists()) {
      await for (final file in directory.list(followLinks: false)) {
        if (file is! File ||
            !file.uri.pathSegments.last.startsWith('$kind-') ||
            file.path.endsWith('.tmp')) {
          continue;
        }
        final row = jsonDecode(await file.readAsString());
        if (_slot(kind, row['id']).path == file.path) ids.add(row['id']);
      }
    }
    return ids..sort();
  }

  Future<bool> remove(String id, {String kind = 'skill'}) async {
    final file = _slot(kind, id);
    if (!await file.exists()) return false;
    await file.delete();
    return true;
  }

  Future<void> writeNote(String id, String text) => _put(
    _slot('note', id),
    utf8.encode(jsonEncode({'id': id, 'text': rigText(text, 32768)})),
    65536,
  );
  Future<String?> note(String id) async {
    final bytes = await _get(_slot('note', id), 65536);
    return bytes == null ? null : jsonDecode(utf8.decode(bytes))['text'];
  }

  Future<void> image(String id, Uint8List bytes) async {
    if (bytes.length < 16 ||
        !(bytes[0] == 137 &&
                bytes[1] == 80 &&
                bytes[2] == 78 &&
                bytes[3] == 71 ||
            bytes[0] == 255 && bytes[1] == 216 && bytes[2] == 255 ||
            ascii.decode(bytes.sublist(8, 12), allowInvalid: true) == 'WEBP')) {
      throw const RigFailure('invalid_image');
    }
    await _put(_slot('image', id), bytes, maxImage);
  }

  Future<Uint8List?> recentPicture() async {
    if (!await directory.exists()) return null;
    File? selected;
    DateTime? modified;
    await for (final file in directory.list(followLinks: false)) {
      if (file is! File ||
          !RegExp(r'^image-[a-f0-9]{64}$')
              .hasMatch(file.uri.pathSegments.last)) {
        continue;
      }
      final time = await file.lastModified();
      if (modified == null || time.isAfter(modified)) {
        selected = file;
        modified = time;
      }
    }
    return selected == null ? null : _get(selected, maxImage);
  }

  Future<Uint8List> picture(String id) async =>
      (await _get(_slot('image', id), maxImage)) ??
      (throw const RigFailure('missing_image'));
}
