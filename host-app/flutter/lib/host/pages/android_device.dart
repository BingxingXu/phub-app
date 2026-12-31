import '../strings.dart';
import '../widgets/host_glass.dart';

import 'dart:async';

import '../services/service_catalog.dart' show probeModel;

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';

import '../services/business.dart';

String deviceError(Object e) => switch (e is PlatformException ? e.code : '') {
  'permission_denied' => '请在系统设置中允许 PHub 访问附近设备。',
  'bluetooth_off' => '请打开蓝牙后重试。',
  'probe_failed' => '只读检测失败，请检查蓝牙连接和设备距离后重试。',
  'probe_expired' => '检测结果已过期，请重新检测设备。',
  'stale_control' => '控制方已变化，请刷新后重新确认。',
  'device_service_unsupported' => '此服务依赖蓝牙设备，不能作为普通服务运行。',
  'service_invalid' => '服务清单、安装授权或下载内容未通过校验。',
  'busy' => '设备或服务正忙，请先结束其他连接或任务。',
  _ => businessError(e),
};

String serviceInstallSummary(BuildContext context, Map result) => [
  '${result["title"]} v${result["version"]} · API ${result["apiVersion"]}',
  context.tr('发布方 {0}', [result["publisher"] ?? context.tr('未知')]),
  context.tr('服务 ID {0}', [result["serviceId"]]),
  if (result['device'] == true) ...[
    context.tr('声明的蓝牙能力'),
    for (final cap in {
      'reads': context.tr('读取'),
      'writes': context.tr('写入'),
      'notify': context.tr('通知'),
    }.entries)
      '${cap.value} · ${(result[cap.key] as List).join("、")}',
  ],
  if (result['storageOnly'] == true)
    result['device'] == true
        ? context.tr('安装后可检测设备是否匹配受信配置，暂不支持设备控制。')
        : context.tr('此平台仅保存服务包，暂不支持运行外部服务。'),
  context.tr('将下载并校验指定版本。安装不会启动服务、连接设备或授予小程序控制权。'),
].join('\n\n');

class AndroidDevicePage extends StatefulWidget {
  const AndroidDevicePage(
    this.business, {
    super.key,
    this.device,
    this.nearby = false,
  });
  final Business business;
  final Map? device;
  final bool nearby;
  @override
  State<AndroidDevicePage> createState() => _DeviceState();
}

class _DeviceState extends State<AndroidDevicePage> {
  late final String scope;
  bool get active => mounted && scope == widget.business.scope;
  bool get pollProbe =>
      !catalog && (portable || widget.business.supports('sharedBle'));
  bool get portable => widget.business.supports('bleProbe') && !catalog;
  String? probeId;
  bool get catalog => widget.device == null;
  String get page => catalog ? 'serviceCatalog' : 'devices';
  String get initial => catalog
      ? 'catalog'
      : widget.nearby
      ? 'probe'
      : 'detail';
  String? error, status;
  // Keep the release locked while the user reviews its permissions. A
  // continuously animating progress indicator is only for native work.
  bool busy = false, reviewingRelease = false;
  Map data = {};
  final name = TextEditingController();

  @override
  void initState() {
    super.initState();
    scope = widget.business.scope;
    if (!widget.nearby) unawaited(run(initial));
  }

  Future<Map<String, dynamic>> request(
    String action, [
    Map<String, Object?> args = const {},
  ]) {
    if (scope != widget.business.scope) {
      throw PlatformException(code: 'account_changed');
    }
    return widget.business.androidCall('hostManagement', {
      'page': page,
      'action': action,
      if (!catalog) 'id': widget.device!['id'],
      ...args,
    });
  }

  @override
  void dispose() {
    name.dispose();
    if (scope == widget.business.scope && (!pollProbe || probeId != null)) {
      unawaited(
        request(catalog ? 'cancel' : 'cancelProbe', {
          'probe': ?probeId,
        }).then<void>((_) {}, onError: (Object _) {}),
      );
    }
    super.dispose();
  }

  Future<bool> approve(String title, String message) async {
    final yes = await showDialog<bool>(
      context: context,
      builder: (c) => AlertDialog(
        title: Text(title),
        content: SingleChildScrollView(child: Text(message)),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(c, false),
            child: Text(context.tr('取消')),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(c, true),
            child: Text(context.tr('确认')),
          ),
        ],
      ),
    );
    return active && yes == true;
  }

  Future<void> run(
    String action, [
    Map<String, Object?> args = const {},
  ]) async {
    if (!active || busy) return;
    setState(() {
      busy = true;
      error = null;
      status = null;
    });
    try {
      if (pollProbe && action == 'detail' && probeId != null) {
        final old = probeId;
        probeId = null;
        await request('cancelProbe', {'probe': old});
        if (!active) return;
      }
      if (pollProbe && action == 'probe') data = {};
      final business = widget.business;
      final deviceId = widget.device?['id'];
      var result = await request(action, args);
      if (pollProbe) {
        if (action == 'probe' && result['probe'] is String) {
          probeId = result['probe'];
          if (!active) {
            if (scope == business.scope) {
              await business.androidCall('hostManagement', {
                'page': 'devices',
                'action': 'cancelProbe',
                'id': deviceId,
                'probe': probeId,
              });
            }
            return;
          }
          final elapsed = Stopwatch()..start();
          while (result['probing'] == true) {
            await Future<void>.delayed(const Duration(milliseconds: 250));
            if (!active) return;
            if (elapsed.elapsed > const Duration(seconds: 37)) {
              await request('cancelProbe', {'probe': probeId});
              throw PlatformException(code: 'probe_failed');
            }
            result = await request('probeStatus', {'probe': probeId});
          }
        }
        if (result['failure'] case final String code) {
          throw PlatformException(code: code);
        }
      }
      if (!mounted || !active) return;
      if (action == 'resolve') {
        setState(() => reviewingRelease = true);
        if (!await approve(
          context.tr('安装服务'),
          serviceInstallSummary(context, result),
        )) {
          return;
        }
        if (!mounted || !active) return;
        setState(() => reviewingRelease = false);
        result = await request('install', {'id': result['ticket']});
        if (!mounted || !active) return;
        Navigator.pop(context, context.tr('已安装 v{0}', [result["version"]]));
        return;
      }
      if (action == 'bind') {
        Navigator.pop(
          context,
          args['binding'] != null
              ? context.tr('已关联服务')
              : portable
              ? context.tr('已保存设备记录')
              : context.tr('已保存配对信息'),
        );
        return;
      }
      if (action == 'probe') {
        if (portable) {
          result = {...result, 'model': probeModel(result['modelBytes'])};
        }
        name.text = result['name'] ?? result['model'] ?? context.tr('蓝牙设备');
      }
      data = result;
      status = data['message'];
    } catch (e) {
      if (active) {
        error = deviceError(e);
        if (action == 'stopDevice' || action == 'revoke') {
          error = context.tr('{0} 未确认停止，请使用设备上的实体停止按钮。', [context.tr(error!)]);
        }
      }
    } finally {
      if (active) {
        setState(() {
          reviewingRelease = false;
          busy = false;
        });
      }
    }
  }

  Future<void> bind([Map? service]) async {
    final label = name.text.trim();
    if ((widget.nearby || portable) && (label.isEmpty || label.length > 80)) {
      setState(() => error = context.tr('请填写 1 至 80 个字符的设备名称'));
      return;
    }
    if (!await approve(
      context.tr('保存设备'),
      service == null
          ? (portable
                ? context.tr('仅在当前账号下保存名称和设备记录，不修改系统蓝牙配对。')
                : context.tr('仅保留本地蓝牙配对信息，不关联设备服务。'))
          : portable
          ? context.tr('关联「{0}」v{1}。本次只保存关联记录，不启动服务或控制设备。', [
              service["title"],
              service["version"],
            ])
          : context.tr('关联「{0}」v{1}。小程序仍需另行申请控制权。', [
              service["title"],
              service["version"],
            ]),
    )) {
      return;
    }
    await run('bind', {
      'ticket': data['ticket'],
      'name': label,
      if (service != null) 'binding': service['id'],
    });
  }

  Future<void> stop(bool revoke) async {
    final handle = data['lease'];
    if (!await approve(
      revoke ? context.tr('撤销控制并停止') : context.tr('请求停止设备'),
      context.tr('PHub 将撤销控制并请求停止。请检查设备的实际状态。未确认停止时，请使用实体停止按钮。'),
    )) {
      return;
    }
    await run(revoke ? 'revoke' : 'stopDevice', {if (revoke) 'lease': handle});
  }

  List<Widget> details() => [
    ListTile(
      title: Text(data['name']),
      subtitle: Text(
        '${data["transport"]} · ${data["connected"] == true ? context.tr('已连接') : context.tr('未连接')}',
      ),
    ),
    if (data['service'] != null) ...[
      ListTile(
        title: Text(data['service']),
        subtitle: Text(
          [
            if (data['model'] != null) data['model'],
            if (data['publisher'] != null)
              context.tr('发布方 {0}', [data["publisher"]]),
            data['version'] == null
                ? context.tr('未安装')
                : 'v${data["version"]} · API ${data["apiVersion"]}',
            data['running'] == true ? context.tr('运行中') : context.tr('未运行'),
          ].join(' · '),
        ),
      ),
      if (data['failure'] != null)
        Text(context.tr('最近安装错误 · {0}', [data["failure"]])),
      if (portable)
        Text(context.tr('已关联此版本。当前平台暂不支持设备控制。'))
      else ...[
        ListTile(
          title: Text(context.tr('当前控制方')),
          subtitle: Text(
            data['controller'] ?? context.tr('没有控制方。小程序必须主动申请控制权。'),
          ),
        ),
        if (data['lease'] != null)
          OutlinedButton(
            onPressed: busy ? null : () => stop(true),
            child: Text(context.tr('撤销控制并停止')),
          ),
        FilledButton(
          onPressed: busy ? null : () => stop(false),
          child: Text(context.tr('请求停止设备')),
        ),
        for (final event in (data['events'] as List? ?? []))
          ListTile(title: Text(event)),
      ],
    ] else
      ListTile(
        title: Text(context.tr('尚未关联设备服务')),
        subtitle: Text(context.tr('仅已验证的设备可以关联匹配的 MiniService。')),
      ),
    if (data['canProbe'] == true)
      OutlinedButton(
        onPressed: busy ? null : () => run('probe'),
        child: Text(portable ? context.tr('只读检测设备') : context.tr('检测并关联服务')),
      )
    else
      Text(
        portable
            ? (data['connected'] == true || data['pending'] == true
                  ? context.tr('请断开连接后再检测。')
                  : context.tr('扫描到此设备后可进行只读检测。'))
            : context.tr('未找到本地蓝牙地址，请重新添加设备。'),
      ),
  ];

  String characteristic(Object value) {
    if (value is String) return value;
    final row = value as Map;
    final names = [
      context.tr('广播'),
      context.tr('读取'),
      context.tr('无响应写入'),
      context.tr('写入'),
      context.tr('通知'),
      context.tr('指示'),
      context.tr('签名写入'),
      context.tr('扩展属性'),
    ];
    final mask = row['properties'] as int;
    final properties = [
      for (var i = 0; i < names.length; i++)
        if (mask & (1 << i) != 0) names[i],
    ];
    return [row['uuid'], ...properties].join(' · ');
  }

  List<Widget> probe() => [
    ListTile(
      title: Text(context.tr(data['recognition'])),
      subtitle: Text(
        [
          if (data['model'] != null) data['model'],
          if (portable)
            data['verified'] == true
                ? context.tr('已核对设备型号和特征。关联不会授予控制权。')
                : context.tr('型号和特征由设备提供，未验证厂商身份。')
          else if (data['verified'] != true)
            context.tr('未通过验证，只能保留基础蓝牙配对。'),
          ...(data['reasons'] as List? ?? []),
        ].join(' · '),
      ),
    ),
    for (final service in data['services'] as List)
      ExpansionTile(
        trailing: const HostExpansionArrow(),
        title: SelectableText(service['uuid']),
        children: [
          for (final item in service['characteristics'] as List)
            ListTile(title: SelectableText(characteristic(item))),
        ],
      ),
    if (widget.nearby || portable) ...[
      TextField(
        controller: name,
        maxLength: 80,
        decoration: InputDecoration(labelText: context.tr('设备名称')),
      ),
      OutlinedButton(
        onPressed: busy ? null : () => bind(),
        child: Text(portable ? context.tr('保存设备记录') : context.tr('仅保存蓝牙配对')),
      ),
    ],
    if (data['verified'] == true) ...[
      ListTile(title: Text(context.tr('兼容服务'))),
      if ((data['matches'] as List).isEmpty)
        Text(context.tr('尚未找到匹配项。可以先在「服务市场」安装兼容版本。')),
      for (final item in data['matches'] as List)
        ListTile(
          title: Text(item['title']),
          subtitle: Text('v${item["version"]}'),
          trailing: Text(context.tr('关联')),
          onTap: busy ? null : () => bind(item),
        ),
    ],
    TextButton(
      onPressed: busy ? null : () => run('probe', {'nearby': widget.nearby}),
      child: Text(context.tr('重新检测')),
    ),
  ];

  List<Widget> services() => [
    for (final item in (data['items'] as List? ?? []))
      Card(
        child: ListTile(
          title: Text(item['title']),
          subtitle: Text(
            [
              item['publisher'],
              item['description'],
            ].whereType<String>().join(' · '),
          ),
          trailing: const Icon(CupertinoIcons.arrow_down_to_line),
          onTap: busy ? null : () => run('resolve', {'id': item['id']}),
        ),
      ),
    if (data['more'] == true)
      TextButton(
        onPressed: busy ? null : () => run('more'),
        child: Text(context.tr('加载更多')),
      ),
    if ((data['items'] as List?)?.isEmpty == true) Text(context.tr('暂无可用服务')),
  ];

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: HostAppBar(
      title: Text(
        catalog
            ? context.tr('服务市场')
            : widget.nearby
            ? (portable ? context.tr('检测蓝牙设备') : context.tr('添加蓝牙设备'))
            : context.tr('设备详情'),
      ),
      actions: [
        if (!widget.nearby)
          IconButton(
            tooltip: context.tr('刷新'),
            onPressed: busy ? null : () => run(initial),
            icon: const Icon(CupertinoIcons.arrow_clockwise),
          ),
      ],
    ),
    body: SafeArea(
      child: Align(
        alignment: Alignment.topCenter,
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 720),
          child: ListView(
            padding: const EdgeInsets.all(16),
            children: [
              if (busy && !reviewingRelease) const LinearProgressIndicator(),
              if (status != null) SelectableText(status!),
              if (error != null)
                Text(
                  context.tr(error!),
                  style: TextStyle(color: Theme.of(context).colorScheme.error),
                ),
              if (catalog)
                ...services()
              else if (data['ticket'] != null)
                ...probe()
              else if (data.isNotEmpty)
                ...details()
              else if (widget.nearby) ...[
                ListTile(
                  title: Text(widget.device!['title']),
                  subtitle: Text(
                    portable
                        ? context.tr('连接后只读检查设备型号、服务和特征，检测完成后会断开连接，不发送控制指令。')
                        : context.tr('广播名称仅供参考。连接后将只读检查设备型号、服务和特征，不写入控制指令。'),
                  ),
                ),
                FilledButton(
                  onPressed: busy ? null : () => run('probe', {'nearby': true}),
                  child: Text(context.tr('只读检测设备')),
                ),
              ],
            ],
          ),
        ),
      ),
    ),
  );
}
