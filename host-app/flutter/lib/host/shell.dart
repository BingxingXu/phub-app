import 'strings.dart';

import 'dart:async';

import 'package:flutter/foundation.dart' show defaultTargetPlatform;
import 'package:flutter/services.dart';
import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:liquid_glass_widgets/liquid_glass_widgets.dart';

import '../artwork.dart';
import '../runner.dart';

import 'package:flutter_riverpod/flutter_riverpod.dart';

import 'services/host_state.dart';
import 'pages/inbox_page.dart';
import 'widgets/host_glass.dart';
import 'pages/android_routes.dart';
import 'pages/android_scanner.dart';
import 'pages/apps_page.dart';
import 'services/channel.dart';
import 'pages/chat_page.dart';
import 'pages/devices_page.dart';
import 'pages/score_controls.dart';
import 'services/runtime_channel.dart';
import 'services/mac_runtime.dart';
import 'pages/profile_page.dart';
import 'pages/profile_route.dart';
import 'pages/store_page.dart';
import 'pages/web_market.dart';

const _tabs = [
  ('聊天', CupertinoIcons.chat_bubble, CupertinoIcons.chat_bubble_fill),
  ('应用', CupertinoIcons.square_grid_2x2, CupertinoIcons.square_grid_2x2_fill),
  ('设备', CupertinoIcons.hifispeaker, CupertinoIcons.hifispeaker_fill),
  ('我的', CupertinoIcons.person, CupertinoIcons.person_fill),
];

class HostShell extends ConsumerStatefulWidget {
  const HostShell({super.key, this.sessions, this.nativeMac = false});
  final List<Session>? sessions;
  final bool nativeMac;
  @override
  ConsumerState<HostShell> createState() => _HostShellState();
}

class _HostShellState extends ConsumerState<HostShell>
    with WidgetsBindingObserver {
  late final b = ref.read(businessProvider);
  late final HostChannel host = widget.sessions == null
      ? HostChannel(confirmMedia: _confirmMedia)
      : widget.nativeMac
      ? MacRuntime(b, widget.sessions!)
      : RuntimeChannel(b, widget.sessions!);
  Future<String?> _confirmMedia(HostEntry entry) async {
    if (!b.supports('mediaConsent')) return null;
    final owner = b.scope;
    final allowed = await showDialog<bool>(
      context: context,
      builder: (dialog) => AlertDialog(
        title: Text(context.tr('允许 {0} 联网并保存本地数据？', [entry.title])),
        content: SingleChildScrollView(
          child: Text(
            '${context.tr('本次窗口可访问以下来源：\n{0}\n\n', [entry.origins.join("\n")])}'
            '${context.tr('登录状态仅在本次窗口有效。关闭窗口、撤销权限或切换账号时会清除登录状态。应用数据保存在本机当前账号下。')}',
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(dialog, false),
            child: Text(context.tr('取消')),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(dialog, true),
            child: Text(context.tr('本次允许')),
          ),
        ],
      ),
    );
    if (!mounted || owner != b.scope) {
      throw PlatformException(code: 'account_changed');
    }
    if (allowed != true) throw PlatformException(code: 'cancelled');
    return owner;
  }

  int get index => ref.read(navigationProvider).tab;
  String? _owner;
  final _refresh = TabRefresh();
  bool _hidden = false;
  int _resumeRequest = 0;

  Future<void> _resume() async {
    final request = ++_resumeRequest;
    final owner = b.scope;
    final visited = ref.read(navigationProvider).visited;
    await b.refresh(refreshChat: false);
    if (!mounted || request != _resumeRequest || owner != b.scope || !b.ready) {
      return;
    }
    _refresh.invalidate(visited);
    _activate(index);
  }

  void _activate(int tab) {
    if (!_refresh.activate(tab)) return;
    if (tab == 0) {
      unawaited(b.refreshChatData());
    } else {
      setState(() {});
    }
  }

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    b.androidRouter = (page, roleId) =>
        openAndroidPage(context, b, host, page, roleId);
    b.showTasks = () {
      if (!mounted) return;
      Navigator.of(context).popUntil((route) => route.isFirst);
      select(1);
    };
    b.addListener(_checkOwner);
  }

  bool _openedCompanionRole = false;

  void _checkOwner() {
    if (!_openedCompanionRole && b.companionRole.isNotEmpty) {
      _openedCompanionRole = true;
      final owner = b.scope;
      final id = b.companionRole;
      WidgetsBinding.instance.addPostFrameCallback((_) async {
        if (!mounted || owner != b.scope) return;
        try {
          await openAndroidPage(context, b, host, 'role.edit', id);
        } finally {
          if (mounted && owner == b.scope) await SystemNavigator.pop();
        }
      });
      _owner = owner;
      return;
    }
    if (b.scope == _owner) return;
    _refresh.reset();
    if (b.signedIn && b.supports('webMarketResume')) {
      final owner = b.scope;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted && b.scope == owner) {
          unawaited(openWebMarket(context, b, host, 'resume'));
        }
      });
    }
    if (_owner != null) {
      final h = host;
      if (h case final ManagedTasks tasks) unawaited(tasks.reset());
      final nextOwner = b.scope;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (!mounted || b.scope != nextOwner) return;
        Navigator.of(context).popUntil((r) => r.isFirst);
        if (b.signedIn && b.supports('scanResume') && b.supports('apps.scan')) {
          unawaited(openAndroidScanner(context, b, host: host, resume: true));
        }
      });
    }
    _owner = b.scope;
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      // A platform activity or system dialog may have restored opaque bars.
      if (defaultTargetPlatform == TargetPlatform.android) {
        unawaited(SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge));
      }
      _hidden = false;
      unawaited(_resume());
    }
    if (state == AppLifecycleState.paused ||
        state == AppLifecycleState.hidden) {
      if (!_hidden) unawaited(b.stopVoice());
      _hidden = true;
      _resumeRequest++;
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    final h = host;
    if (h case final ManagedTasks tasks) tasks.dispose();
    b.androidRouter = null;
    b.showTasks = null;
    b.removeListener(_checkOwner);
    super.dispose();
  }

  void select(int i) {
    if (index == i) return;
    if (index == 0) unawaited(b.stopVoice());
    FocusManager.instance.primaryFocus?.unfocus();
    ref.read(navigationProvider.notifier).select(i);
    _activate(i);
  }

  Future<void> store([bool downloads = false]) async {
    if (!downloads && b.supports('webMarket')) {
      return b.openNativePage('market');
    }
    final scope = b.scope;
    await pushProfilePage<void>(
      context,
      downloads ? 'profile.downloads' : 'profile.store',
      (_) => StorePage(
        business: b,
        downloads: downloads,
        host: host,
        openBundled: (id) =>
            host.open(id, 'market-${DateTime.now().microsecondsSinceEpoch}'),
        active: (id) =>
            host is ManagedTasks && (host as ManagedTasks).running(id),
        scope: scope,
      ),
    );
  }

  Widget _railTab(int i, bool expanded) {
    final (name, outline, filled) = _tabs[i];
    final title = context.tr(name);
    final selected = i == index;
    final color = selected
        ? Theme.of(context).colorScheme.primary
        : Theme.of(context).colorScheme.onSurfaceVariant;
    final icon = Icon(selected ? filled : outline, color: color, size: 23);
    final label = Text(
      title,
      style: TextStyle(
        fontSize: expanded ? 16 : 12,
        color: color,
        fontWeight: selected ? FontWeight.w700 : FontWeight.w500,
      ),
    );
    return Semantics(
      label: title,
      selected: selected,
      button: true,
      excludeSemantics: true,
      onTap: () => select(i),
      child: GlassButton.custom(
        onTap: () => select(i),
        shape: const LiquidRoundedSuperellipse(borderRadius: 24),
        quality: reducedGlass(context)
            ? GlassQuality.minimal
            : GlassQuality.standard,
        useOwnLayer: true,
        height: expanded ? 52 : 66,
        settings: LiquidGlassSettings(
          glassColor: selected
              ? color.withValues(alpha: .16)
              : Colors.transparent,
          thickness: selected ? 14 : 0,
        ),
        child: expanded
            ? Padding(
                padding: const EdgeInsets.symmetric(horizontal: 18),
                child: Row(
                  children: [
                    icon,
                    const SizedBox(width: 14),
                    Flexible(child: label),
                  ],
                ),
              )
            : Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  icon,
                  const SizedBox(height: 2),
                  Flexible(
                    child: FittedBox(fit: BoxFit.scaleDown, child: label),
                  ),
                ],
              ),
      ),
    );
  }

  Widget _navigation(bool rail, bool expanded) {
    if (!rail) {
      final theme = Theme.of(context);
      final colors = theme.colorScheme;
      final reduced = reducedGlass(context);
      return Center(
        heightFactor: 1,
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 460),
          child: Stack(
            children: [
              // The animated indicator paints multiple copies of each label.
              // Expose a single stable target per tab while leaving pointer gestures to the bar.
              ExcludeSemantics(
                child: GlassTabBar.bottom(
                  tabs: [
                    for (final (label, icon, active) in _tabs)
                      GlassTab(
                        label: context.tr(label),
                        icon: Icon(icon),
                        activeIcon: Icon(active),
                      ),
                  ],
                  selectedIndex: index,
                  onTabSelected: select,
                  horizontalPadding: 14,
                  verticalPadding: 9,
                  barHeight: 66,
                  selectedIconColor: colors.primary,
                  selectedLabelColor: colors.primary,
                  unselectedIconColor: colors.onSurfaceVariant,
                  unselectedLabelColor: colors.onSurfaceVariant,
                  // Keep the resting selection neutral. The moving lens uses
                  // the package's refraction and outline-to-filled icon mask.
                  indicatorColor: colors.onSurface.withValues(
                    alpha: reduced ? .14 : .065,
                  ),
                  quality: reduced
                      ? GlassQuality.minimal
                      : GlassQuality.premium,
                  maskingQuality: reduced
                      ? MaskingQuality.off
                      : MaskingQuality.high,
                  // Keep the native lens optics and spring defaults in sync
                  // with the package. Only override them for reduced motion.
                  indicatorLens: reduced
                      ? IndicatorLensOptics.disabled
                      : IndicatorLensOptics.native,
                  magnification: reduced ? 1 : null,
                  indicatorPinchStrength: reduced ? 0 : .4,
                  pressScale: reduced ? 1 : 1.04,
                  settings: LiquidGlassSettings(
                    glassColor: reduced ? colors.surface : Colors.transparent,
                    // Route fades also use this fallback when Impeller can't
                    // sample the backdrop. The default is a pale white fill.
                    platformViewFallbackColor: theme.scaffoldBackgroundColor,
                  ),
                ),
              ),
              Positioned.fill(
                left: 14,
                right: 14,
                top: 9,
                bottom: 9,
                child: Row(
                  children: [
                    for (var i = 0; i < _tabs.length; i++)
                      Expanded(
                        child: Semantics(
                          container: true,
                          button: true,
                          label: context.tr(_tabs[i].$1),
                          selected: index == i,
                          onTap: () => select(i),
                          child: const SizedBox.expand(),
                        ),
                      ),
                  ],
                ),
              ),
            ],
          ),
        ),
      );
    }
    final tabs = SingleChildScrollView(
      child: Column(
        children: [
          const SizedBox(height: 14),
          Row(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              const CustomPaint(painter: PHubMark(), size: Size(32, 34)),
              if (expanded) ...[
                const SizedBox(width: 10),
                const Text(
                  'PHub',
                  style: TextStyle(fontSize: 22, fontWeight: FontWeight.w800),
                ),
              ],
            ],
          ),
          const SizedBox(height: 28),
          for (var i = 0; i < _tabs.length; i++)
            Padding(
              padding: const EdgeInsets.only(bottom: 6),
              child: SizedBox(
                width: double.infinity,
                child: _railTab(i, expanded),
              ),
            ),
        ],
      ),
    );
    final reduced =
        MediaQuery.highContrastOf(context) ||
        MediaQuery.disableAnimationsOf(context);
    final content = Padding(padding: const EdgeInsets.all(7), child: tabs);
    return Padding(
      padding: const EdgeInsets.all(12),
      child: reduced
          ? Material(
              color: Theme.of(context).colorScheme.surface,
              borderRadius: BorderRadius.circular(24),
              child: content,
            )
          : GlassContainer.card(
              useOwnLayer: true,
              settings: LiquidGlassSettings(
                glassColor: Theme.of(context).colorScheme.surface
                    .withValues(alpha: .8),
                thickness: 16,
              ),
              padding: EdgeInsets.zero,
              child: content,
            ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final width = MediaQuery.sizeOf(context).width;
    final platform = Theme.of(context).platform;
    final desktop =
        platform == TargetPlatform.macOS ||
        platform == TargetPlatform.linux ||
        platform == TargetPlatform.windows;
    final rail =
        width >= 600 &&
        (desktop ||
            (MediaQuery.sizeOf(context).shortestSide >= 600 &&
                MediaQuery.orientationOf(context) == Orientation.landscape));
    final expanded =
        rail &&
        width >= 1050 &&
        MediaQuery.textScalerOf(context).scale(16) < 23;
    final nav = ref.watch(navigationProvider);
    ref.watch(
      businessProvider.select(
        (s) => (
          s.scope,
          s.score,
          s.scoreExpanded,
          s.ready ? null : s.error,
          s.supports('permissions'),
          s.supports('market'),
          s.appRevision,
          s.supports('downloads'),
          s.supports('conversations'),
        ),
      ),
    );
    final inbox = b.supports('conversations');
    final back = inbox && nav.detail;
    final media = MediaQuery.of(context);
    final floating =
        !rail && !(index == 0 && back) && media.viewInsets.bottom == 0;
    void closeDetail() {
      unawaited(b.stopVoice());
      FocusManager.instance.primaryFocus?.unfocus();
      ref.read(navigationProvider.notifier).showDetail(false);
    }

    final chat = Consumer(
      builder: (context, ref, _) {
        ref.watch(chatControlsProvider);
        return ChatPage(
          business: b,
          onSettings: () => select(3),
          onBack: back ? closeDetail : null,
        );
      },
    );
    final list = const InboxPage(split: false);

    final body = !b.ready
        ? Center(
            child: b.error == null
                ? const CircularProgressIndicator()
                : FilledButton.icon(
                    icon: const Icon(CupertinoIcons.arrow_clockwise),
                    onPressed: b.refresh,
                    label: Text(context.tr('重新连接宿主')),
                  ),
          )
        : IndexedStack(
            key: ValueKey(b.scope),
            index: index,
            children: [
              if (inbox && !nav.detail) list else SafeArea(child: chat),
              if (nav.visited.contains(1))
                AppsPage(
                  host: host,
                  appRevision: b.appRevision,
                  resumeRevision: _refresh.version(1),
                  business: b,
                  onDownloads: b.supports('downloads')
                      ? () => store(true)
                      : null,
                  embedded: true,
                  canManageGrants: b.supports('permissions'),
                  onStore: b.supports('market') ? () => store() : null,
                )
              else
                const SizedBox.shrink(),
              if (nav.visited.contains(2))
                DevicesPage(business: b, resumeRevision: _refresh.version(2))
              else
                const SizedBox.shrink(),
              if (nav.visited.contains(3))
                Consumer(
                  builder: (context, ref, _) {
                    ref.watch(businessProvider.select((b) => b.stateRevision));
                    return ProfilePage(
                      business: b,
                      store: store,
                      active: index == 3,
                      resumeRevision: _refresh.version(3),
                    );
                  },
                )
              else
                const SizedBox.shrink(),
            ],
          );
    return PopScope(
      canPop: index == 0 && !back,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) {
          if (index != 0) {
            select(0);
          } else if (back) {
            closeDetail();
          }
        }
      },
      child: Scaffold(
        body: GestureDetector(
          onHorizontalDragEnd: back && index == 0
              ? null
              : (details) {
                  final velocity = details.primaryVelocity ?? 0;
                  if (velocity.abs() < 200) return;
                  final direction =
                      Directionality.of(context) == TextDirection.rtl ? -1 : 1;
                  select(
                    (index + (velocity < 0 ? direction : -direction)).clamp(
                      0,
                      _tabs.length - 1,
                    ),
                  );
                },
          // Let lists paint under the system bars. Only fixed controls and
          // the first/last items of each list need vertical safe insets.
          child: SafeArea(
            top: false,
            bottom: false,
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                if (rail && !(index == 0 && back))
                  SizedBox(
                    width: expanded ? 212 : 107,
                    child: SafeArea(child: _navigation(true, expanded)),
                  ),
                Expanded(
                  child: Column(
                    children: [
                      if (b.score != null)
                        SafeArea(
                          bottom: false,
                          child: ScoreControls(
                            key: ValueKey(b.score!['session']),
                            business: b,
                          ),
                        ),
                      Expanded(
                        child: Stack(
                          fit: StackFit.expand,
                          children: [
                            MediaQuery(
                              data: media.copyWith(
                                padding: EdgeInsets.only(
                                  top: b.score == null ? media.padding.top : 0,
                                  bottom:
                                      media.padding.bottom +
                                      (floating ? 84 : 0),
                                ),
                              ),
                              child: body,
                            ),
                            if (floating)
                              Align(
                                alignment: Alignment.bottomCenter,
                                child: SafeArea(
                                  top: false,
                                  child: _navigation(false, false),
                                ),
                              ),
                          ],
                        ),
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
