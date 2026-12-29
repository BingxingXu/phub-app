import '../strings.dart';
import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';

import '../services/business.dart';
import '../widgets/host_glass.dart';
import 'android_device.dart';
import 'local_service.dart';

// Built-in metadata can be cached across a locale change. Leave published
// names and descriptions from third-party services untouched.
String serviceLabel(BuildContext context, Map item, String field) {
  final text = item[field] as String? ?? '';
  if (item['builtIn'] == true) {
    return context.tr(text == 'Live2D · Built in' ? 'Live2D · 内置' : text);
  }
  // Fallback descriptions provided by the host when a manifest omits one.
  if (field == 'description' &&
      const {
        '蓝牙设备服务，配对后供已授权的小程序调用。',
        '供已授权的小程序调用的本地服务。',
        '蓝牙设备服务，需要检测匹配的设备。',
        '蓝牙设备服务，此平台仅保存服务包。',
        '可在本机运行的服务。',
        '此平台仅保存服务包。',
      }.contains(text)) {
    return context.tr(text);
  }
  return text;
}

// Keep the actual method names visible even when a familiar label is available.
const _methodLabels = {
  'getState': '读取状态',
  'refreshState': '刷新状态',
  'setMode': '设置模式',
  'setGear': '调整档位',
  'setHeat': '调节加热',
  'setTimer': '设置定时',
  'show': '显示形象',
  'nod': '点头',
  'reset': '恢复默认状态',
  'playMotion': '播放动作',
  'setExpression': '切换表情',
  'stop': '停止',
};

/// Read-only metadata is requested for this installation, never for a global service name.
class ServiceDetailPage extends StatefulWidget {
  const ServiceDetailPage(this.business, this.item, {super.key});
  final Business business;
  final Map item;

  @override
  State<ServiceDetailPage> createState() => _ServiceDetailPageState();
}

class _ServiceDetailPageState extends State<ServiceDetailPage> {
  Business get b => widget.business;
  late Map item = widget.item;
  late final String owner;
  bool get active => mounted && b.scope == owner;
  Map? detail;
  bool removing = false;
  String? error;

  @override
  void initState() {
    super.initState();
    owner = b.scope;
    if (item['canEnable'] == true) _loadDevices();
    if (b.supports('androidPlugins')) {
      _read();
    } else {
      detail = item;
    }
  }

  Future<Map> _request(String action, {bool legacy = false}) =>
      b.androidCall('hostManagement', {
        'page': 'services',
        'action': action,
        'id': legacy ? item['legacyId'] : item['id'],
      });

  Future<void> _read() async {
    try {
      final value = await _request('detail');
      if (active) setState(() => detail = value);
    } catch (e) {
      if (active) setState(() => error = deviceError(e));
    }
  }

  List<Map> linked = [];
  String? operationError;
  bool changing = false;

  Future<void> _loadDevices() async {
    try {
      final rows = await b.connectedItems(false);
      if (!active) return;
      setState(
        () => linked = rows
            .where(
              (r) =>
                  (item['bound'] as List?)?.contains(r['id']) == true ||
                  (item['installation'] != null &&
                      item['installation'] == r['installation']),
            )
            .toList(),
      );
    } catch (e) {
      if (active) setState(() => operationError = deviceError(e));
    }
  }

  Future<void> _perform(String action, [Map? device]) async {
    if (!active || changing || removing) return;
    setState(() {
      changing = true;
      operationError = null;
    });
    try {
      if (action == 'manage') {
        await b.nativePage('devices');
        if (!active) return;
        final rows = await b.connectedItems(true);
        if (!active) return;
        item = rows.singleWhere((row) => row['id'] == item['id']);
      } else if (device != null) {
        await b.androidCall('hostManagement', {
          'page': 'devices',
          'action': action,
          'id': device['id'],
        });
      } else {
        item = await b.setDeviceService(item, action == 'enable');
      }
      if (active) await _loadDevices();
    } catch (e) {
      if (active) setState(() => operationError = deviceError(e));
    } finally {
      if (active) setState(() => changing = false);
    }
  }

  Widget _deviceActions() {
    final enabled = item['connected'] == true;
    final busy = changing || removing;
    return _section(context.tr('蓝牙设备'), [
      Text(context.tr('启用后可关联匹配设备。小程序控制设备仍需单独授权。')),
      if (!b.supports('androidPlugins'))
        Text(context.tr('当前平台支持只读检测和关联，暂不支持设备控制。')),
      if (enabled) ...[
        for (final device in linked)
          ListTile(
            contentPadding: EdgeInsets.zero,
            title: Text(device['title']),
            subtitle: Text(
              context.tr(device['connected'] == true ? '已连接' : '未连接'),
            ),
            trailing: TextButton(
              onPressed: busy
                  ? null
                  : () => _perform(
                      device['connected'] == true ? 'disconnect' : 'connect',
                      device,
                    ),
              child: Text(
                context.tr(device['connected'] == true ? '断开连接' : '连接设备'),
              ),
            ),
          ),
        const SizedBox(height: 12),
        FilledButton.icon(
          onPressed: busy ? null : () => _perform('manage'),
          icon: Icon(linked.isEmpty ? Icons.add : Icons.bluetooth),
          label: Text(context.tr(linked.isEmpty ? '添加设备' : '管理设备')),
        ),
        TextButton(
          onPressed: busy ? null : () => _perform('disable'),
          child: Text(context.tr('停用服务')),
        ),
      ] else ...[
        const SizedBox(height: 12),
        FilledButton(
          onPressed: busy ? null : () => _perform('enable'),
          child: Text(context.tr('启用服务')),
        ),
      ],
      if (changing) const LinearProgressIndicator(),
      if (operationError != null)
        Text(
          context.tr(operationError!),
          style: TextStyle(color: Theme.of(context).colorScheme.error),
        ),
    ]);
  }

  Future<void> _remove({bool legacy = false}) async {
    if (!active || removing || changing) return;
    final answer = await showModalBottomSheet<bool>(
      context: context,
      useSafeArea: true,
      backgroundColor: Colors.transparent,
      builder: (sheet) => SafeArea(
        child: Padding(
          padding: const EdgeInsets.all(12),
          child: HostPanel(
            padding: const EdgeInsets.all(18),
            child: SingleChildScrollView(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Text(
                    legacy
                        ? context.tr('卸载旧版本地服务？')
                        : context.tr('卸载「{0}」？', [item['title']]),
                    style: Theme.of(context).textTheme.titleMedium,
                    textAlign: TextAlign.center,
                  ),
                  Padding(
                    padding: const EdgeInsets.symmetric(vertical: 12),
                    child: Text(
                      legacy
                          ? context.tr('已从市场下载的服务会保留。')
                          : item['legacyId'] != null
                          ? context.tr('将移除此账号下所有市场版本。旧版本地服务会保留。')
                          : context.tr('将移除此账号下该服务的所有已安装版本。'),
                      textAlign: TextAlign.center,
                    ),
                  ),
                  FilledButton(
                    style: FilledButton.styleFrom(
                      backgroundColor: Theme.of(context).colorScheme.error,
                    ),
                    onPressed: () => Navigator.pop(sheet, true),
                    child: Text(context.tr('卸载')),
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
    if (!active || answer != true) return;
    setState(() => removing = true);
    try {
      await _request('uninstall', legacy: legacy);
      if (mounted && active) Navigator.pop(context, true);
    } catch (e) {
      if (!mounted || !active) return;
      setState(() => removing = false);
      ScaffoldMessenger.of(
        context,
      ).showSnackBar(SnackBar(content: Text(context.tr(deviceError(e)))));
    }
  }

  Widget _section(String title, List<Widget> children) => Padding(
    padding: const EdgeInsets.only(bottom: 16),
    child: HostPanel(
      padding: const EdgeInsets.all(18),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(title, style: Theme.of(context).textTheme.titleMedium),
          const SizedBox(height: 10),
          ...children,
        ],
      ),
    ),
  );

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: b,
    builder: (context, _) {
      if (!active) {
        return Scaffold(
          appBar: HostAppBar(title: Text(context.tr('服务详情'))),
          body: Center(child: Text(context.tr('账号已切换'))),
        );
      }
      final tools = (detail?['tools'] as List? ?? []).whereType<Map>().toList();
      final events = (detail?['events'] as List? ?? [])
          .whereType<String>()
          .toList();
      final builtIn = item['builtIn'] == true;
      final publisher = item['publisher'] as String? ?? '';
      final description = serviceLabel(context, item, 'description');
      final color = Theme.of(context).colorScheme;
      return PopScope(
        canPop: !removing && !changing,
        child: Scaffold(
          appBar: HostAppBar(title: Text(context.tr('服务详情'))),
          body: SafeArea(
            child: Align(
              alignment: Alignment.topCenter,
              child: ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 720),
                child: ListView(
                  padding: const EdgeInsets.all(16),
                  children: [
                    _section(serviceLabel(context, item, 'title'), [
                      Wrap(
                        spacing: 12,
                        runSpacing: 4,
                        children: [
                          if (item['version'] case String version)
                            Text('v$version'),
                          if (item['apiVersion'] case int api) Text('API $api'),
                          if (builtIn) Text(context.tr('内置服务')),
                          if (item['storageOnly'] == true)
                            Text(context.tr('仅保存服务包'))
                          else if (item['connected'] case bool enabled)
                            Text(
                              enabled ? context.tr('已启用') : context.tr('未启用'),
                            ),
                          if (item['running'] case bool running)
                            Text(
                              running ? context.tr('运行中') : context.tr('已停止'),
                            ),
                          if (item['authorized'] case bool authorized)
                            Text(
                              authorized
                                  ? context.tr('已授权')
                                  : context.tr('未授权'),
                            ),
                        ],
                      ),
                      if (description.isNotEmpty) ...[
                        const SizedBox(height: 12),
                        Text(description),
                      ],
                      if (publisher.isNotEmpty) ...[
                        const SizedBox(height: 12),
                        Text(
                          context.tr('发布者 · {0}', [publisher]),
                          style: TextStyle(color: color.onSurfaceVariant),
                        ),
                      ],
                    ]),
                    if (item['canEnable'] == true) _deviceActions(),
                    _section(context.tr('提供的工具'), [
                      if (error != null) ...[
                        Text(
                          context.tr(error!),
                          style: TextStyle(color: color.error),
                        ),
                        TextButton(
                          onPressed: () {
                            setState(() => error = null);
                            _read();
                          },
                          child: Text(context.tr('重试')),
                        ),
                      ] else if (detail == null)
                        const LinearProgressIndicator()
                      else if (tools.isEmpty)
                        Text(context.tr('暂无工具信息')),
                      for (final (index, tool) in tools.indexed) ...[
                        if (index != 0) const Divider(),
                        ListTile(
                          contentPadding: EdgeInsets.zero,
                          dense: true,
                          title: Text(
                            tool['description'] as String? ??
                                (_methodLabels[tool['name']] == null
                                    ? null
                                    : context.tr(
                                        _methodLabels[tool['name']]!,
                                      )) ??
                                tool['name'] as String,
                          ),
                          subtitle:
                              tool['description'] != null ||
                                  _methodLabels.containsKey(tool['name'])
                              ? Text(tool['name'] as String)
                              : null,
                          trailing: switch (tool['access']) {
                            'read' => Text(context.tr('只读')),
                            'control' => Text(context.tr('控制')),
                            'stop' => Text(context.tr('停止')),
                            _ => null,
                          },
                        ),
                      ],
                    ]),
                    if (events.isNotEmpty)
                      _section(context.tr('可订阅事件'), [Text(events.join('、'))]),
                    if (item['exampleRelease'] is String &&
                        b.supports('serviceDemo'))
                      ServiceDemoButton(b, item: item),
                    if (!builtIn &&
                        item['storageOnly'] == false &&
                        b.usesServiceInventory)
                      FilledButton(
                        onPressed: removing
                            ? null
                            : () => Navigator.push<void>(
                                context,
                                MaterialPageRoute(
                                  builder: (_) => LocalServicePage(b, item),
                                ),
                              ),
                        child: Text(context.tr('运行服务')),
                      ),
                    if (item['legacyId'] is String &&
                        b.supports('androidPlugins'))
                      _section(context.tr('旧版本地服务'), [
                        Text(
                          context.tr('保留了 v{0} 及其原有绑定。使用市场版需重新关联设备并授权。', [
                            item['legacyVersion'],
                          ]),
                        ),
                        TextButton(
                          onPressed: removing
                              ? null
                              : () => _remove(legacy: true),
                          child: Text(context.tr('卸载旧版本地服务')),
                        ),
                      ]),
                    if (!builtIn &&
                        (b.supports('androidPlugins') ||
                            b.usesServiceInventory))
                      TextButton(
                        onPressed: removing || (detail == null && error == null)
                            ? null
                            : _remove,
                        child: Text(
                          context.tr('卸载服务'),
                          style: TextStyle(color: color.error),
                        ),
                      ),
                  ],
                ),
              ),
            ),
          ),
        ),
      );
    },
  );
}

class ServiceDemoButton extends StatefulWidget {
  const ServiceDemoButton(this.business, {super.key, this.item});
  final Business business;
  final Map? item;
  @override
  State<ServiceDemoButton> createState() => _ServiceDemoButtonState();
}

class _ServiceDemoButtonState extends State<ServiceDemoButton> {
  bool busy = false;
  String? error;
  late final owner = widget.business.scope;
  bool get active => mounted && owner == widget.business.scope;
  @override
  Widget build(BuildContext context) => Column(
    children: [
      if (error != null) Text(context.tr(error!)),
      TextButton.icon(
        onPressed: busy ? null : () => serviceDemo(widget.item),
        icon: const Icon(CupertinoIcons.lab_flask),
        label: Text(
          widget.item == null ? context.tr('运行本地服务示例') : context.tr('用示例小程序运行'),
        ),
      ),
    ],
  );
  Future<void> serviceDemo([Map? item]) async {
    if (busy || !active) return;
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text(
          item == null ? context.tr('运行本地服务示例') : context.tr('允许示例小程序调用已安装服务？'),
        ),
        content: item != null
            ? Text(
                context.tr(
                  '将联网核对「{0}」v{1} 的发布状态和接口。仅允许此页面读取状态和停止服务，不授予网络或设备权限。关闭页面或授权到期后失效。',
                  [item["title"], item["version"]],
                ),
              )
            : Text(
                context.tr('允许示例小程序在本次页面内读取和停止内置示例服务？关闭页面后授权失效。示例不使用账号、网络或蓝牙。'),
              ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: Text(context.tr('取消')),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(context.tr('允许本次运行')),
          ),
        ],
      ),
    );
    if (!active || ok != true || busy) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      await widget.business.runServiceDemo(
        installedRelease: item?['exampleRelease'] as String?,
      );
    } catch (e) {
      if (active) setState(() => error = deviceError(e));
    } finally {
      if (active) setState(() => busy = false);
    }
  }
}
