import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../services/business.dart';
import '../services/channel.dart';
import '../services/host_state.dart';
import '../strings.dart';
import 'android_account.dart';
import 'android_device.dart';
import 'app_install.dart';

/// The native browser owns the website and its login ticket. Only a scoped
/// selection comes back. Never forward browser data to a launcher or installer.
Future<void> openWebMarket(
  BuildContext context,
  Business b,
  HostChannel host,
  String tab,
) async {
  final owner = b.scope;
  if (!b.supports('webMarket')) return;
  FocusManager.instance.primaryFocus?.unfocus();
  try {
    final choice = await b.androidCall('webMarket', {'tab': tab});
    if (!context.mounted || owner != b.scope || choice.isEmpty) return;
    if (choice['action'] == 'loginDisabled') {
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text(context.tr('请先在账号管理的应用授权管理中开启市场登录。'))),
      );
      return;
    }
    if (choice['action'] == 'login') {
      try {
        await openAndroidAccount(context, b, 'login', resumeMarket: true);
      } finally {
        // On success Android replaces this engine and resumes the tab once.
        if (owner == b.scope && !b.signedIn) {
          await b.androidCall('webMarket', {'action': 'cancelLogin'});
        }
      }
      return;
    }
    final kind = choice['kind'];
    final id = choice['id'];
    final version = choice['version'];
    if (choice['action'] != 'install' ||
        !const {'app', 'role', 'service'}.contains(kind) ||
        id is! String ||
        id.isEmpty ||
        (version != null && (kind != 'service' || version is! String))) {
      throw PlatformException(code: 'invalid');
    }
    if (kind != 'app' && !b.signedIn) {
      throw PlatformException(code: 'unauthorized');
    }

    if (kind == 'app') {
      await showDialog<void>(
        context: context,
        barrierDismissible: false,
        builder: (_) => AppInstallDialog.market(b, host, selection: id),
      );
      return;
    }
    final outcome = await showDialog<String>(
      context: context,
      barrierDismissible: false,
      builder: (_) => _MarketReview(b, owner, kind, id, version),
    );
    if (!context.mounted || owner != b.scope || outcome == null) return;
    if (outcome == 'chat') {
      ProviderScope.containerOf(context).read(navigationProvider.notifier)
        ..select(0)
        ..showDetail(true);
      Navigator.popUntil(context, (route) => route.isFirst);
      return;
    }
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(outcome),
        behavior: SnackBarBehavior.floating,
        margin: const EdgeInsets.fromLTRB(16, 0, 16, 88),
      ),
    );
  } catch (e) {
    if (!context.mounted ||
        owner != b.scope ||
        (e is PlatformException && e.code == 'cancelled')) {
      return;
    }
    ScaffoldMessenger.of(context)
        .showSnackBar(SnackBar(content: Text(context.tr(businessError(e)))));
  }
}

class _MarketReview extends StatefulWidget {
  const _MarketReview(
    this.business,
    this.owner,
    this.kind,
    this.id,
    this.version,
  );
  final Business business;
  final String owner, kind, id;
  final String? version;

  @override
  State<_MarketReview> createState() => _MarketReviewState();
}

class _MarketReviewState extends State<_MarketReview> {
  Business get b => widget.business;
  bool get active => mounted && b.scope == widget.owner;
  bool committing = false;
  Map<String, dynamic>? row;
  String? error;

  @override
  void initState() {
    super.initState();
    resolve();
  }

  Future<Map<String, dynamic>> service(String action, [String? id]) =>
      b.androidCall('hostManagement', {
        'page': 'serviceCatalog',
        'action': action,
        'id': ?id,
        if (action == 'resolveMarket') 'version': ?widget.version,
      });

  Future<Map<String, dynamic>> role(String action) => b.androidCall(
    'hostRoles',
    {'page': 'role.directory', 'action': action, 'id': widget.id},
  );

  Future<void> resolve() async {
    if (!active) return;
    try {
      switch (widget.kind) {
        case 'role':
          final data = await role('select');
          if (!active) return;
          if (data['id'] != widget.id) throw PlatformException(code: 'invalid');
          row = data;
        case 'service':
          final data = await service('resolveMarket', widget.id);
          if (!active) return;
          if (data['serviceId'] != widget.id ||
              data['ticket'] is! String ||
              (widget.version != null && widget.version != data['version'])) {
            throw PlatformException(code: 'service_invalid');
          }
          row = data;
      }
    } catch (e) {
      if (!active) return;
      error = widget.kind == 'service' ? deviceError(e) : businessError(e);
    }
    if (active) setState(() {});
  }

  @override
  void dispose() {
    if (widget.kind == 'service' && b.scope == widget.owner) {
      service('cancel').then<void>((_) {}, onError: (Object _) {});
    }
    super.dispose();
  }

  Future<void> confirm() async {
    if (!active || committing) return;
    setState(() => committing = true);
    String? message;
    try {
      switch (widget.kind) {
        case 'role':
          if (row!['local'] == true && row!['update'] != true) {
            if (await b.newThread(widget.id)) message = 'chat';
          } else {
            await role(row!['update'] == true ? 'update' : 'install');
            if (!mounted || !active) return;
            await b.refresh();
            if (!mounted || !active) return;
            message = context.tr(row!['update'] == true ? '已更新' : '已安装');
          }
        case 'service':
          final result = await service('install', row!['ticket']);
          if (!mounted || !active) return;
          b.marketInstalled('service');
          message = context.tr('已安装 v{0}', [result['version']]);
      }
      if (mounted && active) Navigator.pop(context, message);
    } catch (e) {
      if (active) {
        setState(() {
          committing = false;
          error = widget.kind == 'service' ? deviceError(e) : businessError(e);
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final ready = row != null && error == null;
    final title = switch (widget.kind) {
      'service' => context.tr('安装服务'),
      _ => row?['name'] as String? ?? context.tr('角色市场'),
    };
    final details = !ready
        ? ''
        : switch (widget.kind) {
            'service' => serviceInstallSummary(context, row!),
            _ => [
              row!['description'] ?? '',
              if (row!['model'] == true) context.tr('包含动态模型'),
            ].join('\n').trim(),
          };
    final label = switch (widget.kind) {
      'service' => context.tr('确认'),
      _ =>
        row?['update'] == true
            ? context.tr('更新角色')
            : row?['local'] == true
            ? context.tr('新建独立对话')
            : context.tr('添加到本机'),
    };
    return PopScope(
      canPop: !committing,
      child: AlertDialog(
        title: Text(title),
        content: error != null
            ? Text(context.tr(error!))
            : !ready || committing
            ? const LinearProgressIndicator()
            : details.isEmpty
            ? null
            : SingleChildScrollView(child: Text(details)),
        actions: [
          if (!committing)
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: Text(context.tr('取消')),
            ),
          if (ready && !committing)
            FilledButton(onPressed: confirm, child: Text(label)),
        ],
      ),
    );
  }
}
