import '../strings.dart';
import 'dart:convert';
import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import '../services/business.dart';
import '../services/service_worker.dart';
import '../widgets/host_glass.dart';
import 'android_device.dart';

class LocalServicePage extends StatefulWidget {
  const LocalServicePage(this.business, this.item, {super.key});
  final Business business;
  final Map item;

  @override
  State<LocalServicePage> createState() => _LocalServiceState();
}

class _LocalServiceState extends State<LocalServicePage>
    with WidgetsBindingObserver {
  late final String owner;
  LocalServiceSession? session;
  bool opening = false;
  String? error;
  int generation = 0;

  @override
  void initState() {
    super.initState();
    owner = widget.business.scope;
    WidgetsBinding.instance.addObserver(this);
    widget.business.addListener(checkOwner);
  }

  void checkOwner() {
    if (owner != widget.business.scope || !widget.business.signedIn) stop();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state != AppLifecycleState.resumed) stop();
  }

  void changed() {
    if (mounted) setState(() {});
  }

  void release() {
    generation++;
    session?.removeListener(changed);
    session?.close();
    session = null;
    if (opening) widget.business.closeLocalService();
    opening = false;
  }

  void stop() {
    release();
    changed();
  }

  @override
  void dispose() {
    widget.business.removeListener(checkOwner);
    WidgetsBinding.instance.removeObserver(this);
    release();
    super.dispose();
  }

  Future<void> start() async {
    release();
    final token = generation;
    setState(() {
      opening = true;
      error = null;
    });
    try {
      final s = await widget.business.openLocalService(widget.item['id']);
      if (!mounted || generation != token) {
        s.close();
        return;
      }
      session = s..addListener(changed);
    } catch (e) {
      if (mounted && generation == token) error = deviceError(e);
    } finally {
      if (mounted && generation == token) setState(() => opening = false);
    }
  }

  Future<void> invoke(LocalServiceSession s, String name) async {
    final method = s.methods[name];
    var input = '{}';
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text(context.tr('调用 {0}', [name])),
        content: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              if (method['access'] == 'control')
                Text(context.tr('这次调用可以更改当前服务的状态。')),
              if (method['input'] != null) Text(jsonEncode(method['input'])),
              TextFormField(
                initialValue: input,
                onChanged: (v) => input = v,
                maxLines: 4,
                decoration: InputDecoration(labelText: context.tr('参数（JSON）')),
              ),
            ],
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: Text(context.tr('取消')),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(context.tr('允许一次')),
          ),
        ],
      ),
    );
    if (ok != true || !mounted || session != s || s.closed) return;
    try {
      if (input.length <= 65536 && s.invoke(name, jsonDecode(input))) return;
    } catch (_) {
      // Invalid JSON or parameter schema.
    }
    if (mounted) {
      ScaffoldMessenger.of(
        context,
      ).showSnackBar(SnackBar(content: Text(context.tr('调用未发送，请检查参数或稍后重试。'))));
    }
  }

  @override
  Widget build(BuildContext context) {
    final s = session;
    final available =
        owner == widget.business.scope && widget.business.signedIn;
    return Scaffold(
      appBar: HostAppBar(title: Text(widget.item['title'])),
      body: SafeArea(
        child: ListView(
          padding: const EdgeInsets.all(16),
          children: [
            Text(context.tr('服务只在本页前台运行，最长 15 分钟。无法访问设备、文件或网络。请勿输入隐私信息。')),
            if (error != null) Text(context.tr(error!)),
            if (opening) const LinearProgressIndicator(),
            if (s == null || s.closed) ...[
              if (s != null) Text(context.tr('服务会话已结束。')),
              FilledButton(
                onPressed: available && !opening ? start : null,
                child: Text(context.tr('验证并启动')),
              ),
            ] else ...[
              OutlinedButton(onPressed: stop, child: Text(context.tr('结束会话'))),
              for (final name in s.methods.keys.cast<String>())
                ListTile(
                  title: Text(name),
                  subtitle: Text(switch (s.methods[name]['access']) {
                    'read' => context.tr('读取'),
                    'control' => context.tr('控制'),
                    _ => context.tr('停止'),
                  }),
                  trailing: const Icon(CupertinoIcons.chevron_forward),
                  onTap: s.busy ? null : () => invoke(s, name),
                ),
              if (s.result != null) SelectableText(s.result!),
              if (s.events.isNotEmpty) const Divider(),
              for (final event in s.events)
                Text(event, maxLines: 4, overflow: TextOverflow.ellipsis),
            ],
          ],
        ),
      ),
    );
  }
}
