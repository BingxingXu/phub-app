import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';

const _mb = 1024 * 1024;
const companionDigest =
    'ba732d4abf654b7341f1a2c4580750ae1dddfb48fdf73d40c68c4642da183f12';

void _check(bool ok) {
  if (!ok) throw const FormatException('Invalid avatar package');
}

String _safe(String name) {
  final path = name.startsWith('./') ? name.substring(2) : name;
  _check(path.length <= 512 && !path.contains(RegExp(r'[\\:\x00-\x1f]')));
  for (final part in path.split('/')) {
    _check(part.trim().isNotEmpty && part != '.' && part != '..');
  }
  return path;
}

final class _Output implements Sink<List<int>> {
  _Output(int size) : bytes = Uint8List(size);
  final Uint8List bytes;
  int written = 0;
  @override
  void add(List<int> data) {
    _check(data.length <= bytes.length - written);
    bytes.setRange(written, written + data.length, data);
    written += data.length;
  }

  @override
  void close() => _check(written == bytes.length);
}

// Only in-memory entries referenced by a single model3 manifest are decoded.
// No names in an imported ZIP are used as filesystem paths.
class _Archive {
  _Archive(this.bytes) : data = ByteData.sublistView(bytes) {
    _check(bytes.length >= 22 && bytes.length <= 64 * _mb);
    var end = bytes.length - 22;
    while (end >= 0 &&
        end >= bytes.length - 65557 &&
        (long(end) != 0x06054b50 ||
            end + 22 + short(end + 20) != bytes.length)) {
      end--;
    }
    _check(end >= 0 && long(end) == 0x06054b50 && long(end + 4) == 0);
    final count = short(end + 10);
    _check(count >= 1 && count <= 256 && short(end + 8) == count);
    directory = long(end + 16);
    _check(directory + long(end + 12) == end);
    var at = directory;
    for (var i = 0; i < count; i++) {
      _check(at + 46 <= end && long(at) == 0x02014b50 && short(at + 34) == 0);
      _check(
        short(at + 8) & 1 == 0 && (short(at + 10) == 0 || short(at + 10) == 8),
      );
      final start = at + 46;
      final stop = start + short(at + 28);
      _check(stop <= end);
      final name = utf8.decode(bytes.sublist(start, stop));
      if (name.endsWith('/')) {
        _safe(name.substring(0, name.length - 1));
      }
      if (!name.endsWith('/') && !name.startsWith('__MACOSX/')) {
        final key = _safe(name);
        _check(!files.containsKey(key));
        files[key] = at;
      }
      at = stop + short(at + 30) + short(at + 32);
    }
    _check(at == end);
  }
  final Uint8List bytes;
  final ByteData data;
  final files = <String, int>{};
  late final int directory;
  int total = 0;
  int short(int at) => data.getUint16(at, Endian.little);
  int long(int at) => data.getUint32(at, Endian.little);

  static final _table = List<int>.generate(256, (value) {
    for (var i = 0; i < 8; i++) {
      value = (value >>> 1) ^ (value.isOdd ? 0xedb88320 : 0);
    }
    return value;
  });

  Uint8List read(String key, int limit) {
    final at = files.remove(key);
    if (at == null) throw const FormatException('Missing avatar entry');
    final local = long(at + 42);
    final length = long(at + 24);
    final method = short(at + 10);
    total += length;
    _check(length > 0 && length <= limit * _mb && total <= 96 * _mb);
    _check(
      local + 30 <= directory &&
          long(local) == 0x04034b50 &&
          short(local + 8) == method &&
          short(local + 6) == short(at + 8) &&
          short(at + 8) & 1 == 0,
    );
    final stop = local + 30 + short(local + 26);
    _check(stop <= directory);
    _check(_safe(utf8.decode(bytes.sublist(local + 30, stop))) == key);
    final start = stop + short(local + 28);
    final end = start + long(at + 20);
    _check(start < end && end <= directory);
    final output = _Output(length);
    if (method == 0) {
      output.add(Uint8List.sublistView(bytes, start, end));
      output.close();
    } else {
      _check(method == 8);
      final sink = ZLibDecoder(raw: true).startChunkedConversion(output);
      for (var pos = start; pos < end; pos += 4096) {
        sink.add(
          Uint8List.sublistView(bytes, pos, (pos + 4096).clamp(pos, end)),
        );
      }
      sink.close();
    }
    var crc = 0xffffffff;
    for (final byte in output.bytes) {
      crc = _table[(crc ^ byte) & 255] ^ (crc >>> 8);
    }
    _check(output.written == length && crc ^ 0xffffffff == long(at + 16));
    return output.bytes;
  }
}

class AvatarPackage {
  AvatarPackage._(
    this.moc,
    this.textures,
    this.physics,
    this.motions,
    this.expressions,
  );
  final Uint8List moc;
  final List<Uint8List> textures;
  final Uint8List? physics;
  final List<Uint8List> motions, expressions;

  static AvatarPackage decode(Uint8List bytes, {String? expected}) {
    try {
      return _decode(bytes, expected);
    } on FormatException {
      rethrow;
    } on RangeError {
      throw const FormatException('Truncated avatar package');
    } on TypeError {
      throw const FormatException('Invalid model manifest');
    } on IOException {
      throw const FormatException('Invalid compressed entry');
    }
  }

  static AvatarPackage _decode(Uint8List bytes, String? expected) {
    _check(bytes.length <= 64 * _mb);
    if (expected != null) _check(sha256.convert(bytes).toString() == expected);
    final zip = _Archive(bytes);
    final manifests = zip.files.keys.where((f) => f.endsWith('.model3.json'));
    _check(manifests.length == 1);
    final main = manifests.single;
    final root = main.substring(0, main.lastIndexOf('/') + 1);
    Map readJson(Uint8List raw) => jsonDecode(utf8.decode(raw)) as Map;
    final ref = readJson(zip.read(main, 1))['FileReferences'] as Map;
    Uint8List file(String raw, String suffix, int limit) {
      final name = _safe(raw);
      _check(name.toLowerCase().endsWith(suffix));
      return zip.read(root + name, limit);
    }

    final moc = file(ref['Moc'], '.moc3', 32);
    _check(ascii.decode(moc.sublist(0, 4)) == 'MOC3');
    final pages = ref['Textures'] as List;
    _check(pages.isNotEmpty && pages.length <= 4);
    final textures = <Uint8List>[];
    var pixels = 0;
    for (final path in pages) {
      final png = file(path, '.png', 32);
      final header = ByteData.sublistView(png);
      _check(
        header.getUint32(0) == 0x89504e47 &&
            header.getUint32(4) == 0x0d0a1a0a &&
            header.getUint32(8) == 13 &&
            header.getUint32(12) == 0x49484452,
      );
      final width = header.getUint32(16), height = header.getUint32(20);
      _check(width >= 1 && width <= 8192 && height >= 1 && height <= 8192);
      pixels += width * height;
      _check(pixels <= 64 * _mb);
      textures.add(png);
    }
    Uint8List? physics;
    if ((ref['Physics'] as String?)?.trim().isNotEmpty == true) {
      physics = file(ref['Physics'], '.physics3.json', 2);
      readJson(physics);
    }
    final names = ref['Expressions'] == null
        ? (zip.files.keys
              .where(
                (key) => key.startsWith(root) && key.endsWith('.exp3.json'),
              )
              .map((key) => key.substring(root.length))
              .toList()
            ..sort())
        : [for (final e in ref['Expressions'] as List) e['File'] as String];
    _check(names.length <= 64);
    final expressions = <Uint8List>[];
    for (final name in names) {
      final raw = file(name, '.exp3.json', 1);
      _check(readJson(raw)['Parameters'] is List);
      expressions.add(raw);
    }
    final groups = (ref['Motions'] as Map? ?? {}).cast<String, List>();
    final motions = <Uint8List>[];
    final paths = <String>{};
    var count = 0;
    for (final group in groups.keys.toList()..sort()) {
      for (final item in groups[group]!) {
        _check(++count <= 60);
        final path = _safe(item['File']);
        if (!paths.add(path)) continue;
        final raw = file(path, '.motion3.json', 4);
        _check((readJson(raw)['Curves'] as List).isNotEmpty);
        motions.add(raw);
      }
    }
    return AvatarPackage._(moc, textures, physics, motions, expressions);
  }
}
