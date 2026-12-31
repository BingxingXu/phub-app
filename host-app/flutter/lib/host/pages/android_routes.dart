import '../strings.dart';
import '../widgets/host_glass.dart';
import 'dart:async';
import 'dart:io';
import 'package:permission_handler/permission_handler.dart'
    show openAppSettings;

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import '../services/business.dart';
import '../services/channel.dart';
import '../services/session.dart';
import 'android_account.dart';
import 'android_device.dart';
import 'android_scanner.dart';
import 'android_roles.dart';
import 'android_settings.dart';
import 'profile_route.dart';
import 'web_market.dart';

Future<void> openAndroidPage(
  BuildContext context,
  Business b,
  HostChannel host,
  String page,
  String? roleId,
) async {
  if (!context.mounted || !b.supports(page)) return;
  if (b.supports('webMarket')) {
    const tabs = {
      'role.directory': 'roles',
      'market': 'apps',
      'services': 'devices',
    };
    if (tabs[page] case final tab?) {
      return openWebMarket(context, b, host, tab);
    }
  }
  switch (page) {
    case 'apps.scan':
      return openAndroidScanner(context, b, host: host);
    case 'login' ||
        'profile.account' ||
        'profile.profile' ||
        'profile.redeem' ||
        'profile.auth':
      return openAndroidAccount(context, b, page);
    case 'roles' || 'role.create' || 'role.edit' || 'role.directory':
      return openAndroidRoles(context, b, page, roleId);
    case 'services':
      await Navigator.of(
        context,
      ).push<String>(MaterialPageRoute(builder: (_) => AndroidDevicePage(b)));
    case 'apps.replays':
      return pushProfilePage<void>(
        context,
        page,
        (_) => _Management(b, host, page),
      );
    case 'devices' || 'apps.home':
      await Navigator.of(context).push<void>(
        MaterialPageRoute(
          settings: RouteSettings(name: page),
          builder: (_) => _Management(b, host, page),
        ),
      );
    default:
      return openAndroidSettings(context, b, page);
  }
}

class _Management extends StatefulWidget {
  const _Management(this.business, this.host, this.page);
  final Business business;
  final HostChannel host;
  final String page;
  @override
  State<_Management> createState() => _ManagementState();
}

class _ManagementState extends State<_Management> {
  late final owner = widget.business.scope;
  String get page => widget.page;
  bool get ble => page == 'devices' && widget.business.supports('bleSession');
  bool get active => mounted && widget.business.scope == owner;
  Timer? poll;
  int requestId = 0;
  bool busy = false;
  String? error;
  Map<String, dynamic> data = {};
  Map? selected;
  String get title => switch (page) {
    'apps.replays' => context.tr('对局回放'),
    'apps.home' => context.tr('最近使用'),
    _ => context.tr('管理设备'),
  };
  @override
  void initState() {
    super.initState();
    unawaited(load());
  }

  @override
  void dispose() {
    poll?.cancel();
    if (page == 'devices' && owner == widget.business.scope) {
      unawaited(
        widget.business
            .androidCall('hostManagement', {
              'page': page,
              'action': ble ? 'close' : 'stop',
            })
            .then<void>((_) {}, onError: (Object _) {}),
      );
    }
    super.dispose();
  }

  Future<Map<String, dynamic>> recent(String? open) async {
    final host = widget.host;
    final all = await host.catalog();
    final sessions = (await host.snapshot())
      ..sort((a, b) => b.seq.compareTo(a.seq));
    if (!active) return {};
    if (open != null) {
      final running = sessions
          .where((s) => s.entryId == open && !s.state.terminal)
          .firstOrNull;
      if (running == null) {
        await host.open(
          open,
          'recent-${DateTime.now().microsecondsSinceEpoch}',
        );
      } else {
        await host.focus(running);
      }
    }
    final ids = sessions
        .where((s) => s.state != SessionState.failed)
        .map((s) => s.entryId)
        .toSet();
    return {
      'items': [
        for (final id in ids)
          for (final app in all)
            if (app.id == id)
              {
                'title': app.title,
                'description': app.description,
                'id': app.id,
                'available': app.available,
              },
      ],
    };
  }

  Future<void> load([
    String action = 'list',
    Map? item,
    int step = 0,
    bool also = false,
    String? seat,
    String? text,
  ]) async {
    if (!active || busy) return;
    poll?.cancel();
    // Polling must not disable a row under the user's finger. A later action
    // supersedes a pending list response, including its next scheduled poll.
    final request = ++requestId;
    final background = page == 'devices' && action == 'list' && data.isNotEmpty;
    if (!background) {
      setState(() {
        busy = true;
        error = null;
      });
    }
    try {
      final next = page == 'apps.home'
          ? await recent(item?['id'] as String?)
          : await widget.business.androidCall('hostManagement', {
              'page': page,
              'action': action,
              'id': item?['id'],
              'step': step,
              'also': also,
              'seat': ?seat,
              'text': ?text,
            });
      if (!active || request != requestId) return;
      error = null;
      data = next;
      final message = next['message'];
      if (message is String && mounted) {
        ScaffoldMessenger.of(
          context,
        ).showSnackBar(SnackBar(content: Text(message)));
      }
      if (action == 'saveMemory') item?['hasMemories'] = true;
      selected =
          page == 'apps.replays' && (action == 'read' || action == 'saveMemory')
          ? item
          : null;
      if (page == 'devices') {
        poll = Timer(
          Duration(seconds: next['scanning'] == true ? 1 : 3),
          () => load(),
        );
      }
    } catch (e) {
      if (active && request == requestId) {
        error = page == 'devices' ? deviceError(e) : businessError(e);
      }
    } finally {
      if (active && request == requestId) setState(() => busy = false);
    }
  }

  Future<void> confirm(String action, Map item) async {
    final replay = action == 'delete';
    final memories = replay && item['hasMemories'] != false;
    final label = switch (action) {
      'delete' => context.tr('删除本局'),
      'forget' => context.tr('移除设备记录'),
      _ => context.tr('解除配对'),
    };
    final answer = await showDialog<int>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(label),
        content: Text(
          '${item["title"]}\n${memories
              ? context.tr('保留经历后，对应角色仍可引用已确认的内容。')
              : replay
              ? context.tr('删除后将无法再次查看本局回放。')
              : action == "forget"
              ? context.tr('将断开当前连接并从此账号移除设备记录。系统蓝牙配对不会改变。')
              : ""}',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: Text(context.tr('取消')),
          ),
          if (memories)
            TextButton(
              onPressed: () => Navigator.pop(context, 2),
              child: Text(context.tr('同时删除经历')),
            ),
          FilledButton(
            onPressed: () => Navigator.pop(context, 1),
            child: Text(memories ? context.tr('保留经历') : label),
          ),
        ],
      ),
    );
    if (active && answer != null) await load(action, item, 0, answer == 2);
  }

  Future<void> devicePage({Map? item, bool nearby = false}) async {
    if (!active || busy) return;
    poll?.cancel();
    requestId++;
    setState(() => busy = true);
    if (page == 'devices' && data['scanning'] == true) {
      try {
        await widget.business.androidCall('hostManagement', {
          'page': 'devices',
          'action': 'stop',
        });
      } catch (e) {
        if (active) {
          setState(() {
            error = deviceError(e);
            busy = false;
          });
        }
        return;
      }
    }
    if (!mounted || !active) return;
    final message = await Navigator.of(context).push<String>(
      MaterialPageRoute(
        builder: (_) =>
            AndroidDevicePage(widget.business, device: item, nearby: nearby),
      ),
    );
    if (!mounted || !active) return;
    if (message != null) {
      ScaffoldMessenger.of(
        context,
      ).showSnackBar(SnackBar(content: Text(message)));
    }
    busy = false;
    await load();
  }

  List<Widget> androidDevices(
    List<Map> items,
    List<Map> nearby,
    bool scanning,
  ) {
    final theme = Theme.of(context);
    Widget sectionTitle(String label) => Padding(
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
      child: Text(
        label,
        style: theme.textTheme.labelLarge?.copyWith(
          color: theme.colorScheme.onSurfaceVariant,
        ),
      ),
    );

    return [
      if (items.isNotEmpty) ...[
        sectionTitle(context.tr('已配对设备')),
        for (final item in items) tile(item),
        const SizedBox(height: 12),
      ],
      Row(
        children: [
          Expanded(child: sectionTitle(context.tr('可用设备'))),
          TextButton.icon(
            onPressed: busy ? null : () => load(scanning ? 'stop' : 'scan'),
            icon: Icon(
              scanning
                  ? CupertinoIcons.stop_circle
                  : CupertinoIcons.antenna_radiowaves_left_right,
            ),
            label: Text(scanning ? context.tr('停止扫描') : context.tr('扫描附近设备')),
          ),
        ],
      ),
      if (nearby.isNotEmpty)
        Card(
          margin: EdgeInsets.zero,
          clipBehavior: Clip.antiAlias,
          child: Column(children: [for (final item in nearby) nearbyRow(item)]),
        )
      else if (!busy && error == null)
        Center(
          child: Text(
            scanning ? context.tr('正在搜索附近设备…') : context.tr('尚未发现设备'),
          ),
        ),
    ];
  }

  Widget nearbyRow(Map item) {
    final theme = Theme.of(context);
    return InkWell(
      key: ValueKey(item['id']),
      onTap: busy ? null : () => devicePage(item: item, nearby: true),
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 10),
        child: Row(
          children: [
            const Icon(CupertinoIcons.bluetooth),
            const SizedBox(width: 14),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    item['title'] as String,
                    style: theme.textTheme.titleMedium,
                  ),
                  Text(
                    item['description'] as String,
                    style: theme.textTheme.bodySmall?.copyWith(
                      color: theme.colorScheme.onSurfaceVariant,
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

  Widget tile(Map item) {
    final remembered = item['remembered'] == true;
    final bookmarks = ble && widget.business.supports('deviceList');
    final paired = page == 'devices';
    final connected = item['connected'] == true;
    final pending = item['pending'] == true;
    final probe =
        ble &&
        widget.business.supports('bleProbe') &&
        !connected &&
        !pending &&
        item['available'] == true;
    return Card(
      child: ListTile(
        leading: bookmarks && (remembered || item['available'] != false)
            ? IconButton(
                tooltip: remembered ? context.tr('移除设备记录') : context.tr('记住设备'),
                icon: Icon(
                  remembered
                      ? CupertinoIcons.bookmark_fill
                      : CupertinoIcons.bookmark,
                ),
                onPressed: busy
                    ? null
                    : () => remembered
                          ? confirm('forget', item)
                          : load('remember', item),
              )
            : Icon(switch (page) {
                'devices' => CupertinoIcons.bluetooth,
                'apps.home' => CupertinoIcons.clock,
                _ => CupertinoIcons.film,
              }),
        title: Text(item['title'] as String),
        subtitle: Text(
          [
            if (item['created'] case final int time)
              DateTime.fromMillisecondsSinceEpoch(
                time,
              ).toString().split('.').first,
            item['description'],
            if (remembered && ble && widget.business.supports('bleProbe'))
              context.tr('查看详情')
            else if (probe)
              context.tr('点击只读检测'),
            if (item['linkedService'] != null) item['linkedService'],
          ].join(' · '),
        ),
        enabled: !busy && (remembered || item['available'] != false),
        trailing: ble
            ? item['available'] == false && item['reconnectable'] != true
                  ? null
                  : TextButton(
                      onPressed: busy
                          ? null
                          : () => load(
                              connected || pending ? 'disconnect' : 'connect',
                              item,
                            ),
                      child: Text(
                        connected
                            ? context.tr('断开连接')
                            : pending
                            ? context.tr('取消连接')
                            : context.tr('连接'),
                      ),
                    )
            : paired
            ? PopupMenuButton<String>(
                icon: const Icon(CupertinoIcons.ellipsis),
                onSelected: (action) => action == 'unbind'
                    ? confirm(action, item)
                    : load(action, item),
                itemBuilder: (_) => [
                  if (item['addressMissing'] != true)
                    PopupMenuItem(
                      value: connected ? 'disconnect' : 'connect',
                      child: Text(
                        connected ? context.tr('断开连接') : context.tr('连接'),
                      ),
                    ),
                  PopupMenuItem(
                    value: 'unbind',
                    child: Text(context.tr('解除配对')),
                  ),
                ],
              )
            : null,
        onTap: ble
            ? (remembered && widget.business.supports('bleProbe')
                  ? () => devicePage(item: item)
                  : probe
                  ? () => devicePage(item: item, nearby: true)
                  : null)
            : page == 'devices'
            ? () => devicePage(item: item)
            : page.startsWith('apps.')
            ? () => load('read', item)
            : null,
      ),
    );
  }

  Future<void> saveMemory(Map game, Map offer) async {
    final step = data['step'] as int;
    final seat = offer['seat'] as String;
    var text = String.fromCharCodes((offer['text'] as String).runes.take(120));
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text(context.tr('保存为{0}的经历', [offer["name"]])),
        content: SingleChildScrollView(
          child: TextFormField(
            initialValue: text,
            minLines: 2,
            maxLines: 5,
            maxLength: 120,
            onChanged: (v) => text = v.trim(),
            decoration: InputDecoration(
              helperText: context.tr(
                '仅在与此角色聊天时引用最近三条已确认的经历。使用远端模型时会发送给所选服务，可在角色编辑页撤销。',
              ),
              helperMaxLines: 5,
            ),
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: Text(context.tr('取消')),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(context.tr('确认并允许引用')),
          ),
        ],
      ),
    );
    if (!active || ok != true) return;
    if (text.isEmpty || text.runes.length > 120) {
      setState(() => error = context.tr('请输入 1 至 120 个字符。'));
      return;
    }
    await load('saveMemory', game, step, false, seat, text);
  }

  List<Widget> replay(Map game) {
    final n = data['count'] as int;
    final i = data['step'] as int;
    return [
      TextButton(onPressed: () => load(), child: Text(context.tr('返回对局列表'))),
      Text(
        '${game["title"]} · ${i == n ? context.tr('对局总结') : context.tr('第 {0} 步', [i + 1])}',
        style: Theme.of(context).textTheme.titleLarge,
      ),
      Padding(
        padding: const EdgeInsets.symmetric(vertical: 20),
        child: SelectableText(data['text'] as String),
      ),
      Wrap(
        children: [
          TextButton(
            onPressed: i > 0 ? () => load('read', game, i - 1) : null,
            child: Text(context.tr('上一步')),
          ),
          TextButton(
            onPressed: i < n ? () => load('read', game, i + 1) : null,
            child: Text(context.tr('下一步')),
          ),
          TextButton(
            onPressed: () => load('read', game, n),
            child: Text(context.tr('查看总结')),
          ),
          for (final step in (data['evidence'] as List).cast<int>())
            TextButton(
              onPressed: () => load('read', game, step),
              child: Text(context.tr('第 {0} 步回顾', [step + 1])),
            ),
          // Rig only offers seats with a current role and matching version.
          // Replaying a bound game does not require the seat assignment editor.
          for (final offer in (data['offers'] as List? ?? []).cast<Map>())
            TextButton(
              onPressed: busy ? null : () => saveMemory(game, offer),
              child: Text(
                context.tr('保存经历 · {0} 席 {1}', [offer["seat"], offer["name"]]),
              ),
            ),
          TextButton(
            onPressed: () => confirm('delete', game),
            child: Text(context.tr('删除本局')),
          ),
        ],
      ),
    ];
  }

  @override
  Widget build(BuildContext context) {
    final items = (data['items'] as List? ?? []).cast<Map>();
    final nearby = (data['nearby'] as List? ?? []).cast<Map>();
    final scanning = data['scanning'] == true;
    return Scaffold(
      appBar: HostAppBar(
        title: Text(title),
        actions: [
          IconButton(
            tooltip: context.tr('刷新'),
            onPressed: busy ? null : () => load(),
            icon: const Icon(CupertinoIcons.arrow_clockwise),
          ),
        ],
      ),
      body: SafeArea(
        child: ListView(
          padding: const EdgeInsets.all(16),
          children: [
            if (busy && data.isEmpty) const LinearProgressIndicator(),
            if (error != null) Text(context.tr(error!)),
            if (page == 'devices' &&
                (Platform.isAndroid || Platform.isIOS) &&
                error == '请在系统设置中允许 PHub 访问附近设备。')
              TextButton(
                onPressed: openAppSettings,
                child: Text(context.tr('打开系统设置')),
              ),
            if (page == 'devices' && !ble)
              ...androidDevices(items, nearby, scanning)
            else if (ble) ...[
              FilledButton.icon(
                onPressed: busy ? null : () => load(scanning ? 'stop' : 'scan'),
                icon: const Icon(CupertinoIcons.antenna_radiowaves_left_right),
                label: Text(
                  scanning ? context.tr('停止扫描') : context.tr('扫描附近设备'),
                ),
              ),
              ListTile(
                title: Text(
                  widget.business.supports('deviceList')
                      ? context.tr('附近与已记住的设备')
                      : context.tr('附近设备'),
                ),
                subtitle: Text(context.tr(data['status'] as String? ?? '')),
              ),
            ],
            if (ble && widget.business.supports('deviceList'))
              ListTile(
                subtitle: Text(
                  context.tr(
                    '点书签将设备记在当前账号下。点击已保存设备的连接按钮会查找并连接该设备。此操作不会更改系统蓝牙配对。',
                  ),
                ),
              ),
            if (selected != null)
              ...replay(selected!)
            else if (page != 'devices' || ble) ...[
              for (final item in items) tile(item),
              if (items.isEmpty &&
                  !busy &&
                  error == null &&
                  (!ble || (data['status'] ?? '') == ''))
                Center(
                  child: Text(switch (page) {
                    'devices' => context.tr('尚未发现设备'),
                    'apps.home' => context.tr('本次启动后还未打开应用'),
                    _ => context.tr('还没有已完成的对局'),
                  }),
                ),
            ],
          ],
        ),
      ),
    );
  }
}
