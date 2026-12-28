import 'dart:async';
import 'dart:io';
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'avatar_view.dart';

const _bridge = MethodChannel('phub/runtime-overlay');

class RuntimeOverlay extends StatefulWidget {
  const RuntimeOverlay({super.key});
  @override
  State<RuntimeOverlay> createState() => _RuntimeOverlayState();
}

class _RuntimeOverlayState extends State<RuntimeOverlay> {
  Map state = {};
  bool menu = false, shown = false, busy = false;
  Uint8List? zip;
  Offset position = const Offset(.86, .72);
  double zoom = 1, startZoom = 1, motion = 1;
  final boundary = GlobalKey();
  Timer? timer;
  String? layoutKey;
  bool get supportsCharacter => Platform.isIOS || avatarAvailable;
  bool get android => Platform.isAndroid || state['buttons'] != null;
  @override
  void initState() {
    super.initState();
    _bridge.setMethodCallHandler((call) async {
      if (!mounted || call.method != 'state') return;
      setState(() {
        final next = call.arguments as Map;
        if (state['session'] != next['session']) {
          menu = false;
          shown = false;
          timer?.cancel();
          position = const Offset(.86, .72);
          zoom = 1;
        }
        state = next;
      });
    });
    _bridge.invokeMethod('ready');
  }

  @override
  void dispose() {
    timer?.cancel();
    _bridge.setMethodCallHandler(null);
    super.dispose();
  }

  Future<void> mask() async {
    final box = boundary.currentContext?.findRenderObject();
    if (!mounted ||
        busy ||
        box is! RenderRepaintBoundary ||
        !box.hasSize ||
        box.size.width <= 0) {
      return;
    }
    busy = true;
    try {
      final image = await box.toImage(pixelRatio: 64 / box.size.width);
      try {
        final data = await image.toByteData();
        if (mounted && shown && data != null) {
          final bytes = Uint8List(image.width * image.height);
          for (int i = 0; i < bytes.length; i++) {
            bytes[i] = data.getUint8(4 * i + 3);
          }
          await _bridge.invokeMethod('mask', bytes);
        }
      } finally {
        image.dispose();
      }
    } finally {
      busy = false;
    }
  }

  Future<void> toggle() async {
    if (shown) {
      timer?.cancel();
      setState(() {
        shown = false;
        zip = null;
      });
      return;
    }
    final session = state['session'];
    final model = await _bridge.invokeMapMethod<String, dynamic>(
      'avatar',
      avatarAvailable,
    );
    if (!mounted || state['session'] != session) return;
    if (model?['idle'] case final Uint8List idle) {
      setState(() {
        state.remove('error');
        zip = idle;
        shown = true;
      });
      timer?.cancel();
      timer = Timer.periodic(const Duration(milliseconds: 500), (_) => mask());
      return;
    }
    if (model?['zip'] is! Uint8List) {
      setState(() {
        menu = true;
        state['error'] = '当前角色没有可用的立绘';
      });
      return;
    }
    setState(() {
      state.remove('error');
      shown = true;
      zip = model!['zip'];
      motion = (model['motion'] as num).toDouble();
      zoom = (model['scale'] as num).toDouble().clamp(.55, 1.65);
    });
  }

  Widget capsule(Rect rect, List<Widget> children, {bool active = false}) =>
      Positioned.fromRect(
        rect: rect,
        child: Center(
          child: Material(
            color: Color(active ? 0xf0096156 : 0xe3202631),
            shape: StadiumBorder(
              side: BorderSide(color: Color(active ? 0xff91f7d2 : 0x99ffffff)),
            ),
            clipBehavior: Clip.antiAlias,
            child: SizedBox(
              height: 34,
              child: IconTheme(
                data: const IconThemeData(color: Colors.white, size: 21),
                child: Row(children: children),
              ),
            ),
          ),
        ),
      );

  Widget panel(Map sheet) {
    final items = (sheet['items'] as List).cast<Map>();
    final groups = <int, List<Map>>{};
    for (final item in items) {
      if (item['kind'] != 'action') (groups[item['group']] ??= []).add(item);
    }
    void dismiss() {
      if (android) {
        _bridge.invokeMethod('dismiss', sheet['id']);
      } else {
        setState(() {
          menu = false;
        });
      }
    }

    void select(Map item) {
      if (android) {
        _bridge.invokeMethod('select', {
          'sheet': sheet['id'],
          'id': item['id'],
        });
      } else {
        dismiss();
        if (item['id'] == 'reset') {
          setState(() {
            position = const Offset(.86, .72);
            zoom = 1;
          });
        } else if (item['id'] == 'avatar') {
          toggle();
        } else {
          _bridge.invokeMethod(item['id']);
        }
      }
    }

    Widget row(Map item) {
      final enabled = item['enabled'] != false;
      if (item['kind'] == 'note') {
        return Padding(
          padding: const EdgeInsets.all(16),
          child: SelectableText(item['label']),
        );
      }
      return ListTile(
        enabled: enabled,
        title: Text(item['label']),
        subtitle: (item['detail'] as String?)?.isNotEmpty == true
            ? Text(item['detail'])
            : null,
        trailing: item['kind'] == 'toggle'
            ? Switch(
                value: item['checked'] == true,
                onChanged: enabled ? (_) => select(item) : null,
              )
            : const Icon(Icons.chevron_right_rounded),
        onTap: enabled ? () => select(item) : null,
      );
    }

    return Positioned.fill(
      child: Stack(
        children: [
          ModalBarrier(
            color: const Color(0x67000000),
            dismissible: true,
            onDismiss: dismiss,
            semanticsLabel: '关闭菜单',
          ),
          Align(
            alignment: Alignment.bottomCenter,
            child: SafeArea(
              bottom: false,
              child: ConstrainedBox(
                constraints: BoxConstraints(
                  maxWidth: 560,
                  maxHeight: MediaQuery.sizeOf(context).height * .88,
                ),
                child: Material(
                  color: Theme.of(context).colorScheme.surfaceContainerLow,
                  borderRadius: const BorderRadius.vertical(
                    top: Radius.circular(26),
                  ),
                  clipBehavior: Clip.antiAlias,
                  child: SafeArea(
                    top: false,
                    child: Column(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        ListTile(
                          contentPadding: const EdgeInsets.fromLTRB(
                            22,
                            8,
                            14,
                            4,
                          ),
                          title: Text(
                            sheet['title'] ?? '应用',
                            style: Theme.of(context).textTheme.titleLarge,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                          ),
                          subtitle: sheet['subtitle'] == null
                              ? null
                              : Text(sheet['subtitle']),
                          trailing: IconButton(
                            tooltip: '关闭菜单',
                            onPressed: dismiss,
                            icon: const Icon(Icons.close),
                          ),
                        ),
                        Flexible(
                          child: ListView(
                            shrinkWrap: true,
                            key: ValueKey(sheet['id']),
                            padding: const EdgeInsets.fromLTRB(16, 4, 16, 12),
                            children: [
                              for (final group in groups.values)
                                Padding(
                                  padding: const EdgeInsets.only(bottom: 10),
                                  child: Material(
                                    color: Theme.of(
                                      context,
                                    ).colorScheme.surface,
                                    clipBehavior: Clip.antiAlias,
                                    borderRadius: BorderRadius.circular(18),
                                    child: Column(
                                      children: [
                                        for (final item in group) ...[
                                          if (item != group.first)
                                            const Divider(
                                              height: 1,
                                              indent: 16,
                                              endIndent: 16,
                                            ),
                                          row(item),
                                        ],
                                      ],
                                    ),
                                  ),
                                ),
                            ],
                          ),
                        ),
                        for (final action in items.where(
                          (i) => i['kind'] == 'action',
                        ))
                          Padding(
                            padding: const EdgeInsets.fromLTRB(18, 0, 18, 12),
                            child: SizedBox(
                              width: double.infinity,
                              child: FilledButton(
                                onPressed: () => select(action),
                                child: Text(action['label']),
                              ),
                            ),
                          ),
                      ],
                    ),
                  ),
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }

  Widget texture(Map model, double ratio) {
    final m = (model['matrix'] as List).cast<num>();
    final matrix = Matrix4.identity()
      ..setEntry(0, 0, m[0].toDouble())
      ..setEntry(0, 1, m[1].toDouble())
      ..setEntry(0, 3, m[2] / ratio)
      ..setEntry(1, 0, m[3].toDouble())
      ..setEntry(1, 1, m[4].toDouble())
      ..setEntry(1, 3, m[5] / ratio);
    return Positioned(
      left: model['x'] / ratio,
      top: model['y'] / ratio,
      width: model['width'] / ratio,
      height: model['height'] / ratio,
      child: Transform(
        transform: matrix,
        child: Opacity(
          opacity: model['alpha'],
          child: Texture(textureId: model['texture']),
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final size = MediaQuery.sizeOf(context);
    final ratio = MediaQuery.devicePixelRatioOf(context);
    Rect? box(List? r) => r == null
        ? null
        : Rect.fromLTWH(r[0] / ratio, r[1] / ratio, r[2] / ratio, r[3] / ratio);
    final top = MediaQuery.paddingOf(context).top;
    final buttons = android
        ? box(state['buttons'])
        : Rect.fromLTWH(size.width - 104, top, 96, 48);
    final buddy = android
        ? box(state['buddy'])
        : supportsCharacter
        ? Rect.fromLTWH(8, top, 84, 48)
        : null;
    final active = android ? state['active'] == true : shown;
    final w = size.shortestSide * .34 * zoom;
    final span = Offset(size.width - w, size.height - w * 1.5);
    final body = Rect.fromLTWH(
      position.dx * span.dx,
      position.dy * span.dy,
      w,
      w * 1.5,
    );
    final sheet = android
        ? state['sheet']
        : menu
        ? {
            'title': state['title'] ?? '应用',
            'subtitle': state['error'],
            'items': [
              if (supportsCharacter)
                {
                  'id': 'avatar',
                  'group': 0,
                  'label': '显示立绘',
                  'kind': 'toggle',
                  'checked': shown,
                },
              if (shown) {'id': 'reset', 'group': 0, 'label': '重置立绘位置'},
              for (final action in state['actions'] ?? []) action,
              {'id': 'close', 'group': 2, 'label': '关闭应用'},
            ],
          }
        : null;
    if (!android) {
      final boxes = [
        for (final r in [?buttons, ?buddy, if (shown) body]) ...[
          r.left,
          r.top,
          r.width,
          r.height,
        ],
      ];
      final key = '$boxes/$menu/$shown/$ratio';
      if (layoutKey != key) {
        layoutKey = key;
        _bridge.invokeMethod('layout', {
          'boxes': boxes,
          'modal': menu,
          'avatar': shown,
          'ratio': ratio,
        });
      }
    }
    return Material(
      type: MaterialType.transparency,
      child: Stack(
        children: [
          if (state['avatar'] != null) texture(state['avatar'], ratio),
          if (shown && zip != null)
            Positioned.fromRect(
              rect: body,
              child: GestureDetector(
                onScaleStart: (_) {
                  startZoom = zoom;
                },
                onScaleUpdate: (e) => setState(() {
                  zoom = (startZoom * e.scale).clamp(.55, 1.65);
                  position = Offset(
                    (position.dx + e.focalPointDelta.dx / span.dx).clamp(0, 1),
                    (position.dy + e.focalPointDelta.dy / span.dy).clamp(0, 1),
                  );
                }),
                child: RepaintBoundary(
                  key: boundary,
                  child: !avatarAvailable
                      ? _IdleCharacter(zip!)
                      : AvatarView(
                          zip: zip!,
                          motion: motion,
                          onReady: (ok) {
                            timer?.cancel();
                            if (ok) {
                              timer = Timer.periodic(
                                const Duration(milliseconds: 500),
                                (_) => mask(),
                              );
                            } else if (mounted) {
                              setState(() {
                                shown = false;
                                menu = true;
                                state['error'] = '无法载入立绘';
                              });
                            }
                          },
                        ),
                ),
              ),
            ),
          if (buddy != null)
            capsule(buddy, [
              Expanded(
                child: Semantics(
                  toggled: active,
                  button: true,
                  child: InkWell(
                    onTap: state['enabled'] == false
                        ? null
                        : () => android
                              ? _bridge.invokeMethod('buddy')
                              : toggle(),
                    child: Row(
                      mainAxisAlignment: MainAxisAlignment.center,
                      children: [
                        Flexible(
                          child: FittedBox(
                            child: Text(
                              android ? (state['label'] ?? '陪玩') : '立绘',
                              style: const TextStyle(
                                color: Colors.white,
                                fontWeight: FontWeight.w600,
                                fontSize: 13,
                              ),
                            ),
                          ),
                        ),
                        const SizedBox(width: 6),
                        Container(
                          width: 25,
                          height: 15,
                          padding: const EdgeInsets.all(2),
                          decoration: BoxDecoration(
                            color: active
                                ? const Color(0xff99f4cf)
                                : Colors.white38,
                            borderRadius: BorderRadius.circular(10),
                          ),
                          child: AnimatedAlign(
                            duration: const Duration(milliseconds: 140),
                            alignment: active
                                ? Alignment.centerRight
                                : Alignment.centerLeft,
                            child: DecoratedBox(
                              decoration: BoxDecoration(
                                shape: BoxShape.circle,
                                color: active
                                    ? const Color(0xff085548)
                                    : Colors.white,
                              ),
                              child: const SizedBox.square(dimension: 11),
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
              ),
            ], active: active),
          if (buttons != null)
            capsule(buttons, [
              Expanded(
                child: IconButton(
                  tooltip: '更多',
                  padding: EdgeInsets.zero,
                  onPressed: () {
                    if (android) {
                      _bridge.invokeMethod('more');
                    } else {
                      setState(() {
                        menu = true;
                      });
                    }
                  },
                  icon: const Icon(Icons.more_horiz_rounded),
                ),
              ),
              const VerticalDivider(
                width: 1,
                indent: 9,
                endIndent: 9,
                color: Colors.white38,
              ),
              Expanded(
                child: IconButton(
                  tooltip: '关闭应用',
                  padding: EdgeInsets.zero,
                  onPressed: () => _bridge.invokeMethod('close'),
                  icon: const Icon(Icons.cancel_outlined),
                ),
              ),
            ]),
          if (sheet != null) panel(sheet),
        ],
      ),
    );
  }
}

// Apple builds without the optional model SDK use the bundled idle cycle.
class _IdleCharacter extends StatefulWidget {
  const _IdleCharacter(this.bytes);
  final Uint8List bytes;
  @override
  State<_IdleCharacter> createState() => _IdleCharacterState();
}

class _IdleCharacterState extends State<_IdleCharacter> {
  Timer? clock;
  int frame = 0;
  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    clock?.cancel();
    if (MediaQuery.disableAnimationsOf(context) ||
        !TickerMode.valuesOf(context).enabled) {
      return;
    }
    clock = Timer.periodic(const Duration(milliseconds: 100), (_) {
      setState(() {
        frame = (frame + 1) % 62;
      });
    });
  }

  @override
  void dispose() {
    clock?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final i = frame <= 31 ? frame : 62 - frame;
    return Center(
      child: AspectRatio(
        aspectRatio: .5,
        child: ClipRect(
          child: FractionallySizedBox(
            widthFactor: 8,
            heightFactor: 4,
            alignment: Alignment((i % 8) / 7 * 2 - 1, (i ~/ 8) / 3 * 2 - 1),
            child: Image.memory(widget.bytes, fit: BoxFit.fill),
          ),
        ),
      ),
    );
  }
}
