import '../strings.dart';
import '../services/distribution.dart';
import 'android_device.dart';
import 'service_detail.dart';
import '../widgets/host_glass.dart';
import 'package:flutter/material.dart';

import '../services/business.dart';

/// A read-only snapshot. Discovery and control require an explicit tap.
class DevicesPage extends StatefulWidget {
  const DevicesPage({super.key, required this.business});

  final Business business;

  @override
  State<DevicesPage> createState() => _DevicesPageState();
}

class _DevicesPageState extends State<DevicesPage> with WidgetsBindingObserver {
  int _deviceRevision = 0, _serviceRevision = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      setState(() => _deviceRevision++);
    }
  }

  Object? scoreState(Map<String, dynamic>? score) => score == null
      ? null
      : (score['installed'], score['enabled'], score['running']);

  void _refresh() => setState(() {
    _deviceRevision++;
    _serviceRevision++;
  });

  @override
  Widget build(BuildContext context) {
    final b = widget.business;
    return ListenableBuilder(
      listenable: b,
      builder: (context, _) {
        final readable = b.supports('deviceList') || b.supports('serviceList');
        // Local inventory can be available without a configured market.
        // Older hosts use the same services capability for both routes.
        final catalog = b.usesServiceInventory
            ? b.supports('serviceCatalog') &&
                  (b.signedIn || b.supports('login'))
            : b.supports('services');
        final VoidCallback? market =
            b.supports('webMarket') && b.supports('services')
            ? () => b.openNativePage('services')
            : catalog
            ? () async {
                if (!b.signedIn && b.supports('login')) {
                  await b.account('login');
                  return;
                }
                if (!context.mounted) return;
                final message = await Navigator.push<String>(
                  context,
                  MaterialPageRoute(builder: (_) => AndroidDevicePage(b)),
                );
                if (!context.mounted) return;
                if (message != null) {
                  ScaffoldMessenger.of(
                    context,
                  ).showSnackBar(SnackBar(content: Text(message)));
                  setState(() => _serviceRevision++);
                }
              }
            : null;
        Widget panel(bool services) {
          final list = b.supports(services ? 'serviceList' : 'deviceList');
          return _Panel(
            key: ValueKey((b.scope, services, list)),
            revision: services
                ? (_serviceRevision, b.serviceRevision, scoreState(b.score))
                : _deviceRevision,
            services: services,
            business: b,
            market: services ? market : null,
            readable: list,
          );
        }

        return Align(
          alignment: Alignment.topCenter,
          child: ConstrainedBox(
            constraints: homeWidth,
            child: RefreshIndicator(
              onRefresh: () async => _refresh(),
              child: ListView(
                key: ValueKey(('devices', b.scope)),
                primary: false,
                physics: const AlwaysScrollableScrollPhysics(),
                padding: homeInsets(context),
                children: [
                  HomeHeader(context.tr('设备'), context.tr('服务市场'), market),
                  HomeSections(first: panel(true), second: panel(false)),
                  if (readable)
                    Padding(
                      padding: EdgeInsets.fromLTRB(6, 16, 6, 0),
                      child: Text(
                        context.tr('这里显示上次记录的状态。刷新列表不会搜索附近的设备。'),
                        style: TextStyle(
                          color: Theme.of(context).colorScheme.onSurfaceVariant,
                          fontSize: 13,
                        ),
                      ),
                    ),
                ],
              ),
            ),
          ),
        );
      },
    );
  }
}

class _Panel extends StatefulWidget {
  const _Panel({
    super.key,
    required this.business,
    required this.services,
    required this.market,
    required this.readable,
    required this.revision,
  });
  final Business business;
  final VoidCallback? market;
  final bool services, readable;
  final Object revision;

  @override
  State<_Panel> createState() => _PanelState();
}

class _PanelState extends State<_Panel> with AutomaticKeepAliveClientMixin {
  // Keep offscreen rows on phones. A scope or capability change replaces the
  // panel, while a new future in the same panel keeps the last rows visible.
  @override
  bool get wantKeepAlive => true;

  Future<List<Map>>? _snapshot;
  bool _opening = false;
  String? _error;
  bool get services => widget.services;
  String get _route => services ? 'services' : 'devices';

  @override
  void initState() {
    super.initState();
    _snapshot = widget.readable
        ? widget.business.connectedItems(services)
        : null;
  }

  @override
  void didUpdateWidget(_Panel oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.readable && oldWidget.revision != widget.revision) {
      _snapshot = widget.business.connectedItems(services);
    }
  }

  Future<void> _open() async {
    final b = widget.business;
    if (_opening || !b.supports(_route)) return;
    setState(() {
      _opening = true;
      _error = null;
    });
    final owner = b.scope;
    final previousError = b.error;
    await b.nativePage(_route);
    if (mounted && b.scope == owner) {
      setState(() {
        _opening = false;
        if (widget.readable) _snapshot = b.connectedItems(services);
        _error = previousError == b.error ? null : b.error;
      });
    }
  }

  Future<void> _detail(Map row) async {
    final b = widget.business;
    final owner = b.scope;
    final changed = await Navigator.of(context).push<bool>(
      MaterialPageRoute(
        settings: const RouteSettings(name: 'service.detail'),
        builder: (_) => ServiceDetailPage(b, row),
      ),
    );
    if (changed == true && mounted && owner == b.scope) {
      final next = b.connectedItems(true);
      setState(() {
        _snapshot = next;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    super.build(context);
    final available = widget.business.supports(_route);
    final bookmarks = !services && widget.business.supports('bleSession');
    final color = Theme.of(context).colorScheme.primary;
    return HomeCard(
      title: widget.readable
          ? (services
                ? context.tr('已安装的服务')
                : bookmarks
                ? context.tr('已记住的设备')
                : context.tr('已配对的设备'))
          : (services ? context.tr('小程序服务') : context.tr('蓝牙设备')),
      icon: services ? Icons.extension_outlined : Icons.devices_other_rounded,
      addLabel: widget.market == null ? null : context.tr('添加服务'),
      onAdd: widget.market,
      children: [
        if (available && (!services || !widget.readable)) ...[
          OutlinedButton.icon(
            style: OutlinedButton.styleFrom(
              foregroundColor: color,
              side: BorderSide(color: color.withValues(alpha: .24)),
              minimumSize: const Size(48, 48),
            ),
            icon: Icon(Icons.arrow_forward_rounded, size: 18),
            iconAlignment: IconAlignment.end,
            label: Text(services ? context.tr('管理服务') : context.tr('管理设备')),
            onPressed: _opening ? null : _open,
          ),
        ],
        if (services && widget.business.supports('serviceDemo'))
          ServiceDemoButton(widget.business),
        if (services && widget.business.supports('scoreSession'))
          for (final service in ServicePresentation.choices)
            TextButton.icon(
              icon: const Icon(Icons.scoreboard_outlined),
              label: Text(
                context.tr('打开内置{0}', [
                  service.localized(
                        Localizations.localeOf(context).languageCode == 'en',
                      )['title'] ??
                      context.tr('服务'),
                ]),
              ),
              onPressed: () async {
                try {
                  await widget.business.scoreAction(
                    'open',
                    serviceId: service.fields['id'] as String?,
                  );
                } catch (e) {
                  if (mounted) setState(() => _error = deviceError(e));
                }
              },
            ),
        if (_error != null)
          Semantics(
            liveRegion: true,
            child: Text(
              context.tr(_error!),
              style: TextStyle(color: Color(0xff903746)),
            ),
          ),
        if (available && (!services || !widget.readable))
          const SizedBox(height: 8),
        if (_snapshot != null)
          FutureBuilder<List<Map>>(
            future: _snapshot,
            builder: (context, snapshot) {
              if (snapshot.hasError) {
                return Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      context.tr(businessError(snapshot.error!)),
                      style: TextStyle(color: Color(0xff903746)),
                    ),
                    TextButton.icon(
                      icon: Icon(Icons.refresh_rounded),
                      label: Text(context.tr('重试')),
                      onPressed: () {
                        final next = widget.business.connectedItems(services);
                        setState(() {
                          _snapshot = next;
                        });
                      },
                    ),
                  ],
                );
              }
              final rows = snapshot.data;
              if (rows == null) return const LinearProgressIndicator();
              if (rows.isEmpty) {
                return HomeEmpty(
                  services
                      ? context.tr('暂无已安装的服务。')
                      : bookmarks
                      ? context.tr('还没有记住的设备。')
                      : context.tr('还没有配对的设备。'),
                );
              }
              final active = rows
                  .where((row) => row['connected'] == true)
                  .length;
              final complete = rows.every((row) => row['connected'] is bool);
              final count = services
                  ? context.tr('共 {0} 项', [rows.length])
                  : context.tr('共 {0} 台', [rows.length]);
              final status = services
                  ? context.tr('{0} 项已启用', [active])
                  : context.tr('{0} 台已连接', [active]);
              return Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  _description(complete ? '$count  ·  $status' : count),
                  for (final row in rows) ...[
                    const Divider(color: Color(0x19374a88), height: 16),
                    _Entry(
                      key: ValueKey(row['id'] ?? row),
                      row: row,
                      services: services,
                      canManage: available,
                      onManage: services
                          ? () => _detail(row)
                          : _opening
                          ? null
                          : _open,
                    ),
                  ],
                ],
              );
            },
          )
        else if (!available)
          HomeEmpty(
            services
                ? context.tr('当前平台暂不支持管理服务。')
                : context.tr('当前平台暂不支持管理设备。'),
          )
        else
          HomeEmpty(
            services
                ? context.tr('查看已安装的服务和授权。')
                : context.tr('打开蓝牙面板后，可手动扫描并连接附近设备。'),
          ),
      ],
    );
  }

  Widget _description(String text) => Text(
    text,
    style: TextStyle(
      fontSize: 14,
      color: Theme.of(context).colorScheme.onSurfaceVariant,
      height: 1.5,
    ),
  );
}

/// Switching accounts removes the old rows and their expanded state together.
class _Entry extends StatelessWidget {
  const _Entry({
    super.key,
    required this.row,
    required this.services,
    required this.canManage,
    required this.onManage,
  });

  final Map row;
  final bool services, canManage;
  final VoidCallback? onManage;

  String? _status(BuildContext context) {
    if (services) {
      if (row['storageOnly'] == true) return context.tr('仅保存服务包');
      return switch (row['connected']) {
        true => context.tr('已启用'),
        false => context.tr('未启用'),
        _ => null,
      };
    }
    return switch (row['connectionState']) {
      'connected' => context.tr('已连接'),
      'connecting' => context.tr('正在连接'),
      'disconnecting' => context.tr('正在断开'),
      'disconnected' => context.tr('未连接'),
      'failed' => context.tr('连接失败'),
      _ when row['connected'] == true => context.tr('已连接'),
      // Older native bridges describe transient states in the localized subtitle.
      _ when row['description'] is String && row['description'] != '' => null,
      _ when row['connected'] == false => context.tr('未连接'),
      _ => null,
    };
  }

  @override
  Widget build(BuildContext context) {
    final title = serviceLabel(context, row, 'title');
    final description = serviceLabel(context, row, 'description');
    final status = _status(context);
    final version = row['version'];
    final summary = services && version is String ? 'v$version' : description;
    final large = MediaQuery.textScalerOf(context).scale(16) > 20;
    final color = row['connectionState'] == 'failed'
        ? Theme.of(context).colorScheme.error
        : row['connected'] == true
        ? Theme.of(context).brightness == Brightness.dark
              ? const Color(0xff77d7ba)
              : const Color(0xff006149)
        : Theme.of(context).colorScheme.onSurfaceVariant;
    final caption = TextStyle(
      fontSize: 14,
      color: Theme.of(context).colorScheme.onSurfaceVariant,
      height: 1.5,
    );
    final leading = large
        ? null
        : CircleAvatar(
            radius: 19,
            backgroundColor: Theme.of(
              context,
            ).colorScheme.primary.withValues(alpha: .09),
            child: services && title.isNotEmpty
                ? Text(
                    title.characters.first,
                    style: TextStyle(
                      color: Theme.of(context).colorScheme.primary,
                      fontWeight: FontWeight.w600,
                    ),
                  )
                : Icon(
                    Icons.bluetooth_rounded,
                    size: 22,
                    color: Theme.of(context).colorScheme.primary,
                  ),
          );
    final heading = Text(
      title,
      style: TextStyle(
        color: Theme.of(context).colorScheme.onSurface,
        fontSize: 16,
        fontWeight: FontWeight.w600,
      ),
    );
    final subtitle = Wrap(
      spacing: 10,
      runSpacing: 3,
      children: [
        if (status != null) Text(status, style: caption.copyWith(color: color)),
        if (summary.isNotEmpty && (services || status == null))
          Text(summary, style: caption),
      ],
    );
    if (services) {
      return ListTile(
        contentPadding: EdgeInsets.zero,
        leading: leading,
        title: heading,
        subtitle: subtitle,
        trailing: const Icon(Icons.chevron_right_rounded),
        onTap: onManage,
      );
    }
    final details = <Widget>[
      if (status != null &&
          description.isNotEmpty &&
          row['connectionState'] == null)
        Text(description, style: caption),
      if (row['linkedService'] case String service)
        Text(context.tr('关联服务 · {0}', [service]), style: caption)
      else if (row['hasLinkedService'] == false)
        Text(context.tr('未绑定 MiniService'), style: caption),
      if (row['addressMissing'] == true)
        Text(
          context.tr('本机缺少蓝牙地址，请重新添加设备。'),
          style: TextStyle(color: Color(0xff903746)),
        ),
      if (canManage)
        Align(
          alignment: Alignment.centerLeft,
          child: TextButton(
            onPressed: onManage,
            child: Text(context.tr('前往设备管理')),
          ),
        ),
    ];
    return Material(
      type: MaterialType.transparency,
      child: ExpansionTile(
        enabled: details.isNotEmpty,
        showTrailingIcon: details.isNotEmpty,
        tilePadding: EdgeInsets.zero,
        childrenPadding: const EdgeInsets.only(bottom: 6),
        expandedCrossAxisAlignment: CrossAxisAlignment.stretch,
        shape: const Border(),
        collapsedShape: const Border(),
        leading: leading,
        title: heading,
        subtitle: subtitle,
        children: details,
      ),
    );
  }
}
