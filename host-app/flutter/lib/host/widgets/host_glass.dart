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
  });
  final Widget child;
  final EdgeInsets padding;
  final LiquidShape? shape;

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
        glassColor: colors.surface.withValues(alpha: .58),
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
          style: Theme.of(
            context,
          ).textTheme.titleMedium!.copyWith(fontWeight: FontWeight.w700),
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
    child: Align(
      alignment: Alignment.topCenter,
      child: ConstrainedBox(
        constraints: profileWidth,
        child: ListView(padding: profileInsets, children: children),
      ),
    ),
  );
}

const homeWidth = BoxConstraints(maxWidth: 980);
EdgeInsets homeInsets(BuildContext context) =>
    EdgeInsets.fromLTRB(18, 16, 18, 20 + MediaQuery.paddingOf(context).bottom);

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

class HomeCard extends StatelessWidget {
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
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return HostPanel(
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
                    child: Icon(icon, size: 20, color: colors.primary),
                  ),
                  const SizedBox(width: 10),
                  Expanded(
                    child: Semantics(
                      header: true,
                      child: Text(
                        title,
                        style: TextStyle(
                          fontSize: 16,
                          fontWeight: FontWeight.w600,
                          color: colors.onSurface,
                        ),
                      ),
                    ),
                  ),
                  if (addLabel != null)
                    IconButton.filledTonal(
                      tooltip: addLabel,
                      onPressed: onAdd,
                      style: IconButton.styleFrom(
                        minimumSize: const Size.square(48),
                        shape: const CircleBorder(),
                        backgroundColor: colors.primary.withValues(alpha: .09),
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
            padding: EdgeInsets.symmetric(horizontal: inset ? 16 : 0),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: children,
            ),
          ),
        ],
      ),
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
  });
  final VoidCallback? downloads;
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
    showModalBottomSheet<bool>(
      context: context,
      backgroundColor: Colors.transparent,
      useSafeArea: true,
      builder: (sheet) => SafeArea(
        child: Padding(
          padding: const EdgeInsets.all(12),
          child: HostPanel(
            padding: const EdgeInsets.all(18),
            child: SingleChildScrollView(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text(
                    context.tr('移除「{0}」的下载？', [title]),
                    textAlign: TextAlign.center,
                    style: Theme.of(context).textTheme.titleMedium,
                  ),
                  Padding(
                    padding: EdgeInsets.symmetric(vertical: 12),
                    child: Text(
                      context.tr('仅移除下载文件，对局和聊天记录将保留。'),
                      textAlign: TextAlign.center,
                    ),
                  ),
                  FilledButton(
                    style: FilledButton.styleFrom(
                      backgroundColor: Theme.of(context).colorScheme.error,
                    ),
                    onPressed: () => Navigator.pop(sheet, true),
                    child: Text(context.tr('移除')),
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
