import '../strings.dart';
import '../widgets/host_glass.dart';
import 'dart:io';
import 'package:material_ui/material_ui.dart';

/// The signed host and its native helpers share an app-private preference.
/// A miniapp cannot supply this value through its manifest or request headers.
class ProxySettings {
  static bool get supported =>
      Platform.isMacOS || Platform.isIOS || Platform.isWindows;
  static File get file {
    final key = Platform.isWindows ? 'LOCALAPPDATA' : 'HOME';
    final root = Platform.environment[key];
    if (root == null || root.isEmpty) {
      throw const FileSystemException('Host storage unavailable');
    }
    final base = Platform.isWindows
        ? root
        : '$root/Library/Application Support';
    return File('$base/PHub/host-proxy-v1');
  }

  static String? normalize(String input, {required bool socks}) {
    final value = input.trim();
    final match = RegExp(
      r'^(?:(http|socks5)://)?(\[[a-fA-F0-9:]+\]|[a-zA-Z0-9.-]+):([0-9]{1,5})$',
    ).firstMatch(value);
    if (match == null || value.length > 290) return null;
    final scheme = match[1] ?? 'http';
    if (!socks && scheme == 'socks5') return null;
    final host = match[2]!.toLowerCase();
    if (host.startsWith('[')) {
      if (InternetAddress.tryParse(host.substring(1, host.length - 1))?.type !=
          InternetAddressType.IPv6) {
        return null;
      }
    } else if (host.length > 253 ||
        host
            .split('.')
            .any(
              (s) =>
                  s.isEmpty ||
                  s.length > 63 ||
                  s.startsWith('-') ||
                  s.endsWith('-'),
            )) {
      return null;
    }
    final port = int.parse(match[3]!);
    return port > 0 && port <= 65535 ? '$scheme://$host:$port' : null;
  }

  Future<String> read() async {
    final dest = file;
    return await dest.exists() ? await dest.readAsString() : 'system';
  }

  Future<void> write(String value) async {
    final dest = file;
    await dest.parent.create(recursive: true);
    final tmp = File('${dest.path}.tmp');
    await tmp.writeAsString(value, flush: true);
    await tmp.rename(dest.path);
  }
}

class ProxyPage extends StatefulWidget {
  const ProxyPage({super.key, this.store});
  final ProxySettings? store;
  @override
  State<ProxyPage> createState() => _ProxyPageState();
}

class _ProxyPageState extends State<ProxyPage> {
  final address = TextEditingController();
  String mode = 'system';
  String? error;
  bool busy = true;
  @override
  void initState() {
    super.initState();
    load();
  }

  Future<void> load() async {
    try {
      final value = await (widget.store ?? ProxySettings()).read();
      if (!mounted) return;
      mode = ['system', 'direct'].contains(value) ? value : 'manual';
      if (mode == 'manual') address.text = value;
    } on Exception {
      error = context.tr('无法读取代理配置，请重新设置');
    }
    if (mounted) setState(() => busy = false);
  }

  Future<void> save() async {
    final value = mode == 'manual'
        ? ProxySettings.normalize(address.text, socks: !Platform.isWindows)
        : mode;
    if (value == null) {
      setState(() => error = context.tr('请填写有效的代理地址和端口，不含账号、密码及路径'));
      return;
    }
    setState(() => busy = true);
    try {
      await (widget.store ?? ProxySettings()).write(value);
      if (mounted) Navigator.of(context).pop(true);
    } on Exception {
      if (mounted) {
        setState(() {
          busy = false;
          error = context.tr('保存失败，请稍后重试');
        });
      }
    }
  }

  @override
  void dispose() {
    address.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: HostAppBar(title: Text(context.tr('应用代理'))),
    body: ProfileList(
      children: [
        ProfileGroup([
          RadioGroup<String>(
            groupValue: mode,
            onChanged: (v) {
              if (!busy && v != null) {
                setState(() {
                  mode = v;
                  error = null;
                });
              }
            },
            child: Column(
              children: [
                RadioListTile(
                  value: 'system',
                  title: Text(context.tr('跟随系统代理')),
                ),
                RadioListTile(value: 'direct', title: Text(context.tr('直接连接'))),
                RadioListTile(value: 'manual', title: Text(context.tr('手动设置'))),
              ],
            ),
          ),
        ]),
        if (mode == 'manual')
          TextField(
            controller: address,
            enabled: !busy,
            autocorrect: false,
            decoration: InputDecoration(
              labelText: context.tr('代理地址'),
              hintText: '127.0.0.1:7890',
              helperText: Platform.isWindows
                  ? context.tr('支持 HTTP 代理')
                  : context.tr('支持 HTTP 或 socks5://主机:端口'),
            ),
          ),
        const SizedBox(height: 16),
        Text(context.tr('用于小程序网络请求和媒体加载。仅使用可信代理，代理可以看到访问的域名。保存后重新打开小程序生效。')),
        if (error != null)
          Text(
            context.tr(error!),
            style: TextStyle(color: Theme.of(context).colorScheme.error),
          ),
        const SizedBox(height: 20),
        FilledButton(
          onPressed: busy ? null : save,
          child: Text(context.tr('保存')),
        ),
      ],
    ),
  );
}
