import '../strings.dart';
import 'dart:ffi' as ffi;
import 'dart:io' show Platform;
import 'dart:math' as math;
import 'dart:typed_data';
import 'dart:ui' as ui;
import 'package:ffi/ffi.dart';
import 'package:flutter/foundation.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter/scheduler.dart';

import '../services/avatar_package.dart';
export '../services/avatar_runtime.dart' show avatarAvailable;

typedef _Handle = ffi.Pointer<ffi.Void>;
typedef _Data = ffi.Pointer<ffi.Uint8>;
typedef _Output = ffi.Pointer<ffi.Pointer<ffi.Float>>;
typedef _Int = ffi.Int32;
typedef _Real = ffi.Float;

class _Engine {
  static final _library =
      Platform.isAndroid && const bool.fromEnvironment('overlay.avatar')
      ? ffi.DynamicLibrary.open('libphub_probe.so')
      : Platform.isWindows
      ? ffi.DynamicLibrary.executable()
      : ffi.DynamicLibrary.process();
  static final open = _library
      .lookupFunction<
        _Handle Function(_Data, _Int, _Int),
        _Handle Function(_Data, int, int)
      >('phub_avatar_open');
  static final add = _library
      .lookupFunction<
        _Int Function(_Handle, _Int, _Data, _Int),
        int Function(_Handle, int, _Data, int)
      >('phub_avatar_add');
  static final frame = _library
      .lookupFunction<
        _Int Function(_Handle, _Real, _Real, _Real, _Real, _Int, _Int, _Output),
        int Function(_Handle, double, double, double, double, int, int, _Output)
      >('phub_avatar_frame');
  static final close = _library
      .lookupFunction<ffi.Void Function(_Handle), void Function(_Handle)>(
        'phub_avatar_close',
      );
}

Future<void> validateAvatar(Uint8List zip, String digest) async {
  final model = await _Model.load(zip, digest);
  try {
    model.render(1 / 30, 1, 0, 0, -1, -2);
  } finally {
    model.dispose();
  }
}

T _withBytes<T>(Uint8List raw, T Function(_Data, int) fn) {
  final p = malloc<ffi.Uint8>(raw.length);
  try {
    p.asTypedList(raw.length).setAll(0, raw);
    return fn(p, raw.length);
  } finally {
    malloc.free(p);
  }
}

class _Page {
  _Page(this.image);
  late final ByteData pixels;
  late final int width, height;

  Future<void> prepareHitMap() async {
    // Sample a small alpha map only when a gesture starts. Transparent parts
    // of the canvas must leave the transcript underneath scrollable.
    width = math.min(image.width, 256);
    height = math.min(image.height, 256);
    final recorder = ui.PictureRecorder();
    final canvas = Canvas(recorder);
    canvas.drawImageRect(
      image,
      Rect.fromLTWH(0, 0, image.width.toDouble(), image.height.toDouble()),
      Rect.fromLTWH(0, 0, width.toDouble(), height.toDouble()),
      Paint()..filterQuality = FilterQuality.low,
    );
    final picture = recorder.endRecording();
    try {
      final small = await picture.toImage(width, height);
      try {
        pixels = (await small.toByteData())!;
      } finally {
        small.dispose();
      }
    } finally {
      picture.dispose();
    }
  }

  bool opaque(double u, double v) {
    final x = (u * width).floor().clamp(0, width - 1);
    final y = (v * height).floor().clamp(0, height - 1);
    return pixels.getUint8(4 * (y * width + x) + 3) >= 20;
  }

  final ui.Image image;
  late final shader = ui.ImageShader(
    image,
    ui.TileMode.clamp,
    ui.TileMode.clamp,
    Matrix4.identity().storage,
    filterQuality: ui.FilterQuality.low,
  );
  void dispose() {
    shader.dispose();
    image.dispose();
  }
}

class _Model {
  _Model(this.handle);
  final _Handle handle;
  final output = calloc<ffi.Pointer<ffi.Float>>();
  final pages = <_Page>[];
  late final int motions, faces;
  static Future<_Model> load(Uint8List zip, String? digest) async {
    final package = await compute(_unpack, (zip, digest));
    final handle = _withBytes(
      package.moc,
      (p, n) => _Engine.open(p, n, package.textures.length),
    );
    if (handle == ffi.nullptr) throw const FormatException('Model');
    final model = _Model(handle);
    try {
      void add(int kind, Uint8List data) {
        if (_withBytes(data, (p, n) => _Engine.add(handle, kind, p, n)) == 0) {
          throw const FormatException('Animation');
        }
      }

      if (package.physics case final physics?) add(0, physics);
      for (final motion in package.motions) {
        add(1, motion);
      }
      for (final face in package.expressions) {
        add(2, face);
      }
      model.motions = package.motions.length;
      model.faces = package.expressions.length;
      for (final png in package.textures) {
        final codec = await ui.instantiateImageCodec(png);
        try {
          if (codec.frameCount != 1) throw const FormatException('Texture');
          final page = _Page((await codec.getNextFrame()).image);
          model.pages.add(page);
          await page.prepareHitMap();
        } finally {
          codec.dispose();
        }
      }
      return model;
    } catch (_) {
      model.dispose();
      rethrow;
    }
  }

  static AvatarPackage _unpack((Uint8List, String?) request) =>
      AvatarPackage.decode(request.$1, expected: request.$2);
  void dispose() {
    for (final page in pages) {
      page.dispose();
    }
    _Engine.close(handle);
    calloc.free(output);
  }

  Float32List render(
    double dt,
    double amplitude,
    double nod,
    double mouth,
    int motion,
    int face,
  ) {
    final size = _Engine.frame(
      handle,
      dt,
      amplitude,
      nod,
      mouth,
      motion,
      face,
      output,
    );
    if (size <= 1) throw const FormatException('Frame');
    return Float32List.fromList(output.value.asTypedList(size));
  }
}

class _AvatarPainter extends CustomPainter {
  _AvatarPainter(this.pages, this.frame);
  final List<_Page> pages;
  final Float32List frame;
  Size painted = Size.zero;

  @override
  bool hitTest(Offset position) {
    if (painted.isEmpty) return false;
    final w = math.min(painted.width, painted.height * frame.first);
    final h = w / frame.first;
    final x = (position.dx - (painted.width - w) / 2) / w;
    final y = (position.dy - (painted.height - h) / 2) / h;
    var cursor = 1;
    bool mesh(bool test) {
      final page = pages[frame[cursor].toInt()];
      final opacity = frame[cursor + 1];
      final start = cursor + 5;
      final triangles = start + 4 * frame[cursor + 3].toInt();
      cursor = triangles + frame[cursor + 4].toInt();
      if (!test || opacity < .05) return false;
      for (var i = triangles; i < cursor; i += 3) {
        final a = start + 4 * frame[i].toInt();
        final b = start + 4 * frame[i + 1].toInt();
        final c = start + 4 * frame[i + 2].toInt();
        final dx = x - frame[a], dy = y - frame[a + 1];
        final bx = frame[b] - frame[a], by = frame[b + 1] - frame[a + 1];
        final cx = frame[c] - frame[a], cy = frame[c + 1] - frame[a + 1];
        final det = bx * cy - by * cx;
        if (det.abs() < 1e-12) continue;
        final u = (dx * cy - dy * cx) / det;
        final v = (bx * dy - by * dx) / det;
        if (u < 0 || v < 0 || u + v > 1) continue;
        double uv(int n) =>
            (1 - u - v) * frame[a + n] + u * frame[b + n] + v * frame[c + n];
        if (page.opaque(uv(2), uv(3))) return true;
      }
      return false;
    }

    while (cursor < frame.length) {
      final count = frame[cursor++].toInt();
      final hit = mesh(true);
      var inside = false;
      for (var i = 0; i < count.abs(); ++i) {
        if (mesh(hit && !inside)) inside = true;
      }
      if (hit && (count == 0 || (count > 0) == inside)) return true;
    }
    return false;
  }

  @override
  void paint(Canvas canvas, Size size) {
    painted = size;
    final aspect = frame.first;
    final w = math.min(size.width, size.height * aspect);
    final h = w / aspect;
    final bounds = Offset.zero & size;
    final left = (size.width - w) / 2, top = (size.height - h) / 2;
    var index = 1;
    BlendMode blend(int value) => switch (value) {
      1 => BlendMode.plus,
      2 => BlendMode.multiply,
      _ => BlendMode.srcOver,
    };
    void draw({bool layer = false}) {
      final page = pages[frame[index++].toInt()];
      final opacity = frame[index++].clamp(0.0, 1.0);
      final mode = frame[index++].toInt();
      final count = frame[index++].toInt();
      final n = frame[index++].toInt();
      final positions = Float32List(count * 2), coords = Float32List(count * 2);
      for (var i = 0; i < count * 2; i += 2) {
        positions[i] = left + w * frame[index++];
        positions[i + 1] = top + h * frame[index++];
        coords[i] = frame[index++] * page.image.width;
        coords[i + 1] = frame[index++] * page.image.height;
      }
      final indices = Uint16List(n);
      for (var i = 0; i < n; i++) {
        indices[i] = frame[index++].toInt();
      }
      final vertices = ui.Vertices.raw(
        ui.VertexMode.triangles,
        positions,
        textureCoordinates: coords,
        indices: indices,
      );
      try {
        canvas.drawVertices(
          vertices,
          BlendMode.srcOver,
          Paint()
            ..shader = page.shader
            ..color = Colors.white.withValues(alpha: opacity)
            ..blendMode = layer ? BlendMode.srcOver : blend(mode),
        );
      } finally {
        vertices.dispose();
      }
    }

    canvas.saveLayer(bounds, Paint());
    canvas.clipRect(bounds);
    while (index < frame.length) {
      final masks = frame[index++].toInt();
      if (masks == 0) {
        draw();
        continue;
      }
      canvas.saveLayer(
        bounds,
        Paint()..blendMode = blend(frame[index + 2].toInt()),
      );
      draw(layer: true);
      canvas.saveLayer(
        bounds,
        Paint()..blendMode = masks < 0 ? BlendMode.dstOut : BlendMode.dstIn,
      );
      for (var i = 0; i < masks.abs(); i++) {
        draw();
      }
      canvas.restore();
      canvas.restore();
    }
    canvas.restore();
  }

  @override
  bool shouldRepaint(_AvatarPainter oldDelegate) => oldDelegate.frame != frame;
}

class AvatarView extends StatefulWidget {
  const AvatarView({
    super.key,
    required this.zip,
    this.digest,
    required this.motion,
    this.talking = false,
    this.onReady,
    this.preview = false,
  });
  final Uint8List zip;
  final String? digest;
  final double motion;
  final bool talking, preview;
  final ValueChanged<bool>? onReady;
  @override
  State<AvatarView> createState() => _AvatarViewState();
}

class _AvatarViewState extends State<AvatarView>
    with SingleTickerProviderStateMixin, WidgetsBindingObserver {
  late final Ticker ticker;
  Duration previous = Duration.zero;
  double nod = 0, elapsed = 0;
  int nextMotion = -1, nextFace = -2, generation = 0;
  bool failed = false;
  bool visible = false, loading = false;
  _Model? model;
  Float32List? frame;
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    ticker = createTicker(tick);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final enabled = TickerMode.valuesOf(context).enabled;
    if (enabled == visible) return;
    visible = enabled;
    if (visible) {
      load();
    } else {
      release();
    }
  }

  @override
  void didUpdateWidget(AvatarView oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.zip != widget.zip || oldWidget.digest != widget.digest) {
      release();
      load();
    } else if (oldWidget.motion != widget.motion) {
      nod = .001;
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.detached) {
      setState(release);
    } else if (state == AppLifecycleState.resumed) {
      load();
    } else {
      // Freeze the current frame while backgrounded, including during a
      // transient focus change. Keep the decoded textures with this view.
      ticker.stop();
      previous = Duration.zero;
    }
  }

  @override
  void didHaveMemoryPressure() {
    if (!foreground) setState(release);
  }

  bool get foreground {
    final state = WidgetsBinding.instance.lifecycleState;
    return state == null || state == AppLifecycleState.resumed;
  }

  void release() {
    generation++;
    loading = false;
    ticker.stop();
    previous = Duration.zero;
    frame = null;
    model?.dispose();
    model = null;
    nextFace = -2;
    nextMotion = -1;
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    release();
    ticker.dispose();
    super.dispose();
  }

  Future<void> load() async {
    if (!visible || !foreground || loading) return;
    if (model != null) {
      if (!ticker.isActive) ticker.start();
      return;
    }
    loading = true;
    final id = ++generation;
    failed = false;
    try {
      final next = await _Model.load(widget.zip, widget.digest);
      if (!mounted || id != generation) {
        next.dispose();
        return;
      }
      loading = false;
      model = next;
      nod = widget.preview ? .001 : 0;
      if (foreground) ticker.start();
    } catch (_) {
      if (mounted && id == generation) fail();
    }
  }

  void fail() {
    release();
    setState(() => failed = true);
    widget.onReady?.call(false);
  }

  void tick(Duration time) {
    final delta = (time - previous).inMicroseconds;
    if (delta < 33333) return;
    previous = time;
    final dt = math.min(.099, delta / 1e6);
    elapsed += dt;
    if (nod > 0 && (nod += dt) >= 1) {
      nod = 0;
      nextFace = -1;
    }
    final first = frame == null;
    try {
      frame = model!.render(
        dt,
        widget.motion,
        nod,
        widget.talking ? .35 + .3 * math.sin(elapsed * 16) : 0,
        nextMotion,
        nextFace,
      );
      nextMotion = -1;
      nextFace = -2;
    } catch (_) {
      fail();
      return;
    }
    setState(() {});
    if (first) widget.onReady?.call(true);
  }

  @override
  Widget build(BuildContext context) {
    if (failed) return Center(child: Text(context.tr('无法载入模型')));
    if (frame == null) return const Center(child: CircularProgressIndicator());
    return GestureDetector(
      onTap: () {
        nod = .001;
        if (widget.preview && model!.motions > 0) nextMotion = 0;
        if (widget.preview && model!.faces > 0) nextFace = 0;
      },
      child: CustomPaint(
        painter: _AvatarPainter(model!.pages, frame!),
        size: Size.infinite,
      ),
    );
  }
}
