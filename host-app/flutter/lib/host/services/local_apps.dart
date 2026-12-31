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
  LocalEntry(
    this.owner,
    this.digest,
    String title,
    int bytes, {
    this.release,
    this.build,
    this.project,
  }) : super.decode({
         'entryId': project == null ? 'local-$digest' : 'market-$project',
         'downloadId': project == null ? 'local-$digest' : 'market-$project',
         'runtime': 'lynx',
         'iconKey': 'app',
         'title': title,
         'description': release == null ? '本地应用' : '线上市场',
         'available': true,
         'bytes': bytes,
       });
  final String owner, digest;
  final String? release, project, build;
  bool matches(PublicPackage offer) =>
      project == offer.project &&
      release == offer.release &&
      build == offer.build;
}

Future<Uint8List> _zipRelease(Archive archive) =>
    Isolate.run(() => ZipEncoder().encodeBytes(archive));

class PublicPackage {
  PublicPackage(this.manifest, this.release, this.build);
  final String manifest, release, build;
  String get project => sha256.convert(utf8.encode(manifest)).toString();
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
    return validatePick(file?.path ?? '', audioExtensions, 25 << 20);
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
    return validatePick(
      file?.path ?? '',
      json ? const ['json'] : const ['zip', 'bundle'],
      json ? 262144 : _maxBytes,
    );
  }

  static Future<String> validatePick(
    String path,
    List<String> extensions,
    int limit,
  ) async {
    if (path.isEmpty) return '';
    try {
      final file = File(path);
      final name = file.uri.pathSegments.last;
      _check(
        name.contains('.') &&
            extensions.contains(name.split('.').last.toLowerCase()),
      );
      final bytes = await file.length();
      _check(bytes > 0 && bytes <= limit);
      return path;
    } catch (_) {
      await discardPickerCopy(path);
      rethrow;
    }
  }

  // Android file_selector copies content URIs under cache/<name-based UUID>.
  // On desktop the path is the user's original. Never delete it.
  static Future<void> discardPickerCopy(
    String path, {
    Directory? cacheDirectory,
  }) async {
    if (!Platform.isAndroid && cacheDirectory == null) return;
    final file = File(path);
    final cache = cacheDirectory ?? await getTemporaryDirectory();
    final dir = file.parent;
    if (dir.parent.path != cache.path ||
        await FileSystemEntity.type(dir.path, followLinks: false) !=
            FileSystemEntityType.directory ||
        !RegExp(
          r'^[a-f0-9]{8}-[a-f0-9]{4}-3[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$',
        ).hasMatch(dir.uri.pathSegments.where((s) => s.isNotEmpty).last)) {
      return;
    }
    if (await file.exists()) await file.delete();
    if (await dir.exists() && await dir.list().isEmpty) await dir.delete();
  }

  Directory _folder(String digest, [String? project]) {
    _check(_digest.hasMatch(digest));
    _check(project == null || _digest.hasMatch(project));
    final key = project == null ? digest : 'market-$project';
    return Directory('${root.path}${Platform.pathSeparator}$key');
  }

  Future<List<LocalEntry>> list() async {
    if (!await root.exists()) return [];
    final entries = <LocalEntry>[];
    await for (final file in root.list(followLinks: false)) {
      if (file is! File || !file.path.endsWith('.json')) continue;
      final key = file.uri.pathSegments.last.split('.').first;
      final project = key.startsWith('market-') ? key.substring(7) : null;
      final hash = project ?? key;
      if (!_digest.hasMatch(hash) ||
          file.path != '${_folder(hash, project).path}.json') {
        continue;
      }
      try {
        if (await file.length() > 2048 ||
            !await File('${_folder(hash, project).path}/$_main').exists()) {
          continue;
        }
        final row = jsonDecode(await file.readAsString());
        if (row is Map && row['title'] is String && row['bytes'] is int) {
          final digest = project == null ? hash : row['digest'];
          if (digest is! String || !_digest.hasMatch(digest)) continue;
          if (project != null && row['release'] is! String) continue;
          entries.add(
            LocalEntry(
              owner,
              digest,
              row['title'],
              row['bytes'],
              project: project,
              release: project == null ? null : row['release'],
              build: project == null ? null : row['build'] as String?,
            ),
          );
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

  // The native directory validates the origin and listing IDs. Never accept
  // a URL from a Lynx page, follow redirects, or attach account cookies.
  Future<LocalEntry> download(
    PublicPackage offer,
    String title,
    bool Function() current,
  ) async {
    await root.create(recursive: true);
    final stage = await root.createTemp('.download-');
    final client = HttpClient()
      ..connectionTimeout = const Duration(seconds: 15);
    void active() {
      if (!current()) throw PlatformException(code: 'account_changed');
    }

    Future<Uint8List> read(Uri uri, int limit) async {
      active();
      final request = await client.getUrl(uri);
      request.followRedirects = false;
      final result = await request.close().timeout(const Duration(seconds: 30));
      _check(result.statusCode == 200 && result.contentLength <= limit);
      final data = BytesBuilder(copy: false);
      await for (final block in result.timeout(const Duration(seconds: 30))) {
        active();
        _check(data.length + block.length <= limit);
        data.add(block);
      }
      return data.takeBytes();
    }

    try {
      final uri = Uri.parse(offer.manifest);
      _check(
        uri.scheme == 'https' &&
            uri.host.isNotEmpty &&
            uri.userInfo.isEmpty &&
            !uri.hasQuery &&
            !uri.hasFragment &&
            uri.pathSegments.length >= 5,
      );
      final path = uri.pathSegments;
      final app = path[path.length - 2];
      final version = path[path.length - 4];
      _check(
        path.last == 'manifest' &&
            path[path.length - 3] == 'apps' &&
            path[path.length - 5] == 'distribution' &&
            (version == 'v1' || version == 'v2'),
      );
      final doc = jsonDecode(utf8.decode(await read(uri, 1 << 20))) as Map;
      _check(
        doc['public'] == true &&
            doc['schemaVersion'] == (version == 'v1' ? 1 : 2) &&
            doc['appId'] == app &&
            doc['releaseId'] == offer.release &&
            doc['buildId'] == offer.build &&
            doc['entrypoint'] == _main &&
            (doc['artifactType'] ?? 'miniapp') == 'miniapp' &&
            doc['miniGame'] == null &&
            doc['vfProtocol'] == null &&
            (doc['serviceDependencies'] as List? ?? []).isEmpty,
      );
      final files = doc['files'] as List;
      _check(files.isNotEmpty && files.length <= 256);
      final prefix = uri.replace(
        pathSegments: [
          ...path.take(path.length - 4),
          'v1',
          'apps',
          app,
          'assets',
          offer.release,
          '',
        ],
      );
      final seen = <String>{};
      var total = 0;
      final archive = Archive();
      Map config = {};
      for (final file in files) {
        final name = file['path'] as String;
        final size = file['bytes'] as int;
        final parts = name.split('/');
        _check(
          parts.every(
                (s) =>
                    s.isNotEmpty && s != '.' && s != '..' && !s.contains('\\'),
              ) &&
              seen.add(name.toLowerCase()) &&
              size >= 0 &&
              size <= _maxBytes - total,
        );
        total += size;
        final url = Uri.parse(file['url'] as String);
        _check(
          url.origin == prefix.origin &&
              url.userInfo.isEmpty &&
              !url.hasQuery &&
              !url.hasFragment &&
              url.path.startsWith(prefix.path) &&
              url.pathSegments.skip(prefix.pathSegments.length - 1).join('/') ==
                  name,
        );
        if (name == 'app.json') _check(size <= 262144);
        final bytes = await read(url, size);
        _check(
          bytes.length == size &&
              sha256.convert(bytes).toString() == file['sha256'],
        );
        if (name == 'app.json') {
          config = jsonDecode(utf8.decode(bytes)) as Map;
        } else {
          archive.addFile(ArchiveFile.bytes(name, bytes));
        }
      }
      _check(seen.contains(_main));
      final caps = doc['capabilities'] as Map;
      final ceiling = (caps['networkHosts'] as List? ?? [])
          .cast<String>()
          .toSet();
      final declared =
          (config['networkHosts'] as List?)?.cast<String>() ?? ceiling;
      final permitted = caps['networkUnrestricted'] == true
          ? declared.toSet()
          : ceiling.intersection(declared.toSet());
      // Media and API hosts are independent subsets of the market ceiling.
      // A wildcard in app.json must not widen an exact published origin.
      final media = <String>{};
      for (final domain
          in (config['mediaDomains'] as List?)?.cast<String>() ?? permitted) {
        if (caps['networkUnrestricted'] == true || ceiling.contains(domain)) {
          media.add(domain);
        } else if (domain.startsWith('*.')) {
          media.addAll(
            ceiling.where((host) => host.endsWith(domain.substring(1))),
          );
        }
      }
      final manifest = {
        'storage': caps['storage'] == true && config['storage'] != false,
        'networkHosts': permitted.toList(),
        'mediaDomains': media.toList(),
        'networkGroups': [
          for (final group
              in (config['networkGroups'] as List? ?? []).whereType<Map>())
            if (group['origins'] is List &&
                (group['origins'] as List).every(
                  (origin) =>
                      origin is String &&
                      permitted.contains(Uri.tryParse(origin)?.host),
                ))
              group,
        ],
      };
      archive.addFile(
        ArchiveFile.bytes('app.json', utf8.encode(jsonEncode(manifest))),
      );
      final source = File('${stage.path}/package.zip');
      await source.writeAsBytes(await _zipRelease(archive));
      active();
      return await install(source, current, offer: offer, title: title);
    } finally {
      client.close(force: true);
      await stage.delete(recursive: true);
    }
  }

  Future<LocalEntry> install(
    File source,
    bool Function() current, {
    PublicPackage? offer,
    String? title,
  }) async {
    await root.create(recursive: true);
    final stage = await root.createTemp('.import-');
    var keepBackup = false;
    try {
      final info = await Isolate.run(() => _unpack(source, stage));
      if (!current()) throw PlatformException(code: 'account_changed');
      final target = _folder(info.hash, offer?.project);
      final record = File('${target.path}.json');
      final previous = Directory('${stage.path}/previous');
      final next = File('${stage.path}/metadata');
      final config = File('${stage.path}/files/app.json');
      String? declarationHash;
      if (await config.exists()) {
        _check(await config.length() <= 262144);
        declarationHash = sha256.convert(await config.readAsBytes()).toString();
      }
      if (!current()) throw PlatformException(code: 'account_changed');
      next.writeAsStringSync(
        jsonEncode({
          'title': title ?? info.name,
          'bytes': info.size,
          'digest': info.hash,
          'release': ?offer?.release,
          'build': ?offer?.build,
          'manifest': ?declarationHash,
        }),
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
      return LocalEntry(
        owner,
        info.hash,
        title ?? info.name,
        info.size,
        release: offer?.release,
        build: offer?.build,
        project: offer?.project,
      );
    } finally {
      if (!keepBackup) await stage.delete(recursive: true);
    }
  }

  Future<Map<String, Object>> launch(LocalEntry entry) async {
    _check(entry.owner == owner);
    final dir = _folder(entry.digest, entry.project);
    final file = File('${dir.path}/$_main');
    final args = <String, Object>{
      'id': 'local-${entry.digest}',
      'project': ?entry.project,
      'title': entry.title,
      'path': dir.path,
    };
    // Android reads and verifies its private files in the native loader.
    if (!Platform.isAndroid) {
      _check(await file.length() <= _maxBytes);
      final bytes = await file.readAsBytes();
      _check(sha256.convert(bytes).toString() == entry.digest);
      args['bundle'] = bytes;
      final record = File('${dir.path}.json');
      _check(await record.length() <= 2048);
      final meta = jsonDecode(await record.readAsString());
      if (entry.project != null) {
        _check(
          meta['release'] == entry.release &&
              meta['build'] == entry.build &&
              meta['digest'] == entry.digest,
        );
      }
      final pin = meta['manifest'];
      // Old imports without a pinned declaration remain offline.
      var declaration = '{}';
      if (pin != null) {
        final config = File('${dir.path}/app.json');
        _check(await config.length() <= 262144);
        final raw = await config.readAsBytes();
        _check(sha256.convert(raw).toString() == pin);
        declaration = utf8.decode(raw);
        _check(jsonDecode(declaration) is Map);
      }
      args['manifest'] = declaration;
    }
    return args;
  }

  Future<void> remove(LocalEntry entry) async {
    _check(entry.owner == owner);
    final dir = _folder(entry.digest, entry.project);
    if (entry.project != null) {
      final meta =
          jsonDecode(await File('${dir.path}.json').readAsString()) as Map;
      _check(
        meta['release'] == entry.release &&
            meta['build'] == entry.build &&
            meta['digest'] == entry.digest,
      );
    }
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
        if (config is Map) {
          final label =
              config['name'] ??
              config['title'] ??
              (config['window'] is Map
                  ? config['window']['navigationBarTitleText']
                  : null);
          if (label is String) title = label;
        }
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
