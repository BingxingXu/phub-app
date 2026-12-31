import '../strings.dart';
import '../widgets/host_glass.dart';

import 'dart:async';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter/foundation.dart' show mapEquals;
import 'package:liquid_glass_widgets/liquid_glass_widgets.dart';

import '../../artwork.dart' show PHubMark, Wallpaper;
import '../services/business.dart';
import '../services/channel.dart';
import '../services/local_apps.dart';
import '../services/session.dart';
import '../services/refresh_state.dart';
import '../widgets/app_tile.dart';
import 'grants_page.dart';
import 'app_install.dart';

class AppsPage extends StatefulWidget {
  const AppsPage({
    super.key,
    this.host = const HostChannel(),
    this.business,
    this.onStore,
    this.appRevision = 0,
    this.resumeRevision,
    this.onDownloads,
    this.canManageGrants = true,
    this.embedded = false,
  });
  final HostChannel host;
  final int appRevision;
  final int? resumeRevision;
  final Business? business;
  final Future<void> Function()? onStore, onDownloads;
  final bool canManageGrants, embedded;

  @override
  State<AppsPage> createState() => _AppsPageState();
}

class _AppsPageState extends State<AppsPage> with WidgetsBindingObserver {
  final _sessions = Sessions();
  final _pending = <String>{};
  final _scroll = ScrollController();
  StreamSubscription<HostSession>? _events;
  List<HostEntry>? _entries;
  final _recent = RecentApps();
  bool _fetching = false;
  Map<String, String?> _icons = const {};
  String? _iconUrl(HostEntry entry) =>
      _icons[_supports('entryIcons') ? entry.id : entry.downloadId];
  EntryIcon _icon(HostEntry entry) =>
      EntryIcon(entry, iconUrl: _iconUrl(entry));

  Future<void> _loadIcons(int revision, {bool refresh = false}) async {
    try {
      final icons = await widget.business!.installedIcons(refresh);
      if (!mounted || revision != _revision) return;
      if (!mapEquals(_icons, icons)) setState(() => _icons = icons);
    } catch (_) {
      // A directory outage must not prevent opening an installed app.
    }
  }

  Future<void> _next() async {
    if (_loading || _fetching || !_recent.more) return;
    if (_stored) {
      setState(_recent.reveal);
      return;
    }
    final revision = _revision;
    setState(() => _fetching = true);
    try {
      final rows = await widget.host.recent(
        offset: _recent.rows.length,
        limit: RecentApps.pageSize + 1,
      );
      if (!mounted || revision != _revision) return;
      setState(() {
        _recent.append(rows);
        _historyFailed = false;
      });
    } catch (_) {
      if (mounted && revision == _revision) {
        setState(() => _historyFailed = true);
      }
    } finally {
      if (mounted && revision == _revision) setState(() => _fetching = false);
    }
  }

  bool _historyFailed = false;
  bool get _stored => _supports('storedVisits');
  int _historyRevision = 0;
  bool get _feed =>
      (_stored || widget.embedded) &&
      _supports('apps.home') &&
      !_supports('sessionRecents');
  String? _error;
  var _revision = 0;
  var _request = 0;
  bool _loading = true;
  bool _navigating = false;
  int _grantCount = 0;
  int _grantRevision = 0;

  Future<void> _readGrants() async {
    if (!widget.embedded ||
        !widget.canManageGrants ||
        !_supports('permissions')) {
      return;
    }
    final revision = ++_grantRevision;
    try {
      final count = (await widget.host.grants()).length;
      if (mounted && revision == _grantRevision && count != _grantCount) {
        setState(() => _grantCount = count);
      }
    } catch (_) {
      // A failed permission lookup must not affect the application catalog.
    }
  }

  Future<void> _openGrants() async {
    final route = MaterialPageRoute<void>(
      builder: (_) => GrantsPage(host: widget.host),
    );
    await Navigator.of(context).push(route);
    await route.completed;
    if (!mounted) return;
    if (widget.embedded) {
      await _readGrants();
    } else {
      await _refresh();
    }
  }

  bool _supports(String page) => widget.business?.supports(page) == true;

  Future<void> _visit(Future<void> Function() open) async {
    if (_navigating) return;
    final scope = widget.business?.scope;
    setState(() => _navigating = true);
    try {
      await open();
    } catch (error) {
      if (!mounted || widget.business?.scope != scope) return;
      if (error is! PlatformException || error.code != 'cancelled') {
        ScaffoldMessenger.of(context)
          ..hideCurrentSnackBar()
          ..showSnackBar(
            SnackBar(content: Text(context.tr(businessError(error)))),
          );
      }
    } finally {
      if (mounted) {
        setState(() => _navigating = false);
        if (widget.business?.scope == scope) await _refresh();
      }
    }
  }

  Future<void> _native(String page) async {
    final business = widget.business;
    if (business == null || !business.supports(page)) return;
    await _visit(() => business.openNativePage(page));
  }

  @override
  void initState() {
    super.initState();
    if (widget.resumeRevision == null) {
      WidgetsBinding.instance.addObserver(this);
    }
    _refresh();
  }

  @override
  void didUpdateWidget(AppsPage oldWidget) {
    super.didUpdateWidget(oldWidget);
    // A download can start from the role or device tab in the shared market.
    if (!_navigating &&
        (oldWidget.appRevision != widget.appRevision ||
            oldWidget.resumeRevision != widget.resumeRevision)) {
      unawaited(_refresh());
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) _refresh();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _events?.cancel();
    _scroll.dispose();
    super.dispose();
  }

  void _disconnected() {
    if (!mounted) return;
    _events?.cancel();
    _events = null;
    setState(() => _error = '应用状态已断开，请刷新');
  }

  Future<void> _refreshVisits({bool reset = false}) async {
    if (!_stored || !_feed || !mounted) return;
    final revision = ++_historyRevision;
    try {
      final rows = await widget.business!.visits();
      if (!mounted || revision != _historyRevision) return;
      setState(() {
        _recent.replace(rows, stored: true, reset: reset);
        _historyFailed = false;
      });
    } catch (_) {
      if (mounted && revision == _historyRevision) {
        setState(() => _historyFailed = true);
      }
    }
  }

  Future<void> _refresh({bool reset = false}) async {
    final revision = ++_revision;
    _historyRevision++;
    unawaited(_readGrants());
    setState(() {
      _loading = true;
      _fetching = false;
      _error = null;
    });
    try {
      _events ??= widget.host.events.listen(
        (event) {
          if (mounted && _sessions.merge(event)) {
            setState(() {});
            if (_stored &&
                (event.state == SessionState.ready || event.state.terminal)) {
              unawaited(_refreshVisits());
            }
          }
        },
        onError: (Object _) => _disconnected(),
        onDone: _disconnected,
      );
      final (native, snapshot) = await (
        widget.host.catalog(),
        widget.host.snapshot(),
      ).wait;
      if (!mounted || revision != _revision) return;
      final local =
          await widget.business?.localEntries() ?? const <LocalEntry>[];
      if (!mounted || revision != _revision) return;
      final entries = <HostEntry>[...local, ...native];
      if (_supports('installedIcons') &&
          (_supports('entryIcons') ||
              native.any((e) => e.downloadId != null))) {
        // Resolve the local index before painting the first app tiles.
        await _loadIcons(revision);
        if (!mounted || revision != _revision) return;
        unawaited(_loadIcons(revision, refresh: true));
      }
      var history = const <RecentGame>[];
      var failed = false;
      if (_stored) {
        await _refreshVisits(reset: reset);
      } else if (_feed) {
        try {
          history = await _recent.reload(
            widget.host,
            reset: reset,
            current: () => mounted && revision == _revision,
          );
        } catch (_) {
          failed = true;
        }
      }
      if (!mounted || revision != _revision) return;
      setState(() {
        if (!_stored) {
          if (!failed) _recent.replace(history, stored: false, reset: reset);
          _historyFailed = failed;
        }
        _loading = false;
        _entries = entries;
        for (final event in snapshot) {
          _sessions.merge(event);
        }
      });
    } catch (error) {
      if (!mounted || revision != _revision) return;
      final keep = _entries != null && temporaryReadFailure(error);
      setState(() {
        _loading = false;
        if (!keep) {
          _entries = null;
          _icons = const {};
          _recent.replace([], stored: false, reset: true);
          _error = '无法读取应用列表';
        }
      });
      if (keep) {
        ScaffoldMessenger.maybeOf(context)
            ?.showSnackBar(SnackBar(content: Text(context.tr('无法读取应用列表'))));
      }
    }
  }

  Future<void> _command(String key, Future<void> Function() send) async {
    if (!_pending.add(key)) return;
    setState(() {});
    try {
      await send();
      if (_stored) await _refreshVisits();
    } catch (error) {
      if (!mounted) return;
      final code = error is PlatformException ? error.code : null;
      if (code != 'cancelled') {
        ScaffoldMessenger.of(context)
          ..hideCurrentSnackBar()
          ..showSnackBar(
            SnackBar(content: Text(context.tr(commandError(code)))),
          );
      }
      await _refresh();
    } finally {
      _pending.remove(key);
      if (mounted) setState(() {});
    }
  }

  Widget _tile(HostEntry entry) {
    final session = _sessions[entry.id];
    return AppTile(
      key: ValueKey(entry.id),
      entry: entry,
      iconUrl: _iconUrl(entry),
      session: session,
      pending: _pending.contains(entry.id),
      onOpen: () => _command(entry.id, () async {
        if (session != null && !session.state.terminal) {
          return widget.host.focus(session);
        }
        final request =
            '${DateTime.now().microsecondsSinceEpoch}-${++_request}';
        await _openEntry(entry, request);
        // An existing native task may be focused without emitting a new event.
        // Keep this entry disabled until its state has been reconciled.
        if (mounted && identical(_sessions[entry.id], session)) {
          await _refresh();
        }
      }),
      onClose: () => _command(entry.id, () => widget.host.close(session!)),
    );
  }

  @override
  Widget build(BuildContext context) {
    final tablet = MediaQuery.sizeOf(context).width >= 760;
    if (widget.embedded) {
      return Align(
        alignment: Alignment.topCenter,
        child: ConstrainedBox(constraints: homeWidth, child: _catalog()),
      );
    }
    return Scaffold(
      body: CustomPaint(
        painter: const Wallpaper(),
        child: SafeArea(
          minimum: const EdgeInsets.all(12),
          child: Align(
            alignment: tablet ? const Alignment(0, -0.38) : Alignment.topCenter,
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 964),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  _toolbar(),
                  Flexible(
                    child: ClipRSuperellipse(
                      borderRadius: BorderRadius.circular(30),
                      child: ColoredBox(
                        color: MediaQuery.highContrastOf(context)
                            ? Colors.white
                            : const Color(0xd9ffffff),
                        child: _catalog(),
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _toolbar() => Padding(
    padding: const EdgeInsets.symmetric(vertical: 12, horizontal: 4),
    child: Row(
      children: [
        if (!widget.embedded)
          _GlassAction(
            context.tr('返回'),
            CupertinoIcons.chevron_back,
            () => _command('back', widget.host.back),
          ),
        if (!widget.embedded) const SizedBox(width: 16),
        Expanded(
          child: Semantics(
            header: true,
            child: Text(
              context.tr('应用'),
              style: TextStyle(
                color: Theme.of(context).colorScheme.onSurface,
                fontSize: 30,
                fontWeight: FontWeight.w700,
              ),
            ),
          ),
        ),
        if (_supports('apps.scan'))
          _GlassAction(
            context.tr('扫一扫'),
            CupertinoIcons.qrcode_viewfinder,
            _navigating ? null : () => _native('apps.scan'),
          ),
        if (widget.canManageGrants)
          _GlassAction(context.tr('网络授权'), CupertinoIcons.shield, _openGrants),
        const SizedBox(width: 8),
        _GlassAction(
          context.tr('刷新应用'),
          CupertinoIcons.arrow_clockwise,
          _loading ? null : _refresh,
        ),
      ],
    ),
  );

  bool get _showGrants =>
      widget.embedded &&
      widget.canManageGrants &&
      _supports('permissions') &&
      _grantCount > 0;

  Widget _grantTile() => ListTile(
    leading: const Icon(CupertinoIcons.shield),
    title: Text(context.tr('已授权的网络访问')),
    subtitle: Text(context.tr('查看或撤销 {0} 项授权', [_grantCount])),
    trailing: const Icon(CupertinoIcons.chevron_forward),
    onTap: _openGrants,
  );

  VoidCallback? get _openMarket => widget.onStore != null
      ? () => _visit(widget.onStore!)
      : _supports('apps.market')
      ? () => _native('apps.market')
      : null;

  Widget _shortcuts() {
    if (widget.embedded) {
      return HomeHeader(
        context.tr('应用'),
        context.tr('应用市场'),
        _openMarket,
        replays: _supports('apps.replays') && _supports('publicReplays')
            ? () => _native('apps.replays')
            : null,
        downloads: widget.onDownloads == null
            ? null
            : () => _visit(widget.onDownloads!),
      );
    }
    Widget action(String title, IconData icon, VoidCallback open) {
      return Tooltip(
        message: title,
        excludeFromSemantics: true,
        child: FilledButton.tonalIcon(
          onPressed: _navigating ? null : open,
          style: FilledButton.styleFrom(
            minimumSize: const Size(0, 48),
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
            backgroundColor: Theme.of(context).colorScheme.primaryContainer,
            foregroundColor: Theme.of(context).colorScheme.primary,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(16),
            ),
          ),
          icon: Icon(icon, size: 20),
          label: Text(title),
        ),
      );
    }

    final actions = [
      if (widget.onStore case final store?)
        action(context.tr('应用市场'), CupertinoIcons.bag, () => _visit(store))
      else if (_supports('apps.market'))
        action(
          context.tr('应用市场'),
          CupertinoIcons.bag,
          () => _native('apps.market'),
        ),
      if (widget.onDownloads case final downloads?)
        action(
          context.tr('下载管理'),
          CupertinoIcons.tray_arrow_down,
          () => _visit(downloads),
        ),
      if (_supports('apps.replays') && _supports('publicReplays'))
        action(
          context.tr('对局回放'),
          CupertinoIcons.play_circle,
          () => _native('apps.replays'),
        ),
      if (!_feed && _supports('apps.home'))
        action(
          context.tr('最近使用'),
          CupertinoIcons.clock,
          () => _native('apps.home'),
        ),
    ];
    if (actions.isEmpty) return const SizedBox.shrink();
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 16, 16, 0),
      child: Wrap(spacing: 8, runSpacing: 8, children: actions),
    );
  }

  Widget _summary(List<HostEntry> entries) {
    final active = entries.where((entry) {
      final state = _sessions[entry.id]?.state;
      return state == SessionState.ready || state == SessionState.background;
    }).length;
    return Padding(
      padding: const EdgeInsets.fromLTRB(20, 20, 20, 14),
      child: Row(
        children: [
          const CustomPaint(painter: PHubMark(), size: Size(25, 26)),
          const SizedBox(width: 7),
          Text(
            'PHub',
            style: TextStyle(
              color: Theme.of(context).colorScheme.onSurface,
              fontSize: 21,
              fontWeight: FontWeight.w800,
            ),
          ),
          const SizedBox(width: 10),
          Expanded(
            child: Text(
              active > 0
                  ? context.tr('{0} 个运行中', [active])
                  : context.tr('共 {0} 个应用', [entries.length]),
              textAlign: TextAlign.end,
              style: TextStyle(
                color: active > 0
                    ? Theme.of(context).colorScheme.primary
                    : Theme.of(context).colorScheme.onSurfaceVariant,
                fontSize: 14,
              ),
            ),
          ),
        ],
      ),
    );
  }

  String _requestId() =>
      '${DateTime.now().microsecondsSinceEpoch}-${++_request}';

  Future<void> _openEntry(HostEntry entry, String request) async {
    if (entry is LocalEntry) {
      await widget.business!.changeLocalApp(entry, remove: false);
    } else {
      await widget.host.open(entry.id, request);
    }
  }

  bool _canRemove(HostEntry entry) =>
      !_navigating &&
      !_pending.contains(entry.id) &&
      _sessions.running(entry.id).isEmpty &&
      (entry is LocalEntry ||
          (entry.downloadId != null && _supports('downloads')));

  Future<void> _removeDownload(HostEntry entry) async {
    final b = widget.business;
    if (b == null || entry.downloadId == null) return;
    final scope = b.scope;
    final confirmed = await confirmDownloadRemoval(context, entry.title);
    if (!mounted ||
        confirmed != true ||
        b.scope != scope ||
        !_canRemove(entry)) {
      return;
    }
    await _visit(() async {
      if (entry is LocalEntry) return b.changeLocalApp(entry, remove: true);
      final downloads = await b.items(true, '');
      if (!mounted || b.scope != scope) return;
      if (!downloads.any((item) => item.id == entry.downloadId) ||
          !await b.changeItem(true, entry.downloadId!)) {
        throw PlatformException(code: 'unavailable');
      }
    });
  }

  Future<void> _listing(HostEntry entry) async {
    final open = await showModalBottomSheet<bool>(
      context: context,
      showDragHandle: true,
      useSafeArea: true,
      builder: (ctx) => ListView(
        shrinkWrap: true,
        padding: const EdgeInsets.all(20),
        children: [
          ListTile(
            leading: _icon(entry),
            title: Text(entry.title),
            subtitle: Text(
              entry.bytes > 0
                  ? '${entry.runtime} · ${(entry.bytes / 1024).ceil()} KB'
                  : entry.runtime,
            ),
          ),
          const SizedBox(height: 12),
          Text(
            entry is LocalEntry
                ? context.tr('本地应用')
                : entry.reason ?? entry.description,
          ),
          const SizedBox(height: 20),
          FilledButton(
            onPressed: !entry.available ? null : () => Navigator.pop(ctx, true),
            child: Text(context.tr('打开应用')),
          ),
          if (_canRemove(entry))
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: Text(context.tr('移除下载')),
            ),
        ],
      ),
    );
    if (!mounted || open == null || _entries?.contains(entry) != true) return;
    if (!open) return _removeDownload(entry);
    await _command(entry.id, () => _openEntry(entry, _requestId()));
  }

  Future<void> _openRow(RecentGame row, String title) =>
      _command(row.handle, () async {
        if (!row.finished) {
          if (_stored && row.label == null) {
            final owner = widget.business!.scope;
            await widget.business!.resolveVisit(row);
            if (!mounted || owner != widget.business!.scope) return;
            final session = _sessions[row.entry];
            if (session != null && !session.state.terminal) {
              return widget.host.focus(session);
            }
            return widget.host.open(row.entry, _requestId());
          }
          await widget.host.openRecent(
            row.handle,
            _requestId(),
            entryId: row.entry,
          );
          return;
        }
        final text = _stored
            ? await widget.business!.visitReplay(row)
            : await widget.host.replay(row.handle);
        if (!mounted) return;
        await showDialog<void>(
          context: context,
          builder: (ctx) => AlertDialog(
            scrollable: true,
            title: Text(title),
            content: SelectableText(text),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(ctx),
                child: Text(context.tr('关闭')),
              ),
            ],
          ),
        );
      });

  Future<void> _hide(RecentGame row) async {
    final yes = await showModalBottomSheet<bool>(
      context: context,
      showDragHandle: true,
      builder: (ctx) => SafeArea(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            ListTile(
              title: Text(context.tr('从最近使用中移除？')),
              subtitle: Text(context.tr('对局数据和回放将保留。')),
            ),
            TextButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: Text(
                context.tr('移除'),
                style: TextStyle(color: Theme.of(context).colorScheme.error),
              ),
            ),
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: Text(context.tr('取消')),
            ),
          ],
        ),
      ),
    );
    if (yes != true || !mounted) return;
    await _command(row.handle, () async {
      final business = widget.business;
      final owner = business?.scope;
      if (_stored) {
        await business!.hideVisit(row);
      } else {
        await widget.host.hideRecent(row.handle);
      }
      if (!mounted) return;
      await _refresh();
      if (!mounted ||
          !_stored ||
          business == null ||
          owner != business.scope ||
          !row.handle.startsWith('game:') ||
          !business.supports('publicReplays')) {
        return;
      }
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(context.tr('已从最近使用中移除')),
          action: SnackBarAction(
            label: context.tr('撤销'),
            onPressed: () {
              if (!mounted ||
                  business != widget.business ||
                  owner != business.scope) {
                return;
              }
              _command(row.handle, () async {
                await business.restoreGameVisit(row);
                if (mounted) await _refresh();
              });
            },
          ),
        ),
      );
    });
  }

  Widget? _cover(HostEntry entry) {
    final id = _supports('entryIcons') ? entry.id : entry.downloadId;
    final url = _icons['cover:$id'];
    if (url == null || url.isEmpty) return null;
    return ClipRRect(
      borderRadius: BorderRadius.circular(8),
      child: SizedBox(
        width: 78,
        height: 50,
        child: MarketIcon(url, const SizedBox.shrink(), cover: true),
      ),
    );
  }

  Widget _home(List<HostEntry> entries) {
    final byId = {for (final app in entries) app.id: app};
    final visits = _recent.rows
        .take(_recent.visible)
        .where((row) => byId.containsKey(row.entry));
    final tasks = entries.where((entry) {
      final state = _sessions[entry.id]?.state;
      return state != null && state != SessionState.closed;
    });
    final business = widget.business;
    return NotificationListener<ScrollNotification>(
      onNotification: (n) {
        if ((!wideHome(context) ||
                _scroll.positions.any(
                  (p) => p.context.notificationContext == n.context,
                )) &&
            n.depth == 0 &&
            n.metrics.axis == Axis.vertical &&
            n.metrics.extentAfter < 120 &&
            ((n is ScrollUpdateNotification && (n.scrollDelta ?? 0) > 0) ||
                (n is OverscrollNotification && n.overscroll > 0))) {
          unawaited(_next());
        }
        return false;
      },
      child: RefreshIndicator(
        onRefresh: () => _refresh(reset: true),
        child: HomeSections(
          key: ValueKey(('apps', business?.scope)),
          controller: _scroll,
          header: _shortcuts(),
          first: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              HomeCard(
                title: context.tr('已下载'),
                icon: CupertinoIcons.tray_arrow_down,
                inset: false,
                addLabel: context.tr('添加应用'),
                onAdd: business == null
                    ? null
                    : () => _visit(
                        () => showDialog<void>(
                          context: context,
                          barrierDismissible: false,
                          builder: (_) => AppInstallDialog.local(business),
                        ),
                      ),
                children: [
                  if (entries.isEmpty)
                    HomeEmpty(context.tr('暂无应用'))
                  else
                    Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 8),
                      child: HomeShortcuts([
                        for (final entry in entries)
                          HomeShortcut(
                            key: ValueKey(entry.id),
                            title: entry.title,
                            icon: _icon(entry),
                            subtitle: Text(
                              [
                                entry.runtime,
                                entry.description,
                              ].where((v) => v.isNotEmpty).join(' · '),
                              maxLines: 2,
                              overflow: TextOverflow.ellipsis,
                            ),
                            trailing: _cover(entry),
                            open: _pending.contains(entry.id)
                                ? null
                                : () => _listing(entry),
                            remove: _canRemove(entry)
                                ? () => _removeDownload(entry)
                                : null,
                          ),
                      ]),
                    ),
                  if (_showGrants) ...[
                    const Divider(height: 16, indent: 16, endIndent: 16),
                    _grantTile(),
                  ],
                ],
              ),
              if (_stored && tasks.isNotEmpty) ...[
                const SizedBox(height: 16),
                HomeCard(
                  title: context.tr('应用任务'),
                  icon: CupertinoIcons.square_stack_3d_up,
                  inset: false,
                  children: [for (final task in tasks) _tile(task)],
                ),
              ],
            ],
          ),
          second: HomeCard(
            title: context.tr('最近使用'),
            icon: CupertinoIcons.clock,
            inset: false,
            children: [
              if (visits.isEmpty && !_historyFailed)
                HomeEmpty(context.tr('暂无使用记录')),
              for (final (i, row) in visits.indexed) ...[
                if (i > 0) const Divider(height: 1, indent: 68, endIndent: 16),
                _recentTile(byId[row.entry]!, row),
              ],
              if (_historyFailed)
                TextButton(
                  onPressed: _recent.more ? _next : _refresh,
                  child: Text(context.tr('重试加载最近使用')),
                )
              else if (_fetching)
                const Padding(
                  padding: EdgeInsets.all(12),
                  child: CircularProgressIndicator(),
                )
              else if (_recent.more)
                TextButton(onPressed: _next, child: Text(context.tr('加载更多'))),
            ],
          ),
        ),
      ),
    );
  }

  String? _recentStatus(RecentGame row) {
    if (row.finished) return context.tr('已结束 · 查看公开记录');
    if (row.label != null) return context.tr('进行中 · {0} 步', [row.steps]);

    final progress = row.progress;
    if (progress['percent'] case final percent?) {
      return context.tr('进度 {0}%', [percent]);
    }
    if (progress['current'] case final current?) {
      return context.tr('进度 {0}/{1}', [current, progress['total']!]);
    }
    final parts = [
      if (progress['level'] case final level?)
        context.tr('第 {0} 关', [level])
      else if (progress['day'] case final day?)
        context.tr('第 {0} 天', [day]),
      if (progress['wave'] case final wave?)
        context.tr('第 {0} 波', [wave])
      else if (progress['turn'] case final turn?)
        context.tr('第 {0} 回合', [turn]),
      if (progress['score'] case final score?) context.tr('{0} 分', [score]),
      if (progress['ended'] == 1) context.tr('本局结束'),
    ];
    if (parts.isNotEmpty) return parts.join(' · ');
    return switch (_sessions[row.entry]?.state) {
      SessionState.ready => context.tr('运行中'),
      SessionState.background => context.tr('后台运行'),
      _ => null,
    };
  }

  Widget _recentTile(HostEntry app, RecentGame row) {
    final title = row.label == null ? app.title : '${app.title} · ${row.label}';
    final date = row.time;
    final status = _recentStatus(row);
    return ListTile(
      key: ValueKey(row.handle),
      leading: SizedBox.square(
        dimension: 44,
        child: FittedBox(child: _icon(app)),
      ),
      title: Text(title),
      subtitle: status == null ? null : Text(status),
      trailing: Text(
        DateUtils.isSameDay(date, DateTime.now())
            ? TimeOfDay.fromDateTime(date).format(context)
            : '${date.month}/${date.day}',
      ),
      onTap: _pending.contains(row.handle) ? null : () => _openRow(row, title),
      onLongPress: () => _hide(row),
    );
  }

  Widget _catalog() {
    final entries = _entries;
    if (_error == null &&
        widget.embedded &&
        _feed &&
        entries != null &&
        entries.isEmpty) {
      return _home(entries);
    }
    if (_error != null || entries == null || entries.isEmpty) {
      return RefreshIndicator(
        onRefresh: () => _refresh(reset: true),
        child: SingleChildScrollView(
          physics: const AlwaysScrollableScrollPhysics(),
          padding: widget.embedded
              ? homeInsets(context)
              : const EdgeInsets.only(bottom: 42),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              _shortcuts(),
              if (_showGrants) ProfileGroup([_grantTile()]),
              const SizedBox(height: 42),
              Icon(
                _error != null
                    ? CupertinoIcons.exclamationmark_circle
                    : CupertinoIcons.square_grid_2x2,
                color: Theme.of(context).colorScheme.onSurfaceVariant,
                size: 40,
              ),
              const SizedBox(height: 12),
              Text(
                context.tr(_error ?? (_loading ? '正在载入应用' : '暂无可用应用')),
                textAlign: TextAlign.center,
                style: TextStyle(
                  color: Theme.of(context).colorScheme.onSurface,
                  fontSize: 18,
                ),
              ),
              if (!_loading)
                Center(
                  child: TextButton(
                    onPressed: _refresh,
                    child: Text(
                      _error == null ? context.tr('刷新') : context.tr('重试'),
                    ),
                  ),
                ),
            ],
          ),
        ),
      );
    }
    return LayoutBuilder(
      builder: (context, size) {
        final columns =
            size.maxWidth >= 800 &&
                MediaQuery.textScalerOf(context).scale(16) <= 20
            ? 2
            : 1;
        if (_feed) return _home(entries);
        return RefreshIndicator(
          onRefresh: () => _refresh(reset: true),
          child: ListView.builder(
            key: const PageStorageKey('host-apps'),
            restorationId: 'host-apps',
            controller: _scroll,
            physics: const AlwaysScrollableScrollPhysics(),
            shrinkWrap: entries.length <= 8,
            padding: widget.embedded
                ? homeInsets(context)
                : const EdgeInsets.only(bottom: 6),
            itemCount: 1 + (entries.length / columns).ceil(),
            itemBuilder: (context, index) {
              if (index == 0) {
                return Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    _shortcuts(),
                    _summary(entries),
                    if (_showGrants) ProfileGroup([_grantTile()]),
                  ],
                );
              }
              return Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  for (var i = (index - 1) * columns; i < index * columns; i++)
                    Expanded(
                      child: i < entries.length
                          ? _tile(entries[i])
                          : const SizedBox.shrink(),
                    ),
                ],
              );
            },
          ),
        );
      },
    );
  }
}

class _GlassAction extends StatelessWidget {
  const _GlassAction(this.label, this.icon, this.onTap);
  final String label;
  final IconData icon;
  final VoidCallback? onTap;

  @override
  Widget build(BuildContext context) {
    final button = IconButton(
      onPressed: onTap,
      tooltip: label,
      color: Theme.of(context).colorScheme.onSurface,
      icon: Icon(icon, semanticLabel: label),
      iconSize: 23,
      constraints: const BoxConstraints.tightFor(width: 50, height: 50),
    );
    if (MediaQuery.highContrastOf(context)) {
      return Material(
        color: Theme.of(context).colorScheme.surface,
        shape: const CircleBorder(),
        child: button,
      );
    }
    return GlassContainer.card(
      shape: const LiquidOval(),
      useOwnLayer: true,
      settings: LiquidGlassSettings(
        glassColor: Theme.of(context).colorScheme.surface
            .withValues(alpha: .64),
        thickness: 15,
      ),
      padding: EdgeInsets.zero,
      child: button,
    );
  }
}
