import 'dart:math' as math;

import '../strings.dart';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:liquid_glass_widgets/liquid_glass_widgets.dart';

bool reducedGlass(BuildContext context) =>
    MediaQuery.highContrastOf(context) ||
    MediaQuery.disableAnimationsOf(context);

class HostExpansionArrow extends StatelessWidget {
  const HostExpansionArrow({super.key});

  @override
  Widget build(BuildContext context) {
    final controller = ExpansibleController.of(context);
    return ListenableBuilder(
      listenable: controller,
      builder: (context, child) => AnimatedRotation(
        turns: controller.isExpanded ? .5 : 0,
        duration: const Duration(milliseconds: 200),
        child: child,
      ),
      child: const Icon(CupertinoIcons.chevron_down, size: 18),
    );
  }
}

class HostPanel extends StatelessWidget {
  const HostPanel({
    super.key,
    required this.child,
    this.padding = EdgeInsets.zero,
    this.shape,
    this.modal = false,
  });
  final Widget child;
  final EdgeInsets padding;
  final LiquidShape? shape;
  final bool modal;

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final body = Material(type: MaterialType.transparency, child: child);
    if (reducedGlass(context)) {
      return Material(
        color: colors.surface,
        borderRadius: BorderRadius.circular(24),
        child: Padding(padding: padding, child: body),
      );
    }
    return GlassContainer.card(
      useOwnLayer: true,
      quality: GlassQuality.standard,
      shape: shape ?? const LiquidRoundedSuperellipse(borderRadius: 24),
      settings: LiquidGlassSettings(
        glassColor: colors.surface.withValues(alpha: modal ? .92 : .58),
        blur: modal ? 16 : 5,
        thickness: 14,
      ),
      padding: padding,
      child: body,
    );
  }
}

class HostAppBar extends StatelessWidget implements PreferredSizeWidget {
  const HostAppBar({
    super.key,
    required this.title,
    this.actions = const [],
    this.backLabel = '返回',
  });
  final Widget title;
  final String backLabel;
  final List<Widget> actions;
  @override
  Size get preferredSize => const Size.fromHeight(60);

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return GlassAppBar(
      toolbarHeight: preferredSize.height,
      centerTitle: true,
      padding: const EdgeInsets.symmetric(horizontal: 16),
      leading: HostPanel(
        shape: const LiquidOval(),
        child: Tooltip(
          message: context.tr(backLabel),
          child: BackButton(color: colors.primary),
        ),
      ),
      title: Semantics(
        header: true,
        child: DefaultTextStyle(
          style: Theme.of(context).textTheme.titleMedium!
              .copyWith(fontWeight: FontWeight.w700),
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
          child: title,
        ),
      ),
      actions: [
        if (actions.isEmpty)
          const SizedBox(width: 48)
        else
          HostPanel(
            child: Row(mainAxisSize: MainAxisSize.min, children: actions),
          ),
      ],
    );
  }
}

const profileWidth = BoxConstraints(maxWidth: 760);
const profileInsets = EdgeInsets.symmetric(horizontal: 18, vertical: 20);
EdgeInsets profileScrollInsets(BuildContext context) => profileInsets.copyWith(
  bottom: profileInsets.bottom + MediaQuery.paddingOf(context).bottom,
);

/// Shared by the profile index and its detail routes.
class ProfileGroup extends StatelessWidget {
  const ProfileGroup(this.items, {super.key, this.leadingIcons = false});
  final List<Widget> items;
  final bool leadingIcons;

  @override
  Widget build(BuildContext context) {
    if (items.isEmpty) return const SizedBox.shrink();
    return Padding(
      padding: const EdgeInsets.only(bottom: 18),
      child: HostPanel(
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            for (var i = 0; i < items.length; i++) ...[
              if (i > 0 &&
                  (leadingIcons ||
                      (items[i] is ListTile && items[i - 1] is ListTile)))
                Divider(
                  height: 1,
                  indent: leadingIcons ? 66 : 18,
                  endIndent: 18,
                  color: Theme.of(context).colorScheme.outline,
                ),
              items[i],
            ],
          ],
        ),
      ),
    );
  }
}

class ProfileList extends StatelessWidget {
  const ProfileList({super.key, required this.children});
  final List<Widget> children;

  @override
  Widget build(BuildContext context) => SafeArea(
    top: false,
    bottom: false,
    child: Align(
      alignment: Alignment.topCenter,
      child: ConstrainedBox(
        constraints: profileWidth,
        child: ListView(
          padding: profileScrollInsets(context),
          children: children,
        ),
      ),
    ),
  );
}

const homeWidth = BoxConstraints(maxWidth: 980);
EdgeInsets homeInsets(BuildContext context) {
  final padding = MediaQuery.paddingOf(context);
  return EdgeInsets.fromLTRB(18, 16 + padding.top, 18, 20 + padding.bottom);
}

bool wideHome(BuildContext context) =>
    MediaQuery.orientationOf(context) == Orientation.landscape;

class HomeSections extends StatelessWidget {
  const HomeSections({
    super.key,
    required this.header,
    required this.first,
    required this.second,
    this.controller,
  });
  final Widget header, first, second;
  final ScrollController? controller;

  @override
  Widget build(BuildContext context) {
    final inset = homeInsets(context);
    if (!wideHome(context)) {
      return ListView(
        controller: controller,
        primary: false,
        padding: inset,
        physics: const AlwaysScrollableScrollPhysics(),
        children: [header, first, const SizedBox(height: 16), second],
      );
    }
    Widget pane(Widget content, bool recent) => Expanded(
      child: ListView(
        key: PageStorageKey(('home-pane', key, recent)),
        controller: recent ? controller : null,
        primary: false,
        physics: const AlwaysScrollableScrollPhysics(),
        padding: EdgeInsets.only(bottom: inset.bottom),
        children: [content],
      ),
    );
    return Padding(
      padding: inset.copyWith(bottom: 0),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          header,
          Expanded(
            child: Row(
              spacing: 16,
              children: [pane(first, false), pane(second, true)],
            ),
          ),
        ],
      ),
    );
  }
}

class HomeCard extends StatefulWidget {
  const HomeCard({
    super.key,
    required this.title,
    required this.icon,
    required this.children,
    this.addLabel,
    this.onAdd,
    this.inset = true,
  });
  final String title;
  final IconData icon;
  final String? addLabel;
  final VoidCallback? onAdd;
  final bool inset;
  final List<Widget> children;

  @override
  State<HomeCard> createState() => _HomeCardState();
}

class _HomeCardState extends State<HomeCard>
    with SingleTickerProviderStateMixin {
  late final wiggle = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 240),
  );
  LocalHistoryEntry? entry;
  bool get editing => entry != null;

  void edit() {
    if (editing) return;
    final history = LocalHistoryEntry(
      impliesAppBarDismissal: false,
      onRemove: () {
        if (!mounted || entry == null) return;
        wiggle.stop();
        setState(() => entry = null);
      },
    );
    ModalRoute.of(context)!.addLocalHistoryEntry(history);
    setState(() => entry = history);
    if (!MediaQuery.disableAnimationsOf(context)) wiggle.repeat();
  }

  void finish() => entry?.remove();

  @override
  void dispose() {
    final history = entry;
    entry = null;
    history?.remove();
    wiggle.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return TapRegion(
      enabled: editing,
      onTapOutside: (_) => finish(),
      child: _ShortcutScope(
        edit: edit,
        finish: finish,
        animation: editing ? wiggle : null,
        child: HostPanel(
          padding: const EdgeInsets.symmetric(vertical: 12),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Padding(
                padding: const EdgeInsets.symmetric(horizontal: 16),
                child: ConstrainedBox(
                  constraints: const BoxConstraints(minHeight: 48),
                  child: Row(
                    children: [
                      CircleAvatar(
                        radius: 18,
                        backgroundColor: colors.primary.withValues(alpha: .09),
                        child: Icon(
                          widget.icon,
                          size: 20,
                          color: colors.primary,
                        ),
                      ),
                      const SizedBox(width: 10),
                      Expanded(
                        child: Semantics(
                          header: true,
                          child: Text(
                            widget.title,
                            style: TextStyle(
                              fontSize: 16,
                              fontWeight: FontWeight.w600,
                              color: colors.onSurface,
                            ),
                          ),
                        ),
                      ),
                      if (editing)
                        TextButton(
                          onPressed: finish,
                          child: Text(context.tr('完成')),
                        )
                      else if (widget.addLabel != null)
                        IconButton.filledTonal(
                          tooltip: widget.addLabel,
                          onPressed: widget.onAdd,
                          style: IconButton.styleFrom(
                            minimumSize: const Size.square(48),
                            shape: const CircleBorder(),
                            backgroundColor: colors.primary.withValues(
                              alpha: .09,
                            ),
                            foregroundColor: colors.primary,
                          ),
                          icon: const Icon(CupertinoIcons.plus),
                        ),
                    ],
                  ),
                ),
              ),
              const SizedBox(height: 8),
              Padding(
                padding: EdgeInsets.symmetric(
                  horizontal: widget.inset ? 16 : 0,
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: widget.children,
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _ShortcutScope extends InheritedWidget {
  const _ShortcutScope({
    required this.edit,
    required this.finish,
    required this.animation,
    required super.child,
  });
  final VoidCallback edit, finish;
  final Animation<double>? animation;
  @override
  bool updateShouldNotify(_ShortcutScope oldWidget) =>
      oldWidget.animation != animation;
}

class HomeShortcuts extends StatelessWidget {
  const HomeShortcuts(this.items, {super.key});
  final List<HomeShortcut> items;

  @override
  Widget build(BuildContext context) {
    if (!wideHome(context)) {
      return SingleChildScrollView(
        scrollDirection: Axis.horizontal,
        child: Row(children: items),
      );
    }
    return Column(
      children: [
        for (final (index, item) in items.indexed) ...[
          if (index > 0) const Divider(height: 1, indent: 68, endIndent: 16),
          item,
        ],
      ],
    );
  }
}

/// The remove target stays still while the icon underneath it moves.
class HomeShortcut extends StatelessWidget {
  const HomeShortcut({
    super.key,
    required this.title,
    required this.icon,
    required this.open,
    this.remove,
    this.options,
    this.subtitle,
    this.trailing,
    this.semantics,
    this.selected = false,
    this.width = 88,
  });

  final String title;
  final String? semantics;
  final Widget icon;
  final Widget? subtitle, trailing;
  final VoidCallback? open, remove, options;
  final bool selected;
  final double width;

  @override
  Widget build(BuildContext context) {
    final group = context.dependOnInheritedWidgetOfExactType<_ShortcutScope>()!;
    final animation = group.animation;
    final editing = animation != null;
    final colors = Theme.of(context).colorScheme;
    Widget image = icon;
    if (animation != null && remove != null) {
      image = Stack(
        clipBehavior: Clip.none,
        children: [
          AnimatedBuilder(
            animation: animation,
            child: icon,
            builder: (_, child) => Transform.rotate(
              angle: MediaQuery.disableAnimationsOf(context)
                  ? 0
                  : .047 *
                        math.sin(
                          animation.value * 2 * math.pi + title.hashCode % 6,
                        ),
              child: child,
            ),
          ),
          Positioned(
            // Leave the centre of the avatar available for role options.
            top: -14,
            right: -14,
            width: 44,
            height: 44,
            child: ClipOval(
              child: IconButton(
                tooltip: context.tr('移除 {0}', [title]),
                padding: EdgeInsets.zero,
                onPressed: () {
                  group.finish();
                  remove!();
                },
                icon: DecoratedBox(
                  decoration: BoxDecoration(
                    shape: BoxShape.circle,
                    color: colors.surfaceContainerHighest,
                    border: Border.all(color: colors.surface, width: 1.5),
                    boxShadow: const [
                      BoxShadow(color: Colors.black26, blurRadius: 4),
                    ],
                  ),
                  child: Padding(
                    padding: const EdgeInsets.all(4),
                    child: Icon(
                      CupertinoIcons.xmark,
                      size: 14,
                      color: colors.onSurface,
                    ),
                  ),
                ),
              ),
            ),
          ),
        ],
      );
    }
    final tap = editing
        ? () {
            group.finish();
            options?.call();
          }
        : open;
    final hold = editing
        ? null
        : remove == null
        ? options
        : group.edit;
    final cell = wideHome(context)
        ? ListTile(
            contentPadding: const EdgeInsets.symmetric(horizontal: 8),
            selected: selected,
            leading: image,
            title: Text(title, maxLines: 2, overflow: TextOverflow.ellipsis),
            subtitle: subtitle,
            trailing: trailing,
            onTap: tap,
            onLongPress: hold,
          )
        : InkWell(
            borderRadius: BorderRadius.circular(16),
            onTap: tap,
            onLongPress: hold,
            child: SizedBox(
              width: width,
              child: Column(
                children: [
                  image,
                  const SizedBox(height: 6),
                  Text(
                    title,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: semantics == null
                        ? null
                        : TextStyle(
                            color: selected ? colors.primary : colors.onSurface,
                            fontWeight: FontWeight.w600,
                            fontSize: 13,
                          ),
                  ),
                ],
              ),
            ),
          );
    if (semantics == null || editing) return cell;
    return Semantics(
      label: semantics,
      button: true,
      selected: selected,
      excludeSemantics: true,
      onTap: tap,
      onLongPress: hold,
      child: cell,
    );
  }
}

class HomeEmpty extends StatelessWidget {
  const HomeEmpty(this.message, {super.key});
  final String message;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 16),
    child: Text(
      message,
      textAlign: TextAlign.center,
      style: TextStyle(
        fontSize: 14,
        fontWeight: FontWeight.w400,
        height: 1.5,
        color: Theme.of(context).colorScheme.onSurfaceVariant,
      ),
    ),
  );
}

class HomeHeader extends StatelessWidget {
  const HomeHeader(
    this.title,
    this.market,
    this.open, {
    super.key,
    this.downloads,
    this.replays,
  });
  final VoidCallback? downloads, replays;
  final String title, market;
  final VoidCallback? open;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.only(bottom: 16),
    child: Row(
      children: [
        Expanded(
          child: Semantics(
            header: true,
            child: Text(
              title,
              style: const TextStyle(fontSize: 28, fontWeight: FontWeight.w700),
            ),
          ),
        ),
        if (replays != null) ...[
          HostPanel(
            shape: const LiquidOval(),
            child: IconButton(
              tooltip: context.tr('对局回放'),
              onPressed: replays,
              color: Theme.of(context).colorScheme.primary,
              icon: const Icon(CupertinoIcons.play_circle),
            ),
          ),
          const SizedBox(width: 8),
        ],
        if (downloads != null) ...[
          HostPanel(
            shape: const LiquidOval(),
            child: IconButton(
              tooltip: context.tr('下载管理'),
              onPressed: downloads,
              color: Theme.of(context).colorScheme.primary,
              icon: const Icon(CupertinoIcons.tray_arrow_down),
            ),
          ),
          const SizedBox(width: 8),
        ],
        if (open != null)
          HostPanel(
            shape: const LiquidOval(),
            child: IconButton(
              tooltip: market,
              onPressed: open,
              color: Theme.of(context).colorScheme.primary,
              icon: const Icon(CupertinoIcons.bag),
            ),
          ),
      ],
    ),
  );
}

Future<bool?> confirmDownloadRemoval(BuildContext context, String title) =>
    confirmRemoval(
      context,
      title: context.tr('移除「{0}」的下载？', [title]),
      message: context.tr('仅移除下载文件，对局和聊天记录将保留。'),
      action: context.tr('移除'),
    );

Future<bool?> confirmRemoval(
  BuildContext context, {
  required String title,
  required String message,
  required String action,
  Widget? extra,
}) => showModalBottomSheet<bool>(
  context: context,
  backgroundColor: Colors.transparent,
  barrierColor: Colors.black45,
  showDragHandle: false,
  isScrollControlled: true,
  useSafeArea: true,
  builder: (sheet) => SafeArea(
    child: Padding(
      padding: const EdgeInsets.all(12),
      child: HostPanel(
        modal: true,
        padding: const EdgeInsets.fromLTRB(20, 24, 20, 12),
        child: SingleChildScrollView(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(
                title,
                textAlign: TextAlign.center,
                style: Theme.of(context).textTheme.titleMedium
                    ?.copyWith(fontWeight: FontWeight.w700),
              ),
              Padding(
                padding: const EdgeInsets.only(top: 8, bottom: 18),
                child: Text(message, textAlign: TextAlign.center),
              ),
              ?extra,
              FilledButton(
                style: FilledButton.styleFrom(
                  minimumSize: const Size(0, 48),
                  backgroundColor: Theme.of(context).colorScheme.error,
                  foregroundColor: Theme.of(context).colorScheme.onError,
                ),
                onPressed: () => Navigator.pop(sheet, true),
                child: Text(action),
              ),
              TextButton(
                onPressed: () => Navigator.pop(sheet, false),
                child: Text(context.tr('取消')),
              ),
            ],
          ),
        ),
      ),
    ),
  ),
);
