part of 'runner.dart';

enum PreviewIcon { radio, video, maze, play, pets, orbit, star }

enum PreviewMode { standard, external, replay, media }

/// Presentation and smoke-test metadata only. Native launchers independently
/// enforce package identities, file digests and capability grants.
class MiniApp {
  MiniApp._(
    this.id,
    this.title,
    this.description,
    this.method,
    this.kind,
    this.icon,
    this.mode,
    this.storageProbe,
    this.art,
  );
  final String id, title, description, method;
  final RunnerKind kind;
  final PreviewIcon icon;
  final PreviewMode mode;
  final bool storageProbe;
  final Uint8List? art;
  bool get replay => mode == PreviewMode.replay;
  bool get media => mode == PreviewMode.media;

  static List<MiniApp> _values = const [];
  static List<MiniApp> get values => _values;

  static Future<void> load(Directory resources) async {
    _values = const [];
    try {
      final file = File('${resources.path}/preview-catalog.json');
      if (await FileSystemEntity.type(file.path, followLinks: false) !=
              FileSystemEntityType.file ||
          await file.length() > 256 * 1024) {
        return;
      }
      final rows = jsonDecode(await file.readAsString());
      if (rows is! List || rows.length > 256) return;
      final entries = <String, MiniApp>{};
      var remainingArt = 8 * 1024 * 1024;
      Future<Uint8List?> artwork(String id, Object? digest) async {
        if (digest is! String || digest.length != 64) return null;
        final file = File('${resources.path}/$id.png');
        try {
          if (await FileSystemEntity.type(file.path, followLinks: false) !=
              FileSystemEntityType.file) {
            return null;
          }
          final size = await file.length();
          if (size == 0 || size > 2 * 1024 * 1024 || size > remainingArt) {
            return null;
          }
          final bytes = await file.readAsBytes();
          if (bytes.length != size ||
              sha256.convert(bytes).toString() != digest) {
            return null;
          }
          remainingArt -= size;
          return bytes;
        } on FileSystemException {
          return null;
        }
      }

      for (final row in rows) {
        if (row is! Map) return;
        final id = row['id'];
        if (id is! String ||
            !RegExp(r'^[a-z0-9][a-z0-9-]{0,63}$').hasMatch(id) ||
            entries.containsKey(id)) {
          return;
        }
        if ([
          'title',
          'description',
          'method',
          'kind',
          'icon',
          'mode',
        ].any((key) => row[key] is! String)) {
          return;
        }
        final icon =
            PreviewIcon.values.asNameMap()[row['icon']] ?? PreviewIcon.play;
        entries[id] = MiniApp._(
          id,
          row['title'],
          row['description'],
          row['method'],
          RunnerKind.values.byName(row['kind']),
          icon,
          PreviewMode.values.byName(row['mode']),
          row['storageProbe'] == true,
          await artwork(id, row['artSha256']),
        );
      }
      _values = List.unmodifiable(entries.values);
    } on FileSystemException {
      return;
    } on FormatException {
      return;
    } on ArgumentError {
      return;
    }
  }
}
