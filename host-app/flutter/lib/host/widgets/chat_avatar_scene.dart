import '../strings.dart';
import 'dart:async';
import 'dart:math' as math;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import '../services/avatar_package.dart';
import '../services/business.dart';
import 'avatar_view.dart';

// Scene settings belong to the current account and model. The role editor
// controls whether the model is enabled, the chat menu only affects this scene.
class ChatAvatarScene extends StatefulWidget {
  const ChatAvatarScene({
    super.key,
    required this.business,
    required this.role,
    required this.scope,
    required this.onVisibility,
  });
  final Business business;
  final ChatRole role;
  final String scope;
  final ValueChanged<bool> onVisibility;
  @override
  State<ChatAvatarScene> createState() => ChatAvatarSceneState();
}

class ChatAvatarSceneState extends State<ChatAvatarScene> {
  bool get native => widget.business.supports('nativeChatAvatar');
  Uint8List? zip;
  String? key;
  bool visible = true;
  double scale = 1, initialScale = 1, motion = .65;
  Offset anchor = const Offset(.93, .78), origin = Offset.zero;
  int generation = 0;
  bool get current =>
      mounted &&
      widget.scope == widget.business.scope &&
      widget.role.id == widget.business.roleId;
  @override
  void initState() {
    super.initState();
    load();
  }

  @override
  void didUpdateWidget(ChatAvatarScene oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.scope != widget.scope ||
        oldWidget.role.id != widget.role.id ||
        oldWidget.role.avatarRevision != widget.role.avatarRevision) {
      load();
    }
  }

  Future<void> load() async {
    final id = ++generation;
    zip = null;
    key = null;
    try {
      final data = await widget.business.avatar('read', {'id': widget.role.id});
      if (!current || id != generation || data['live'] != true) return;
      final pose = data['position'] as List?;
      final saved = pose != null && pose.length == 4;
      setState(() {
        key = data['key'];
        zip = data['zip'];
        initialScale = data['scale'];
        motion = data['motion'];
        visible = !saved || pose[3] == 1;
        scale = saved ? pose[2] : initialScale;
        anchor = saved ? Offset(pose[0], pose[1]) : const Offset(.93, .78);
      });
      widget.onVisibility(visible);
    } on PlatformException {
      // A model is optional. Chat remains available when the file was removed.
    }
  }

  void command(String action) {
    if (key == null || (!native && zip == null) || !current) return;
    setState(() {
      if (action == 'reset') {
        scale = initialScale;
        anchor = const Offset(.93, .78);
        visible = true;
      } else {
        visible = !visible;
      }
    });
    widget.onVisibility(visible);
    save();
  }

  Future<void> save() async {
    if (!current || key == null) return;
    try {
      await widget.business.avatar('position', {
        'id': widget.role.id,
        'key': key,
        'position': <double>[anchor.dx, anchor.dy, scale, visible ? 1.0 : 0.0],
      });
    } on PlatformException {
      if (mounted && current) {
        ScaffoldMessenger.maybeOf(
          context,
        )?.showSnackBar(SnackBar(content: Text(context.tr('未能保存形象位置'))));
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    if (!visible || key == null || (!native && zip == null)) {
      return const SizedBox.shrink();
    }
    return LayoutBuilder(
      builder: (context, layout) {
        final size = layout.biggest;
        final available = math.min(
          174.0,
          math.min(size.width * .56, size.height * .58),
        );
        // A transient zero-sized viewport must not dispose the AndroidView
        // and force a new GL surface and texture upload when size returns.
        final hidden = available < 32;
        if (!hidden) lastBase = available;
        if (lastBase == null) return const SizedBox.shrink();
        final height = lastBase! * scale, width = height * 2 / 3;
        final dx = size.width - width, dy = size.height - height;
        return Stack(
          children: [
            Positioned(
              left: hidden ? -width : dx * anchor.dx,
              top: dy * anchor.dy,
              width: width,
              height: height,
              child: GestureDetector(
                onScaleStart: (details) {
                  origin = details.focalPoint;
                  gestureScale = scale;
                },
                onScaleUpdate: (details) {
                  final delta = details.focalPoint - origin;
                  origin = details.focalPoint;
                  setState(() {
                    scale = (gestureScale * details.scale).clamp(.55, 1.65);
                    anchor = Offset(
                      (anchor.dx + delta.dx / dx).clamp(0.0, 1.0),
                      (anchor.dy + delta.dy / dy).clamp(0.0, 1.0),
                    );
                  });
                },
                onScaleEnd: (_) => save(),
                behavior: HitTestBehavior.opaque,
                child: native
                    ? IgnorePointer(
                        child: AndroidView(
                          key: ValueKey((widget.scope, widget.role.id, key)),
                          viewType: 'phub/chat-avatar',
                          creationParamsCodec: const StandardMessageCodec(),
                          creationParams: {'id': widget.role.id, 'key': key},
                        ),
                      )
                    : AvatarView(
                        zip: zip!,
                        motion: motion,
                        digest: widget.role.id == 'phub.builtin.xiaopi'
                            ? companionDigest
                            : null,
                        talking: widget.business.replaying != null,
                        onReady: (ok) {
                          if (!ok && current) {
                            setState(() => visible = false);
                            widget.onVisibility(false);
                          }
                        },
                      ),
              ),
            ),
          ],
        );
      },
    );
  }

  double gestureScale = 1;
  double? lastBase;
}
