import '../strings.dart';
import '../services/distribution.dart';
import '../services/service_catalog.dart' show avatarServiceId;
import 'android_device.dart';
import 'service_detail.dart';
import '../widgets/host_glass.dart';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../services/business.dart';
import '../services/refresh_state.dart';
import '../services/host_state.dart';

/// A read-only snapshot. Discovery and control require an explicit tap.
class DevicesPage extends StatefulWidget {
  const DevicesPage({super.key, required this.business, this.resumeRevision});
  final int? resumeRevision;

  final Business business;

  @override
  State<DevicesPage> createState() => _DevicesPageState();
}

class _DevicesPageState extends State<DevicesPage> with WidgetsBindingObserver {
  int _deviceRevision = 0, _serviceRevision = 0;

  @override
  void initState() {
    super.initState();
    if (widget.resumeRevision == null) {
      WidgetsBinding.instance.addObserver(this);
    }
  }

  @override
  void didUpdateWidget(DevicesPage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.resumeRevision != widget.resumeRevision) {
      _deviceRevision++;
    }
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

  Future<void> _importService() async {
    final b = widget.business;
    final scope = b.scope;
    bool active() => mounted && b.scope == scope;
    Future<Map<String, dynamic>> request(
      String action, [
      String? id,
      String? version,
    ]) => b.androidCall('hostManagement', {
      'page': 'serviceCatalog',
      'action': action,
      'id': ?id,
      'version': ?version,
    });
    void notify(String message) {
      if (!active()) return;
      ScaffoldMessenger.of(context)
          .showSnackBar(SnackBar(content: Text(context.tr(message))));
    }

    bool reviewing = false;
    try {
      final row = await b.pickManifest(role: false);
      if (row == null || !active()) return;
      final id = row['serviceId'], version = row['version'];
      if (id is! String ||
          !RegExp(r'^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$')
              .hasMatch(id) ||
          (version != null &&
              (version is! String ||
                  !RegExp(r'^\d+\.\d+\.\d+$').hasMatch(version)))) {
        throw PlatformException(code: 'invalid_service_file');
      }
      if (!b.signedIn) {
        notify('请先登录或重新授权。');
        return;
      }
      // A local manifest selects a published release. Never trust its permissions or executable paths.
      reviewing = true;
      Map offer;
      if (b.usesServiceInventory) {
        var page = await request('catalog');
        while (active() && !(page['items'] as List).any((v) => v['id'] == id)) {
          if (page['more'] != true) {
            throw PlatformException(code: 'service_invalid');
          }
          page = await request('more');
        }
        if (!mounted || !active()) return;
        offer = await request('resolve', id);
      } else {
        offer = await request('resolveMarket', id, version);
      }
      if (!mounted || !active()) return;
      if (offer['serviceId'] != id ||
          (version != null && offer['version'] != version)) {
        throw PlatformException(code: 'service_invalid');
      }
      final ok = await showDialog<bool>(
        context: context,
        builder: (c) => AlertDialog(
          title: Text(c.tr('安装服务')),
          scrollable: true,
          content: Text(
            "${c.tr('将按本地清单下载并安装已验证的服务。')}\n\n${serviceInstallSummary(c, offer)}",
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(c, false),
              child: Text(c.tr('取消')),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(c, true),
              child: Text(c.tr('确认')),
            ),
          ],
        ),
      );
      if (!active() || ok != true) return;
      final result = await request('install', offer['ticket']);
      if (!mounted || !active()) return;
      _refresh();
      notify(context.tr('已安装 v{0}', [result['version']]));
    } catch (e) {
      notify(
        e is PlatformException && e.code == 'invalid_service_file'
            ? businessError(e)
            : deviceError(e),
      );
    } finally {
      if (reviewing && active()) {
        try {
          await request('cancel');
        } on PlatformException {
          /* Account closed. */
        }
      }
    }
  }

  Object? scoreState(Map<String, dynamic>? score) => score == null
      ? null
      : (score['installed'], score['enabled'], score['running']);

  void _refresh() => setState(() {
    _deviceRevision++;
    _serviceRevision++;
  });

  Widget _panels({required TransitionBuilder builder}) {
    if (widget.resumeRevision == null) {
      return ListenableBuilder(listenable: widget.business, builder: builder);
    }
    return Consumer(
      builder: (context, ref, _) {
        ref.watch(
          businessProvider.select(
            (b) => (b.stateRevision, b.serviceRevision, scoreState(b.score)),
          ),
        );
        return builder(context, null);
      },
    );
  }

  @override
  Widget build(BuildContext context) {
    final b = widget.business;
    return _panels(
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
                  ScaffoldMessenger.of(context)
                      .showSnackBar(SnackBar(content: Text(message)));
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
                : (_deviceRevision, b.serviceRevision),
            services: services,
            business: b,
            market: services && market != null ? _importService : null,
            readable: list,
          );
        }

        return Align(
          alignment: Alignment.topCenter,
          child: ConstrainedBox(
            constraints: homeWidth,
            child: RefreshIndicator(
              onRefresh: () async => _refresh(),
              child: HomeSections(
                key: ValueKey(('devices', b.scope)),
                header: HomeHeader(
                  context.tr('设备'),
                  context.tr('服务市场'),
                  market,
                ),
                first: panel(true),
                second: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    panel(false),
                    if (readable)
                      Padding(
                        padding: EdgeInsets.fromLTRB(6, 16, 6, 0),
                        child: Text(
                          context.tr('这里显示上次记录的状态。刷新列表不会搜索附近的设备。'),
                          style: TextStyle(
                            color: Theme.of(context)
                                .colorScheme
                                .onSurfaceVariant,
                            fontSize: 13,
                          ),
                        ),
                      ),
                  ],
                ),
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

  final _cache = PanelSnapshot<List<Map>>();
  Future<({List<Map>? data, Object? error})>? _snapshot;
  Future<({List<Map>? data, Object? error})> _read() =>
      _cache.read(() => widget.business.connectedItems(services));
  bool _opening = false;
  String? _error;
  bool get services => widget.services;
  String get _route => services ? 'services' : 'devices';

  @override
  void initState() {
    super.initState();
    _snapshot = widget.readable ? _read() : null;
  }

  @override
  void didUpdateWidget(_Panel oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.readable && oldWidget.revision != widget.revision) {
      _snapshot = _read();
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
        if (widget.readable) _snapshot = _read();
        _error = previousError == b.error ? null : b.error;
      });
    }
  }

  Future<void> _remove(Map row) async {
    final b = widget.business;
    final owner = b.scope;
    if (_opening || !canRemoveService(b, row)) return;
    final confirmed = await confirmServiceRemoval(context, row);
    if (!mounted || owner != b.scope || confirmed != true || _opening) return;
    setState(() {
      _opening = true;
      _error = null;
    });
    try {
      await b.androidCall('hostManagement', {
        'page': 'services',
        'action': 'uninstall',
        'id': row['id'],
      });
      if (mounted && owner == b.scope) b.marketInstalled('service');
    } catch (e) {
      if (mounted && owner == b.scope) _error = deviceError(e);
    } finally {
      if (mounted) setState(() => _opening = false);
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
      final next = _read();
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
      icon: services
          ? CupertinoIcons.cube_box
          : CupertinoIcons.antenna_radiowaves_left_right,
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
            icon: Icon(CupertinoIcons.arrow_right, size: 18),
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
              icon: const Icon(CupertinoIcons.chart_bar),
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
          FutureBuilder<({List<Map>? data, Object? error})>(
            future: _snapshot,
            builder: (context, snapshot) {
              final error = snapshot.data?.error;
              final rows = snapshot.data?.data;
              Widget? retry;
              if (error != null) {
                retry = Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      context.tr(businessError(error)),
                      style: TextStyle(color: Color(0xff903746)),
                    ),
                    TextButton.icon(
                      icon: Icon(CupertinoIcons.arrow_clockwise),
                      label: Text(context.tr('重试')),
                      onPressed: () {
                        final next = _read();
                        setState(() {
                          _snapshot = next;
                        });
                      },
                    ),
                  ],
                );
              }
              if (rows == null) return retry ?? const LinearProgressIndicator();
              if (rows.isEmpty && retry != null) return retry;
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
              final count = context.tr('共 {0} 台', [rows.length]);
              final status = context.tr('{0} 台已连接', [active]);
              return Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  ?retry,
                  if (!services)
                    _description(complete ? '$count  ·  $status' : count),
                  if (services)
                    HomeShortcuts([
                      for (final row in rows)
                        HomeShortcut(
                          key: ValueKey(row['id'] ?? row),
                          title: _serviceTitle(context, row),
                          icon: _ServiceIcon(row),
                          trailing: const Icon(CupertinoIcons.chevron_forward),
                          open: _opening ? null : () => _detail(row),
                          remove:
                              !_opening &&
                                  canRemoveService(widget.business, row)
                              ? () => _remove(row)
                              : null,
                        ),
                    ])
                  else
                    for (final row in rows) ...[
                      const Divider(color: Color(0x19374a88), height: 16),
                      _Entry(
                        key: ValueKey(row['id'] ?? row),
                        row: row,
                        canManage: available,
                        onManage: _opening ? null : _open,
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

String _serviceTitle(BuildContext context, Map row) {
  if (row['builtIn'] == true) {
    if (row['id'] == 'phub.video') {
      return context.tr('视频服务 · Video Service').split(' · ').first;
    }
    if (row['title'] == 'Live2D · 内置' || row['title'] == 'Live2D · Built in') {
      return 'Live2D';
    }
  }
  return serviceLabel(context, row, 'title');
}

class _ServiceIcon extends StatelessWidget {
  const _ServiceIcon(this.row);
  final Map row;

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final stored = row['storageOnly'] == true;
    final active = !stored && row['connected'] == true;
    final icon = switch (row['id']) {
      'phub.video' => CupertinoIcons.play_rectangle,
      avatarServiceId => CupertinoIcons.smiley_fill,
      _ =>
        row['device'] == true
            ? CupertinoIcons.bluetooth
            : CupertinoIcons.cube_box,
    };
    return Semantics(
      value: stored
          ? context.tr('仅保存服务包')
          : switch (row['connected']) {
              true => context.tr('已启用'),
              false => context.tr('未启用'),
              _ => null,
            },
      child: Container(
        width: 56,
        height: 56,
        decoration: BoxDecoration(
          shape: BoxShape.circle,
          color: active ? colors.primary : colors.surfaceContainerLow,
          border: active ? null : Border.all(color: colors.outline),
        ),
        child: Icon(
          icon,
          size: 27,
          color: active ? colors.onPrimary : colors.onSurfaceVariant,
        ),
      ),
    );
  }
}

/// Switching accounts removes the old rows and their expanded state together.
class _Entry extends StatelessWidget {
  const _Entry({
    super.key,
    required this.row,
    required this.canManage,
    required this.onManage,
  });

  final Map row;
  final bool canManage;
  final VoidCallback? onManage;

  String? _status(BuildContext context) {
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
            backgroundColor: Theme.of(context).colorScheme.primary
                .withValues(alpha: .09),
            child: Icon(
              CupertinoIcons.bluetooth,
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
        if (description.isNotEmpty && status == null)
          Text(description, style: caption),
      ],
    );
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
        trailing: const HostExpansionArrow(),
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
