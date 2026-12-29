import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:liquid_glass_widgets/liquid_glass_widgets.dart';

import 'artwork.dart';
import 'host/bootstrap.dart' show HostThemes;
import 'runner.dart';

const _ink = Color(0xff16203d);
const _muted = Color(0xff465273);
const _active = Color(0xff00664e);

class Desktop extends StatelessWidget {
  const Desktop(this.sessions, {super.key});
  final List<Session> sessions;

  @override
  Widget build(BuildContext context) =>
      HostThemes(builder: (light, _, _) => _shell(light));

  Widget _shell(ThemeData theme) => MaterialApp(
    title: 'PHub',
    debugShowCheckedModeBanner: false,
    theme: theme,
    home: SafeArea(
      child: Scaffold(
        body: CustomPaint(
          painter: const Wallpaper(),
          child: Center(
            child: SingleChildScrollView(
              padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 26),
              child: ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 686),
                child: Column(
                  children: [
                    _Header(sessions),
                    const SizedBox(height: 24),
                    GlassContainer.card(
                      useOwnLayer: true,
                      shape: const LiquidRoundedSuperellipse(borderRadius: 36),
                      settings: const LiquidGlassSettings(
                        glassColor: Color(0x7affffff),
                        blur: 20,
                        saturation: 1.1,
                        thickness: 26,
                      ),
                      padding: const EdgeInsets.symmetric(
                        horizontal: 24,
                        vertical: 4,
                      ),
                      child: Column(
                        children: [
                          for (final session in sessions) ...[
                            if (session != sessions.first)
                              const Divider(
                                height: 1,
                                indent: 80,
                                color: Color(0x23182b5d),
                              ),
                            ListenableBuilder(
                              listenable: session,
                              builder: (context, _) => _AppRow(session),
                            ),
                          ],
                        ],
                      ),
                    ),
                    const SizedBox(height: 18),
                    Row(
                      mainAxisAlignment: MainAxisAlignment.center,
                      children: [
                        Icon(
                          sessions.any((s) => s.embedded)
                              ? CupertinoIcons.gamecontroller_fill
                              : CupertinoIcons.device_laptop,
                          size: 16,
                          color: _muted,
                        ),
                        const SizedBox(width: 8),
                        Flexible(
                          child: Text(
                            sessions.any((s) => s.embedded)
                                ? '本地试玩  ·  Phaser 3.90.0'
                                : sessions.any(
                                    (s) => s.app.kind == RunnerKind.phaser,
                                  )
                                ? '本地演示  ·  Lynx 4.3.0  /  Phaser 3.90.0'
                                : '本地演示  ·  Lynx 4.3.0',
                            style: const TextStyle(fontSize: 13, color: _muted),
                          ),
                        ),
                      ],
                    ),
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    ),
  );
}

class _Header extends StatelessWidget {
  const _Header(this.sessions);
  final List<Session> sessions;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.symmetric(horizontal: 8),
    child: Row(
      children: [
        const CustomPaint(painter: PHubMark(), size: Size(37, 39)),
        const SizedBox(width: 8),
        const Text(
          'PHub',
          style: TextStyle(
            color: _ink,
            fontSize: 32,
            letterSpacing: -1,
            fontWeight: FontWeight.w800,
          ),
        ),
        const SizedBox(width: 16),
        Expanded(
          child: ListenableBuilder(
            listenable: Listenable.merge(sessions),
            builder: (context, _) {
              final count = sessions.where((s) => s.running).length;
              final color = count == 0 ? _muted : _active;
              return Row(
                mainAxisAlignment: MainAxisAlignment.end,
                children: [
                  Icon(CupertinoIcons.square_on_square, size: 16, color: color),
                  const SizedBox(width: 8),
                  Flexible(
                    child: Text(
                      '$count 个窗口运行中',
                      style: TextStyle(
                        fontSize: 14,
                        color: color,
                        fontWeight: FontWeight.w500,
                      ),
                    ),
                  ),
                ],
              );
            },
          ),
        ),
      ],
    ),
  );
}

class _AppRow extends StatelessWidget {
  const _AppRow(this.session);
  final Session session;

  @override
  Widget build(BuildContext context) => LayoutBuilder(
    builder: (context, constraints) {
      final stacked =
          constraints.maxWidth < 450 ||
          MediaQuery.textScalerOf(context).scale(14) > 18;
      final identity = Row(
        children: [
          AppIcon(session.app),
          const SizedBox(width: 16),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  session.app.title,
                  style: const TextStyle(
                    color: _ink,
                    fontSize: 20,
                    fontWeight: FontWeight.w700,
                  ),
                ),
                const SizedBox(height: 3),
                Text(
                  session.app.description,
                  style: const TextStyle(color: _muted, fontSize: 14),
                ),
                if (session.error != null ||
                    session.running ||
                    session.firstScreen ||
                    session.bridged)
                  _Diagnostics(session),
              ],
            ),
          ),
        ],
      );
      return Padding(
        padding: const EdgeInsets.symmetric(vertical: 21),
        child: stacked
            ? Column(
                children: [
                  identity,
                  const SizedBox(height: 14),
                  _Actions(session),
                ],
              )
            : Row(
                children: [
                  Expanded(child: identity),
                  const SizedBox(width: 12),
                  _Actions(session),
                ],
              ),
      );
    },
  );
}

class _Diagnostics extends StatelessWidget {
  const _Diagnostics(this.session);
  final Session session;

  @override
  Widget build(BuildContext context) {
    final s = session;
    if (s.embedded) {
      return Text(
        s.error ?? (s.running ? '请在游戏中退出' : '离线可玩'),
        style: TextStyle(
          fontSize: 12,
          color: s.error == null ? _muted : const Color(0xffa21e37),
        ),
      );
    }
    final ready = s.running && s.firstScreen && s.bridged;
    final status = [
      if (s.running) 'PID ${s.pid}' else '已关闭',
      if (s.firstScreen) '首帧已显示' else if (s.running) '等待首帧',
      if (s.bridged) '已回调' else if (s.running) '等待回调',
    ];
    return Padding(
      padding: const EdgeInsets.only(top: 4),
      child: Text(
        s.error ?? status.join(' · '),
        style: TextStyle(
          fontSize: 12,
          color: s.error != null
              ? const Color(0xffa21e37)
              : ready
              ? _active
              : _muted,
        ),
      ),
    );
  }
}

class _Actions extends StatelessWidget {
  const _Actions(this.session);
  final Session session;

  @override
  Widget build(BuildContext context) {
    final s = session;
    final label = s.embedded && s.running
        ? '游戏中'
        : s.starting
        ? '启动中'
        : s.running
        ? '显示窗口'
        : s.error != null
        ? '重试'
        : '打开';
    return Wrap(
      spacing: 10,
      runSpacing: 8,
      children: [
        _Action(
          key: ValueKey('open-${s.app.id}'),
          label: '$label ${s.app.title}',
          enabled: !s.starting && !(s.embedded && s.running),
          characters: label.length,
          onTap: s.open,
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(
                label,
                style: TextStyle(
                  fontSize: 14,
                  color: Theme.of(context).colorScheme.primary,
                  fontWeight: FontWeight.w600,
                ),
              ),
              const SizedBox(width: 5),
              Icon(
                s.running
                    ? CupertinoIcons.rectangle_fill_on_rectangle_fill
                    : CupertinoIcons.arrow_up_right,
                size: 16,
                color: Theme.of(context).colorScheme.primary,
              ),
            ],
          ),
        ),
        if (s.running && !s.embedded)
          _Action(
            key: ValueKey('close-${s.app.id}'),
            label: '关闭 ${s.app.title} 窗口',
            onTap: s.close,
            close: true,
            child: const Icon(CupertinoIcons.xmark, size: 18, color: _muted),
          ),
      ],
    );
  }
}

// The package handles touch and glass animation. Supply desktop keyboard
// activation, a visible focus ring and pointer feedback for the same action.
class _Action extends StatefulWidget {
  const _Action({
    super.key,
    required this.label,
    required this.onTap,
    required this.child,
    this.enabled = true,
    this.close = false,
    this.characters = 0,
  });
  final String label;
  final VoidCallback onTap;
  final Widget child;
  final bool enabled;
  final bool close;
  final int characters;

  @override
  State<_Action> createState() => _ActionState();
}

class _ActionState extends State<_Action> {
  bool focused = false;
  bool hovered = false;

  @override
  Widget build(BuildContext context) {
    final height = 24 + MediaQuery.textScalerOf(context).scale(16);
    return FocusableActionDetector(
      enabled: widget.enabled,
      mouseCursor: widget.enabled
          ? SystemMouseCursors.click
          : SystemMouseCursors.basic,
      onShowFocusHighlight: (value) => setState(() => focused = value),
      onShowHoverHighlight: (value) => setState(() => hovered = value),
      actions: {
        ActivateIntent: CallbackAction<ActivateIntent>(
          onInvoke: (_) {
            widget.onTap();
            return null;
          },
        ),
      },
      child: DecoratedBox(
        decoration: ShapeDecoration(
          shape: StadiumBorder(
            side: BorderSide(
              color: focused
                  ? Theme.of(context).colorScheme.primary
                  : Colors.transparent,
              width: 2,
            ),
          ),
        ),
        child: Padding(
          padding: const EdgeInsets.all(3),
          child: GlassButton.custom(
            enabled: widget.enabled,
            label: widget.label,
            shape: LiquidRoundedRectangle(borderRadius: height / 2),
            onTap: widget.onTap,
            useOwnLayer: true,
            settings: LiquidGlassSettings(
              glassColor: widget.close
                  ? hovered
                        ? const Color(0xafffc6ca)
                        : const Color(0x99ffffff)
                  : hovered
                  ? const Color(0xc4aacbff)
                  : const Color(0x99bed7ff),
              blur: 6,
              thickness: 12,
            ),
            width: widget.close
                ? height
                : 64 +
                      MediaQuery.textScalerOf(
                        context,
                      ).scale(14.0 * widget.characters),
            height: height,
            child: ExcludeSemantics(
              child: FittedBox(fit: BoxFit.scaleDown, child: widget.child),
            ),
          ),
        ),
      ),
    );
  }
}
