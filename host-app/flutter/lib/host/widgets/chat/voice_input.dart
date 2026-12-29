import 'dart:async';
import 'dart:math' as math;

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';

import '../../services/business.dart';
import '../../strings.dart';

enum _Action { send, cancel, edit }

class VoiceInput extends StatefulWidget {
  const VoiceInput({
    super.key,
    required this.business,
    required this.onEdit,
    required this.onUnavailable,
  });
  final Business business;
  final VoidCallback onEdit, onUnavailable;

  @override
  State<VoiceInput> createState() => _VoiceInputState();
}

class _VoiceInputState extends State<VoiceInput> with WidgetsBindingObserver {
  final _overlay = OverlayPortalController();
  final _levels = List<double>.filled(23, 0);
  final _cancelZone = GlobalKey();
  final _editZone = GlobalKey();
  final _clock = Stopwatch();
  Timer? _delay, _pulse, _limit;
  int? _pointer;
  int _epoch = 0;
  bool _starting = false, _reading = false;
  _Action _action = _Action.send;
  Business get b => widget.business;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state != AppLifecycleState.resumed) _abort();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _abort(dispose: true);
    super.dispose();
  }

  void _abort({bool dispose = false}) {
    _epoch++;
    _pointer = null;
    _delay?.cancel();
    _pulse?.cancel();
    _limit?.cancel();
    if (_overlay.isShowing) {
      if (!dispose) _overlay.hide();
      unawaited(b.cancelRecording());
    }
  }

  void _down(PointerDownEvent event) {
    if (_pointer != null ||
        _starting ||
        b.busy ||
        b.loadingHistory ||
        b.transcribing ||
        b.pickingImage ||
        b.roleId.isEmpty) {
      return;
    }
    _pointer = event.pointer;
    _action = _Action.send;
    _delay = Timer(const Duration(milliseconds: 180), _start);
  }

  Future<void> _start() async {
    final business = b;
    final epoch = ++_epoch;
    _starting = true;
    final started = await business.startRecording();
    _starting = false;
    if (!started) return;
    if (!mounted || epoch != _epoch || _pointer == null) {
      await business.cancelRecording();
      return;
    }
    _clock
      ..reset()
      ..start();
    _levels.fillRange(0, _levels.length, 0);
    _overlay.show();
    HapticFeedback.lightImpact();
    _limit = Timer(const Duration(seconds: 60), _release);
    _pulse = Timer.periodic(const Duration(milliseconds: 85), (_) async {
      if (_reading) return;
      _reading = true;
      try {
        final peak = await business.recordingLevel();
        if (mounted && epoch == _epoch && _overlay.isShowing) {
          setState(() {
            _levels.setRange(0, _levels.length - 1, _levels, 1);
            _levels.last = math.sqrt((peak / 12000).clamp(0, 1));
          });
        }
      } on PlatformException {
        if (mounted && epoch == _epoch) _abort();
      } finally {
        _reading = false;
      }
    });
  }

  void _move(PointerMoveEvent event) {
    if (event.pointer != _pointer || !_overlay.isShowing) return;
    bool over(GlobalKey key) {
      final box = key.currentContext?.findRenderObject() as RenderBox?;
      if (box == null) return false;
      final point = box.globalToLocal(event.position);
      return point.dx >= -12 &&
          point.dx <= box.size.width + 12 &&
          point.dy < box.size.height + 10;
    }

    final action = over(_cancelZone)
        ? _Action.cancel
        : over(_editZone)
        ? _Action.edit
        : _Action.send;
    if (action != _action) {
      HapticFeedback.selectionClick();
      setState(() => _action = action);
    }
  }

  Future<bool> _confirm(String destination) async =>
      await showDialog<bool>(
        context: context,
        builder: (c) => AlertDialog(
          title: Text(c.tr('语音识别')),
          content: Text(c.tr('将本次录音上传至 {0} 进行识别？', [destination])),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(c, false),
              child: Text(c.tr('取消')),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(c, true),
              child: Text(c.tr('确认上传')),
            ),
          ],
        ),
      ) ??
      false;

  Future<void> _release() async {
    _pointer = null;
    _delay?.cancel();
    if (!_overlay.isShowing) return;
    if (_action == _Action.cancel) {
      _abort();
      return;
    }
    _overlay.hide();
    _clock.stop();
    _pulse?.cancel();
    _limit?.cancel();
    final epoch = _epoch;
    final editing = _action == _Action.edit;
    final ready = b.engine == 'local'
        ? b.localReady
        : b.engine == 'custom'
        ? b.customReady
        : b.cloudReady;
    await b.finishRecording(
      edit: editing || !ready,
      confirm: _confirm,
      active: () => mounted && epoch == _epoch,
    );
    if (!mounted || epoch != _epoch) return;
    if (editing || !ready || b.error != null && b.draft.isNotEmpty) {
      widget.onEdit();
      if (!editing && !ready) widget.onUnavailable();
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return OverlayPortal(
      controller: _overlay,
      overlayChildBuilder: _recording,
      child: Listener(
        behavior: HitTestBehavior.opaque,
        onPointerDown: _down,
        onPointerMove: _move,
        onPointerCancel: (e) {
          if (e.pointer == _pointer) _abort();
        },
        onPointerUp: (e) {
          if (e.pointer == _pointer) _release();
        },
        child: Container(
          height: 48,
          alignment: Alignment.center,
          decoration: BoxDecoration(
            color: colors.primaryContainer.withValues(alpha: .55),
            borderRadius: BorderRadius.circular(24),
          ),
          child: b.transcribing && !b.busy
              ? const SizedBox.square(
                  dimension: 20,
                  child: CircularProgressIndicator(strokeWidth: 2),
                )
              : FittedBox(
                  child: Text(
                    context.tr('按住 说话'),
                    style: TextStyle(
                      color: colors.onPrimaryContainer,
                      fontSize: 16,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                ),
        ),
      ),
    );
  }

  Widget _recording(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final cancel = _action == _Action.cancel;
    final edit = _action == _Action.edit;
    final tone = cancel ? colors.error : colors.primary;
    final ink = cancel ? colors.onError : colors.onPrimary;
    final seconds = _clock.elapsed.inSeconds;
    Widget zone(bool left) {
      final selected = left ? cancel : edit;
      return Expanded(
        child: Transform.rotate(
          angle: left ? -.12 : .12,
          child: AnimatedContainer(
            key: left ? _cancelZone : _editZone,
            duration: const Duration(milliseconds: 120),
            alignment: Alignment.center,
            height: 66,
            padding: const EdgeInsets.symmetric(horizontal: 12),
            decoration: BoxDecoration(
              color: selected
                  ? (left ? colors.errorContainer : colors.primaryContainer)
                  : colors.surface.withValues(alpha: .18),
              borderRadius: BorderRadius.circular(36),
            ),
            child: FittedBox(
              child: Text(
                context.tr(left ? '取消' : '滑到这里 转文字'),
                style: TextStyle(
                  fontWeight: FontWeight.w600,
                  color: selected
                      ? (left
                            ? colors.onErrorContainer
                            : colors.onPrimaryContainer)
                      : Colors.white,
                ),
              ),
            ),
          ),
        ),
      );
    }

    Widget feedback(double width, bool compact) {
      final message = switch (_action) {
        _Action.cancel => '松手 取消',
        _Action.edit => '松手 编辑',
        _Action.send => '松手 发语音',
      };
      final wave = Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Text(
            '${seconds}s',
            style: TextStyle(color: ink, fontWeight: FontWeight.w600),
          ),
          const SizedBox(width: 10),
          for (final level in _levels)
            AnimatedContainer(
              duration: const Duration(milliseconds: 80),
              margin: const EdgeInsets.symmetric(horizontal: 1),
              width: 2,
              height: 4 + 30 * level,
              decoration: BoxDecoration(
                color: ink,
                borderRadius: BorderRadius.circular(2),
              ),
            ),
        ],
      );
      return AnimatedAlign(
        duration: const Duration(milliseconds: 130),
        alignment: cancel ? const Alignment(-.8, 0) : Alignment.center,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            AnimatedContainer(
              duration: const Duration(milliseconds: 130),
              width: edit ? width - 32 : 164,
              height: compact ? 50 : 76,
              padding: const EdgeInsets.symmetric(horizontal: 12),
              decoration: BoxDecoration(
                color: tone,
                borderRadius: BorderRadius.circular(20),
              ),
              child: cancel
                  ? Icon(CupertinoIcons.xmark, color: ink, size: 28)
                  : FittedBox(fit: BoxFit.scaleDown, child: wave),
            ),
            Transform.translate(
              offset: const Offset(0, -6),
              child: Transform.rotate(
                angle: math.pi / 4,
                child: ColoredBox(
                  color: tone,
                  child: const SizedBox.square(dimension: 12),
                ),
              ),
            ),
            Text(
              context.tr(message),
              style: const TextStyle(color: Colors.white, fontSize: 16),
            ),
          ],
        ),
      );
    }

    Widget controls(BuildContext context, BoxConstraints size) {
      final compact = size.maxHeight < 430;
      final width = math.min(540.0, size.maxWidth);
      final sending = _action == _Action.send;
      final panel = Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          feedback(width, compact),
          SizedBox(height: compact ? 10 : size.maxHeight * .12),
          Padding(
            padding: const EdgeInsets.symmetric(horizontal: 12),
            child: Row(
              children: [zone(true), const SizedBox(width: 18), zone(false)],
            ),
          ),
          SizedBox(height: compact ? 8 : 22),
          Container(
            height: compact ? 48 : 94,
            width: double.infinity,
            decoration: BoxDecoration(
              color: sending
                  ? colors.primaryContainer
                  : colors.surface.withValues(alpha: .16),
              borderRadius: const BorderRadius.vertical(
                top: Radius.elliptical(280, 62),
              ),
            ),
            child: Icon(
              CupertinoIcons.mic_fill,
              size: 30,
              color: sending ? colors.onPrimaryContainer : Colors.white,
            ),
          ),
        ],
      );
      return Align(
        alignment: Alignment.bottomCenter,
        child: FittedBox(
          fit: BoxFit.scaleDown,
          child: SizedBox(width: width, child: panel),
        ),
      );
    }

    return Positioned.fill(
      child: Material(
        color: Colors.black.withValues(alpha: .74),
        child: SafeArea(child: LayoutBuilder(builder: controls)),
      ),
    );
  }
}
