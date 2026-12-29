import 'dart:convert';
import 'dart:io';
import 'dart:isolate';
import 'dart:typed_data';

import 'package:archive/archive.dart';
import 'package:crypto/crypto.dart';
import 'package:file_selector_platform_interface/file_selector_platform_interface.dart';
import 'package:flutter/services.dart';
import 'package:path_provider/path_provider.dart';

import 'channel.dart';
import 'speech_api.dart' show audioExtensions;

const _main = 'main.lynx.bundle';
const _maxBytes = 128 << 20;
final _digest = RegExp(r'^[a-f0-9]{64}$');

void _check(bool valid) {
  if (!valid) throw const FormatException('Invalid local application');
}

/// Imported entries never share handles or registration with the market.
class LocalEntry extends HostEntry {
  LocalEntry(this.owner, this.digest, String title, int bytes)
    : super.decode({
        'entryId': 'local-$digest',
        'downloadId': 'local-$digest',
        'runtime': 'lynx',
        'iconKey': 'app',
        'title': title,
        'description': '本地应用',
        'available': true,
        'bytes': bytes,
      });
  final String owner, digest;
}

class LocalApps {
  LocalApps(this.owner, this.root);
  final String owner;
  final Directory root;

  static String storageOwner(String storageKey) => storageKey.isEmpty
      ? ''
      : sha256.convert(utf8.encode(storageKey)).toString();

  static Future<LocalApps> forOwner(String owner) async {
    _check(_digest.hasMatch(owner));
    final base = await getApplicationSupportDirectory();
    return LocalApps(
      owner,
      Directory(
        '${base.path}${Platform.pathSeparator}phub-local-v1${Platform.pathSeparator}$owner',
      ),
    );
  }

  static Future<String> selectAudio() async {
    final file = await FileSelectorPlatform.instance.openFile(
      acceptedTypeGroups: const [
        XTypeGroup(
          label: 'Audio',
          extensions: audioExtensions,
          uniformTypeIdentifiers: ['public.audio', 'public.mpeg-4'],
        ),
      ],
    );
    return file?.path ?? '';
  }

  static Future<String> select({bool json = false}) async {
    final file = await FileSelectorPlatform.instance.openFile(
      acceptedTypeGroups: json
          ? const [
              XTypeGroup(
                label: 'JSON',
                extensions: ['json'],
                uniformTypeIdentifiers: ['public.json'],
              ),
            ]
          : const [
              XTypeGroup(
                label: 'Lynx',
                extensions: ['zip', 'bundle'],
                uniformTypeIdentifiers: ['public.data'],
              ),
            ],
    );
    return file?.path ?? '';
  }

  static Future<void> discardPickerCopy(String path) async {
    final file = File(path);
    final cache = await getTemporaryDirectory();
    final dir = file.parent;
    if (dir.parent.path != cache.path ||
        !RegExp(
          r'^phub-import-[0-9a-f-]{36}$',
        ).hasMatch(dir.uri.pathSegments.where((s) => s.isNotEmpty).last)) {
      return;
    }
    if (await file.exists()) await file.delete();
    if (await dir.exists() && await dir.list().isEmpty) await dir.delete();
  }

  Directory _folder(String digest) {
    _check(_digest.hasMatch(digest));
    return Directory('${root.path}${Platform.pathSeparator}$digest');
  }

  Future<List<LocalEntry>> list() async {
    if (!await root.exists()) return [];
    final entries = <LocalEntry>[];
    await for (final file in root.list(followLinks: false)) {
      if (file is! File || !file.path.endsWith('.json')) continue;
      final hash = file.uri.pathSegments.last.split('.').first;
      if (!_digest.hasMatch(hash) ||
          file.path != '${_folder(hash).path}.json') {
        continue;
      }
      try {
        if (await file.length() > 2048 ||
            !await File('${_folder(hash).path}/$_main').exists()) {
          continue;
        }
        final row = jsonDecode(await file.readAsString());
        if (row is Map && row['title'] is String && row['bytes'] is int) {
          entries.add(LocalEntry(owner, hash, row['title'], row['bytes']));
        }
      } on FileSystemException {
        continue;
      } on FormatException {
        continue;
      }
    }
    entries.sort((a, b) => a.title.compareTo(b.title));
    return entries;
  }

  Future<LocalEntry> install(File source, bool Function() current) async {
    await root.create(recursive: true);
    final stage = await root.createTemp('.import-');
    var keepBackup = false;
    try {
      final info = await Isolate.run(() => _unpack(source, stage));
      if (!current()) throw PlatformException(code: 'account_changed');
      final target = _folder(info.hash);
      final record = File('${target.path}.json');
      final previous = Directory('${stage.path}/previous');
      final next = File('${stage.path}/metadata');
      next.writeAsStringSync(
        jsonEncode({'title': info.name, 'bytes': info.size}),
        flush: true,
      );
      // Publish only complete packages. Keep the previous copy until the new
      // assets and the independent download record have both been installed.
      if (target.existsSync()) target.renameSync(previous.path);
      var published = false;
      try {
        Directory('${stage.path}/files').renameSync(target.path);
        published = true;
        next.renameSync(record.path);
      } catch (_) {
        keepBackup = previous.existsSync();
        if (published) target.renameSync('${stage.path}/files');
        if (keepBackup) previous.renameSync(target.path);
        keepBackup = false;
        rethrow;
      }
      return LocalEntry(owner, info.hash, info.name, info.size);
    } finally {
      if (!keepBackup) await stage.delete(recursive: true);
    }
  }

  Future<Map<String, Object>> launch(LocalEntry entry) async {
    _check(entry.owner == owner);
    final dir = _folder(entry.digest);
    final file = File('${dir.path}/$_main');
    final args = <String, Object>{
      'id': entry.id,
      'title': entry.title,
      'path': dir.path,
    };
    // Android reads and verifies its private files in the native loader.
    if (!Platform.isAndroid) {
      _check(await file.length() <= _maxBytes);
      final bytes = await file.readAsBytes();
      _check(sha256.convert(bytes).toString() == entry.digest);
      args['bundle'] = bytes;
    }
    return args;
  }

  Future<void> remove(LocalEntry entry) async {
    _check(entry.owner == owner);
    final dir = _folder(entry.digest);
    if (await dir.exists()) await dir.delete(recursive: true);
    await File('${dir.path}.json').delete();
  }
}

({String name, String hash, int size}) _unpack(File source, Directory stage) {
  final filename = source.uri.pathSegments.last;
  _check(source.lengthSync() <= _maxBytes);
  final input = source.readAsBytesSync();
  _check(input.isNotEmpty && input.length <= _maxBytes);
  final root = Directory('${stage.path}/files')..createSync();
  var size = 0;
  String? hash;
  String? title;
  void write(String name, Uint8List bytes) {
    size += bytes.length;
    _check(size <= _maxBytes);
    if (name == _main) {
      // The first little-endian word in a compiled Lynx template is its size.
      _check(
        bytes.length >= 12 &&
            ByteData.sublistView(bytes).getUint32(0, Endian.little) ==
                bytes.length,
      );
      hash = sha256.convert(bytes).toString();
    } else if (name == 'app.json' && bytes.length <= 256 * 1024) {
      try {
        final config = jsonDecode(utf8.decode(bytes));
        if (config is Map && config['name'] is String) title = config['name'];
      } on FormatException {
        // Display metadata is optional.
      }
    }
    final dest = File('${root.path}/$name');
    dest.parent.createSync(recursive: true);
    dest.createSync(exclusive: true);
    dest.writeAsBytesSync(bytes);
  }

  if (filename.toLowerCase().endsWith('.bundle')) {
    write(_main, input);
  } else {
    _check(filename.toLowerCase().endsWith('.zip'));
    final headers = <ZipFileHeader>[];
    final seen = <String>{};
    var total = 0;
    for (final h in ZipDirectory().headers(
      InputMemoryStream(input),
      verify: true,
    )) {
      final type = (h.externalFileAttributes >> 16) & 0xf000;
      _check(
        headers.length < 4096 &&
            (type == 0 || type == 0x4000 || type == 0x8000),
      );
      _check(h.compressionMethod == 0 || h.compressionMethod == 8);
      _check(h.generalPurposeBitFlag & 1 == 0);
      final name = h.filename;
      final parts = name.split('/');
      if (parts.last.isEmpty) parts.removeLast();
      _check(parts.isNotEmpty && parts.length <= 64 && name.length <= 1024);
      for (final part in parts) {
        _check(
          part.isNotEmpty &&
              !part.endsWith('.') &&
              !part.endsWith(' ') &&
              !RegExp(r'[\\:\x00-\x1f<>"|?*]').hasMatch(part) &&
              !RegExp(
                r'^(con|prn|aux|nul|com[0-9]|lpt[0-9])(\.|$)',
                caseSensitive: false,
              ).hasMatch(part),
        );
      }
      _check(seen.add(parts.join('/').toLowerCase()));
      final file = h.file!;
      _check(
        file.uncompressedSize >= 0 &&
            file.uncompressedSize == h.uncompressedSize,
      );
      total += file.uncompressedSize;
      _check(total <= _maxBytes);
      headers.add(h);
    }
    final main = headers.singleWhere(
      (h) =>
          h.filename == _main ||
          (h.filename.split('/').length == 2 && h.filename.endsWith('/$_main')),
    );
    final prefix = main.filename.substring(
      0,
      main.filename.length - _main.length,
    );
    for (final h in headers) {
      final name = h.filename;
      if (name.endsWith('/') ||
          name.startsWith('__MACOSX/') ||
          name.split('/').last == '.DS_Store') {
        continue;
      }
      _check(name.startsWith(prefix));
      final file = h.file!
        ..verify = true
        ..throwOnError = true;
      final bytes = file.getStream().toUint8List();
      _check(bytes.length == h.uncompressedSize);
      write(name.substring(prefix.length), bytes);
    }
  }
  _check(hash != null);
  var label = (title ?? '').trim();
  if (label.isEmpty || label.length > 120) {
    label = filename.substring(0, filename.lastIndexOf('.')).trim();
  }
  if (label.isEmpty || label.length > 120 || label == 'main.lynx') {
    label = 'Lynx · ${hash!.substring(0, 8)}';
  }
  return (name: label, hash: hash!, size: size);
}
