// Android verification entry point. Not imported by the normal host.
import 'dart:async';
import 'dart:ui' show FrameTiming;
import 'package:flutter/foundation.dart' show listEquals;
import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'host/widgets/avatar_view.dart';

const bridge = MethodChannel('phub/overlay');
void main() => runApp(
  const MaterialApp(debugShowCheckedModeBanner: false, home: OverlayProbe()),
);

class OverlayProbe extends StatefulWidget {
  const OverlayProbe({super.key});
  @override
  State<OverlayProbe> createState() => _ProbeState();
}

class _ProbeState extends State<OverlayProbe> with WidgetsBindingObserver {
  final boundary = GlobalKey();
  bool modal = false, active = false, sampling = false, resumed = true;
  Offset position = const Offset(.76, .55);
  double zoom = 1, startZoom = 1;
  Uint8List? zip;
  Timer? poll;
  List<double>? last;
  bool? lastModal;
  int rasterFrames = 0;
  void countFrames(List<FrameTiming> batch) => rasterFrames += batch.length;
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    WidgetsBinding.instance.addTimingsCallback(countFrames);
    bridge.setMethodCallHandler((call) async {
      if (call.method == 'sample') {
        if (call.arguments == true) {
          rasterFrames = 0;
        } else {
          event('flutterFrames=$rasterFrames');
        }
      }
      if (call.method == 'mode') await mode(call.arguments);
    });
    WidgetsBinding.instance.addPostFrameCallback((_) async {
      await mode((await bridge.invokeMethod<String>('ready'))!);
    });
  }

  Future<void> mode(String value) async {
    if (value == 'avatar') {
      zip ??= await bridge.invokeMethod<Uint8List>('asset');
    }
    if (!mounted) return;
    setState(() {
      active = value == 'avatar';
      modal = false;
    });
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    resumed = state == AppLifecycleState.resumed;
  }

  @override
  void dispose() {
    poll?.cancel();
    WidgetsBinding.instance.removeObserver(this);
    WidgetsBinding.instance.removeTimingsCallback(countFrames);
    bridge.setMethodCallHandler(null);
    super.dispose();
  }

  void event(String s) => bridge.invokeMethod<void>('event', s);
  Future<void> sample() async {
    final obj = boundary.currentContext?.findRenderObject();
    if (!resumed ||
        sampling ||
        obj is! RenderRepaintBoundary ||
        !obj.attached) {
      return;
    }
    sampling = true;
    try {
      final img = await obj.toImage(pixelRatio: 64 / obj.size.width);
      try {
        final data = await img.toByteData();
        if (!mounted || data == null || !active) return;
        final alpha = Uint8List(img.width * img.height);
        for (int i = 0; i < alpha.length; i++) {
          alpha[i] = data.getUint8(4 * i + 3);
        }
        await bridge.invokeMethod<void>('mask', {
          'width': img.width,
          'alpha': alpha,
        });
      } finally {
        img.dispose();
      }
    } finally {
      sampling = false;
    }
  }

  void loaded(bool ok) {
    event('avatar=$ok');
    poll?.cancel();
    if (ok) {
      WidgetsBinding.instance.addPostFrameCallback((_) => sample());
      poll = Timer.periodic(const Duration(milliseconds: 500), (_) => sample());
    }
  }

  @override
  Widget build(BuildContext context) {
    final size = MediaQuery.sizeOf(context);
    final ratio = MediaQuery.devicePixelRatioOf(context);
    final top = MediaQuery.paddingOf(context).top + 66;
    final left = Rect.fromLTWH(14, top, 100, 44);
    final right = Rect.fromLTWH(size.width - 110, top, 96, 44);
    final w = (size.shortestSide * .34 * zoom).clamp(1.0, size.height * .56);
    final span = Offset(size.width - w, size.height - w * 1.5);
    final body = Rect.fromLTWH(
      position.dx * span.dx,
      position.dy * span.dy,
      w,
      w * 1.5,
    );
    final boxes = [
      for (final r in [left, right, if (active && zip != null) body]) ...[
        r.left * ratio,
        r.top * ratio,
        r.width * ratio,
        r.height * ratio,
      ],
    ];
    if (!listEquals(last, boxes) || lastModal != modal) {
      last = boxes;
      lastModal = modal;
      bridge.invokeMethod<void>('layout', {'boxes': boxes, 'modal': modal});
    }
    Widget pill(Rect r, Widget child, VoidCallback onTap) =>
        Positioned.fromRect(
          rect: r,
          child: Material(
            color: const Color(0xe6232934),
            shape: const StadiumBorder(side: BorderSide(color: Colors.white54)),
            clipBehavior: Clip.antiAlias,
            child: InkWell(
              onTap: onTap,
              child: Center(child: child),
            ),
          ),
        );
    return Material(
      type: MaterialType.transparency,
      child: Stack(
        children: [
          if (active && zip != null)
            Positioned.fromRect(
              rect: body,
              child: GestureDetector(
                onScaleStart: (_) {
                  startZoom = zoom;
                },
                onScaleUpdate: (d) {
                  setState(() {
                    zoom = (startZoom * d.scale).clamp(.6, 1.5);
                    position = Offset(
                      (position.dx + d.focalPointDelta.dx / span.dx).clamp(
                        0,
                        1,
                      ),
                      (position.dy + d.focalPointDelta.dy / span.dy).clamp(
                        0,
                        1,
                      ),
                    );
                  });
                },
                onScaleEnd: (_) => event('drag $position zoom=$zoom'),
                child: RepaintBoundary(
                  key: boundary,
                  child: AvatarView(zip: zip!, motion: 1, onReady: loaded),
                ),
              ),
            ),
          pill(
            left,
            Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                Icon(
                  active
                      ? CupertinoIcons.checkmark_circle_fill
                      : CupertinoIcons.circle,
                  color: active ? const Color(0xff72e6bf) : Colors.white70,
                  size: 30,
                ),
                const SizedBox(width: 6),
                const Text(
                  '陪玩',
                  style: TextStyle(
                    color: Colors.white,
                    fontWeight: FontWeight.w600,
                  ),
                ),
              ],
            ),
            () {
              event('toggle');
              mode(active ? 'static' : 'avatar');
            },
          ),
          pill(
            right,
            const Icon(CupertinoIcons.ellipsis, color: Colors.white),
            () {
              event('menu');
              setState(() => modal = true);
            },
          ),
          if (modal) ...[
            Positioned.fill(
              child: GestureDetector(
                onTap: () {
                  event('dismiss');
                  setState(() => modal = false);
                },
                child: const ColoredBox(color: Colors.black38),
              ),
            ),
            Align(
              alignment: Alignment.bottomCenter,
              child: SafeArea(
                child: Card(
                  margin: const EdgeInsets.all(20),
                  child: ListTile(
                    title: const Text('角色陪玩'),
                    trailing: const Icon(CupertinoIcons.xmark),
                    onTap: () => setState(() => modal = false),
                  ),
                ),
              ),
            ),
          ],
        ],
      ),
    );
  }
}
