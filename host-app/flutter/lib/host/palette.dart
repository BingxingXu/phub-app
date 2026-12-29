import 'dart:io';

import 'package:material_ui/material_ui.dart';
import 'package:path_provider/path_provider.dart';

enum HostPalette {
  purple('鸢尾紫', 0xff7929a8, 0xffd9a7ff),
  blue('海湾蓝', 0xff175abb, 0xff92c8ff),
  teal('冰川青', 0xff006976, 0xff65dce7),
  green('松林绿', 0xff14673e, 0xff84e4ae),
  orange('琥珀橙', 0xffa34606, 0xffffb87d),
  rose('玫瑰红', 0xffae2356, 0xffffa5bf),
  system('跟随系统', null, null);

  const HostPalette(this.label, this.light, this.dark);
  final String label;
  final int? light, dark;

  // The Android runtime engine doesn't register plugins. Its private cache
  // and the application support directory are siblings under the app's data dir.
  static Future<File> _file() async {
    if (Platform.isAndroid) {
      final cache = Directory.systemTemp;
      if (cache.path.endsWith('/cache') || cache.path.endsWith('/code_cache')) {
        return File('${cache.parent.path}/files/host-palette');
      }
    }
    final root = await getApplicationSupportDirectory();
    return File('${root.path}/host-palette');
  }

  static Future<HostPalette> read() async {
    final file = await _file();
    if (!file.existsSync()) return purple;
    return values.asNameMap()[file.readAsStringSync()] ?? purple;
  }

  Future<void> save() async {
    final file = await _file();
    file.parent.createSync(recursive: true);
    final temp = File('${file.path}.tmp');
    temp.writeAsStringSync(name);
    temp.renameSync(file.path);
  }
}

class PaletteScope extends InheritedWidget {
  const PaletteScope({
    super.key,
    required this.current,
    required this.hasSystemColor,
    required this.select,
    required super.child,
  });

  final HostPalette current;
  final bool hasSystemColor;
  final Future<void> Function(HostPalette) select;

  static PaletteScope? maybeOf(BuildContext context) =>
      context.dependOnInheritedWidgetOfExactType<PaletteScope>();

  @override
  bool updateShouldNotify(PaletteScope oldWidget) =>
      current != oldWidget.current ||
      hasSystemColor != oldWidget.hasSystemColor;
}
