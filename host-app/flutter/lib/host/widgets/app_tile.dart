import 'package:cached_network_image_ce/cached_network_image.dart';
import '../strings.dart';
import 'package:flutter/material.dart';

import '../../artwork.dart' show AppIcon;
import '../../runner.dart' show MiniApp;
import '../services/channel.dart';
import '../services/market_icon_cache.dart';
import '../services/session.dart';

const ink = Color(0xff16203d);
const secondary = Color(0xff4c5975);
const activeColor = Color(0xff006149);

String commandError(String? code) => switch (code) {
  'stale_session' => '应用状态已变化，请重试',
  'stale_entry' || 'account_changed' => '账号或应用列表已更新，请重新选择',
  'not_authorized' || 'unauthorized' => '没有权限打开此应用',
  'webview2_missing' => '请安装 Microsoft Edge WebView2 运行时后重试',
  'unavailable' || 'unsupported' => '当前设备不支持此应用',
  'game_busy' => '请先关闭当前游戏窗口，再恢复选中的对局',
  'slots_full' => '运行名额已满，请先关闭一个应用',
  _ => '操作未完成，请重试',
};

class AppTile extends StatelessWidget {
  const AppTile({
    super.key,
    required this.entry,
    required this.session,
    required this.pending,
    required this.onOpen,
    required this.onClose,
    this.iconUrl,
  });
  final String? iconUrl;
  final HostEntry entry;
  final HostSession? session;
  final bool pending;
  final VoidCallback onOpen, onClose;

  @override
  Widget build(BuildContext context) {
    final state = session?.state;
    final active = state != null && !state.terminal;
    final running =
        state == SessionState.ready || state == SessionState.background;
    final busy = pending || (active && !running);
    final failure =
        state == SessionState.failed && session?.errorCode != 'cancelled';
    final current = active ? session?.capabilities : null;
    final blocked = entry.capabilities.message(
      necessary: true,
      session: current,
      translate: context.tr,
    );
    final fallback = entry.capabilities.message(
      necessary: false,
      session: current,
      translate: context.tr,
    );
    final canOpen = entry.available && blocked == null;
    final reason = !entry.available
        ? entry.reason ?? context.tr('暂不可用')
        : blocked ??
              (failure ? context.tr(commandError(session?.errorCode)) : null);
    final action = switch (state) {
      SessionState.opening => context.tr('启动中'),
      SessionState.closing => context.tr('关闭中'),
      SessionState.ready || SessionState.background => context.tr('继续'),
      _ => failure ? context.tr('重试') : context.tr('打开'),
    };
    final runtime = switch (entry.runtime) {
      'lynx' => 'Lynx',
      'webview' || 'web' => 'WebView',
      'phaser' => 'Phaser',
      'godot' => 'Godot',
      _ => entry.runtime,
    };
    final description = entry.description.startsWith('$runtime · ')
        ? entry.description.substring(runtime.length + 3)
        : entry.description;
    final info = Row(
      children: [
        EntryIcon(entry, iconUrl: iconUrl),
        const SizedBox(width: 14),
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Semantics(
                container: true,
                child: Text(
                  entry.title,
                  style: const TextStyle(
                    fontSize: 18,
                    fontWeight: FontWeight.w600,
                    color: ink,
                  ),
                ),
              ),
              const SizedBox(height: 4),
              Text(
                [
                  runtime,
                  if (running)
                    context.tr('运行中')
                  else if (description.isNotEmpty && description != runtime)
                    description,
                ].join(' · '),
                style: TextStyle(
                  fontSize: 14,
                  color: active ? activeColor : secondary,
                ),
              ),
              if (reason == null && fallback != null)
                Text(
                  fallback,
                  style: const TextStyle(color: secondary, fontSize: 14),
                ),
              if (reason != null)
                Text(
                  reason,
                  style: const TextStyle(
                    color: Color(0xff9f1d37),
                    fontSize: 14,
                  ),
                ),
            ],
          ),
        ),
      ],
    );
    final controls = Wrap(
      spacing: 8,
      runSpacing: 4,
      children: [
        if (canOpen)
          FilledButton(
            style: FilledButton.styleFrom(
              backgroundColor: active ? activeColor : const Color(0xff344ccb),
              foregroundColor: Colors.white,
              minimumSize: const Size(88, 48),
              textStyle: Theme.of(context).textTheme.labelLarge?.copyWith(
                fontSize: 16,
                fontWeight: FontWeight.w600,
              ),
            ),
            onPressed: busy ? null : onOpen,
            child: Text(action, semanticsLabel: '$action ${entry.title}'),
          ),
        if (active)
          IconButton.filledTonal(
            tooltip: context.tr('关闭 {0}', [entry.title]),
            icon: Icon(
              Icons.close_rounded,
              semanticLabel: context.tr('关闭 {0}', [entry.title]),
            ),
            onPressed: busy ? null : onClose,
            constraints: const BoxConstraints.tightFor(width: 48, height: 48),
          ),
      ],
    );
    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 18),
      child: Column(
        children: [
          const Divider(color: Color(0x241e3163), height: 1, thickness: 1),
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 18),
            child: LayoutBuilder(
              builder: (context, size) {
                final stacked =
                    size.maxWidth < (active ? 384 : 252) ||
                    MediaQuery.textScalerOf(context).scale(16) > 20;
                if (stacked) {
                  return Column(
                    crossAxisAlignment: CrossAxisAlignment.end,
                    children: [
                      info,
                      if (canOpen || active) ...[
                        const SizedBox(height: 12),
                        controls,
                      ],
                    ],
                  );
                }
                return Row(
                  children: [
                    Expanded(child: info),
                    const SizedBox(width: 12),
                    controls,
                  ],
                );
              },
            ),
          ),
        ],
      ),
    );
  }
}

class EntryIcon extends StatelessWidget {
  const EntryIcon(this.entry, {super.key, this.iconUrl});
  final String? iconUrl;
  final HostEntry entry;

  @override
  Widget build(BuildContext context) {
    final builtIn = MiniApp.values
        .where((a) => a.id == entry.id && a.id == entry.icon)
        .firstOrNull;
    if (builtIn != null) {
      return SizedBox.square(
        dimension: 58,
        child: ClipRSuperellipse(
          borderRadius: BorderRadius.circular(16),
          child: MarketIcon(iconUrl, AppIcon(builtIn)),
        ),
      );
    }
    final (symbol, top, bottom) = switch (entry.runtime) {
      'godot' => (Icons.view_in_ar_rounded, 0xff39beed, 0xff1554b2),
      'phaser' => (Icons.star_rounded, 0xffffbd49, 0xffe55527),
      'webview' || 'web' => (Icons.public_rounded, 0xff15c9b7, 0xff007770),
      'lynx' => (Icons.bolt_rounded, 0xffab83ff, 0xff5538d3),
      _ => (Icons.apps_rounded, 0xff7b98ba, 0xff3b567b),
    };
    final fallback = Icon(symbol, color: Colors.white, size: 36);
    return ExcludeSemantics(
      child: ClipRSuperellipse(
        borderRadius: BorderRadius.circular(16),
        child: Container(
          width: 58,
          height: 58,
          decoration: BoxDecoration(
            gradient: LinearGradient(
              begin: Alignment.topLeft,
              end: Alignment.bottomRight,
              colors: [Color(top), Color(bottom)],
            ),
          ),
          child: MarketIcon(iconUrl, fallback),
        ),
      ),
    );
  }
}

class MarketIcon extends StatelessWidget {
  const MarketIcon(this.url, this.fallback, {super.key, this.cover = false});
  final bool cover;
  final String? url;
  final Widget fallback;
  @override
  Widget build(BuildContext context) {
    final uri = Uri.tryParse(url ?? '');
    if (uri == null ||
        uri.scheme != 'https' ||
        uri.host.isEmpty ||
        !uri.path.startsWith(cover ? '/market-covers/' : '/market-icons/')) {
      return fallback;
    }
    return Image(
      image: ResizeImage(
        CachedNetworkImageProvider(
          uri.toString(),
          cacheManager: marketIconCache,
        ),
        width: 192,
      ),
      fit: BoxFit.cover,
      gaplessPlayback: true,
      errorBuilder: (_, _, _) => fallback,
    );
  }
}
