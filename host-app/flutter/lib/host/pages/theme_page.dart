import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';

import '../palette.dart';
import '../strings.dart';
import '../widgets/host_glass.dart';

class ThemePage extends StatelessWidget {
  const ThemePage({super.key});

  @override
  Widget build(BuildContext context) {
    final palette = PaletteScope.maybeOf(context)!;
    final colors = Theme.of(context).colorScheme;
    Future<void> choose(HostPalette value) async {
      try {
        await palette.select(value);
      } on Exception {
        if (!context.mounted) return;
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text(context.tr('保存失败，请稍后重试'))));
      }
    }

    return Scaffold(
      appBar: HostAppBar(title: Text(context.tr('主题'))),
      body: Semantics(
        identifier: 'profile.theme',
        child: ProfileList(
          children: [
            LayoutBuilder(
              builder: (context, constraints) {
                const gap = 12.0;
                final width = constraints.maxWidth;
                final minWidth = MediaQuery.textScalerOf(context).scale(130);
                final columns = ((width + gap) / (minWidth + gap))
                    .floor()
                    .clamp(1, 3);
                return Wrap(
                  spacing: gap,
                  runSpacing: gap,
                  children: [
                    for (final value in HostPalette.values)
                      if (value != HostPalette.system)
                        SizedBox(
                          width: (width + gap) / columns - gap,
                          child: _Swatch(
                            value,
                            selected: value == palette.current,
                            onTap: () => choose(value),
                          ),
                        ),
                  ],
                );
              },
            ),
            if (palette.hasSystemColor ||
                palette.current == HostPalette.system) ...[
              const SizedBox(height: 18),
              ProfileGroup([
                ListTile(
                  selected: palette.current == HostPalette.system,
                  leading: const Icon(CupertinoIcons.circle_lefthalf_fill),
                  title: Text(context.tr(HostPalette.system.label)),
                  trailing: Icon(
                    palette.current == HostPalette.system
                        ? CupertinoIcons.checkmark_circle_fill
                        : CupertinoIcons.circle,
                    color: palette.current == HostPalette.system
                        ? colors.primary
                        : colors.onSurfaceVariant,
                  ),
                  onTap: () => choose(HostPalette.system),
                ),
              ]),
            ],
          ],
        ),
      ),
    );
  }
}

class _Swatch extends StatelessWidget {
  const _Swatch(this.value, {required this.selected, required this.onTap});
  final HostPalette value;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final deep = Color(value.light!);
    final pale = Color(value.dark!);
    final accent = colors.brightness == Brightness.light ? deep : pale;
    return Semantics(
      selected: selected,
      button: true,
      inMutuallyExclusiveGroup: true,
      child: HostPanel(
        child: InkWell(
          onTap: onTap,
          borderRadius: BorderRadius.circular(24),
          child: Container(
            padding: const EdgeInsets.all(7),
            decoration: BoxDecoration(
              border: Border.all(
                color: selected ? accent : Colors.transparent,
                width: 2,
              ),
              borderRadius: BorderRadius.circular(24),
            ),
            child: Column(
              children: [
                ClipRRect(
                  borderRadius: BorderRadius.circular(16),
                  child: Container(
                    height: 78,
                    decoration: BoxDecoration(
                      gradient: LinearGradient(
                        begin: Alignment.topLeft,
                        end: Alignment.bottomRight,
                        colors: [
                          Color.lerp(pale, Colors.white, .35)!,
                          pale,
                          deep,
                        ],
                      ),
                    ),
                    child: Stack(
                      children: [
                        Positioned(right: 5, top: -15, child: _Lens(deep, 104)),
                        Positioned(
                          left: 10,
                          bottom: -22,
                          child: _Lens(pale, 84),
                        ),
                      ],
                    ),
                  ),
                ),
                Padding(
                  padding: const EdgeInsets.fromLTRB(6, 10, 4, 4),
                  child: Row(
                    children: [
                      Expanded(
                        child: Text(
                          context.tr(value.label),
                          style: TextStyle(
                            fontSize: 15,
                            fontWeight: FontWeight.w600,
                            color: selected ? accent : colors.onSurface,
                          ),
                        ),
                      ),
                      const SizedBox(width: 4),
                      Icon(
                        selected
                            ? CupertinoIcons.checkmark_circle_fill
                            : CupertinoIcons.circle,
                        color: selected ? accent : colors.onSurfaceVariant,
                        size: 21,
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class _Lens extends StatelessWidget {
  const _Lens(this.tint, this.diameter);
  final Color tint;
  final double diameter;

  @override
  Widget build(BuildContext context) => Container(
    height: diameter,
    width: diameter,
    decoration: BoxDecoration(
      shape: BoxShape.circle,
      border: Border.all(color: Colors.white54),
      gradient: RadialGradient(
        center: const Alignment(-.38, -.46),
        radius: .78,
        colors: [
          Colors.white70,
          tint.withValues(alpha: .35),
          tint.withValues(alpha: .77),
          Colors.white38,
        ],
        stops: const [0, .33, .81, 1],
      ),
    ),
  );
}
