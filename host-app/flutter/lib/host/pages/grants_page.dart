import '../strings.dart';
import '../widgets/host_glass.dart';
import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';

import '../services/channel.dart';

class GrantsPage extends StatefulWidget {
  const GrantsPage({super.key, required this.host});
  final HostChannel host;

  @override
  State<GrantsPage> createState() => _GrantsPageState();
}

class _GrantsPageState extends State<GrantsPage> with WidgetsBindingObserver {
  int _revision = 0;
  List<NetworkGrant>? _items;
  String? _notice;
  String? _revoking;
  bool _visible = true;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _load();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _visible = true;
      _load();
    } else if (state == AppLifecycleState.paused ||
        state == AppLifecycleState.hidden) {
      _visible = false;
      ++_revision;
      setState(() {
        _items = null;
        _notice = null;
      });
    }
  }

  Future<void> _load({String? result}) async {
    final revision = ++_revision;
    setState(() {
      _items = null;
      _notice = null;
    });
    List<NetworkGrant>? data;
    try {
      data = await widget.host.grants();
    } on MissingPluginException {
      result = '当前宿主不支持管理网络授权';
    } catch (_) {
      result = '无法读取网络授权，请重试';
    }
    if (!mounted || revision != _revision) return;
    setState(() {
      _items = data;
      _notice = result;
    });
  }

  Future<void> _revoke(NetworkGrant grant) async {
    if (_revoking != null || _items?.contains(grant) != true) return;
    final revision = _revision;
    setState(() => _revoking = grant.id);
    bool success;
    try {
      success = await widget.host.revoke(grant.id);
    } catch (_) {
      success = false;
    }
    if (!mounted) return;
    _revoking = null;
    if (!_visible) return;
    // A resume may have switched accounts. Re-read without carrying a result
    // intended for the previous owner into the new view.
    await _load(
      result: revision != _revision
          ? null
          : success
          ? context.tr('已撤销网络授权')
          : context.tr('未能撤销授权，请重试'),
    );
  }

  @override
  Widget build(BuildContext context) {
    final grants = _items;
    return Scaffold(
      appBar: HostAppBar(
        title: Text(context.tr('网络授权')),
        backLabel: context.tr('返回应用'),
        actions: [
          IconButton(
            tooltip: context.tr('刷新授权'),
            onPressed: _revoking == null ? _load : null,
            icon: const Icon(CupertinoIcons.arrow_clockwise),
          ),
        ],
      ),
      body: SafeArea(
        top: false,
        child: Align(
          alignment: Alignment.topCenter,
          child: ConstrainedBox(
            constraints: profileWidth,
            child: Padding(
              padding: profileInsets,
              child: HostPanel(
                child: ListView.builder(
                  shrinkWrap: grants == null || grants.length < 6,
                  padding: const EdgeInsets.symmetric(
                    horizontal: 20,
                    vertical: 18,
                  ),
                  itemCount: 1 + (grants?.length ?? 0),
                  itemBuilder: (_, i) {
                    if (i == 0) {
                      return Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            context.tr(
                              '这里只列出你同意小程序访问的域名组。撤销后，小程序再次访问时需重新征得同意。',
                            ),
                            style: TextStyle(
                              color: Theme.of(
                                context,
                              ).colorScheme.onSurfaceVariant,
                              fontSize: 15,
                            ),
                          ),
                          if (_notice != null)
                            Semantics(
                              liveRegion: true,
                              child: Text(
                                context.tr(_notice!),
                                style: TextStyle(
                                  color: Theme.of(
                                    context,
                                  ).colorScheme.onSurface,
                                  fontSize: 16,
                                ),
                              ),
                            ),
                          if (grants == null && _notice == null)
                            const LinearProgressIndicator()
                          else if (grants == null)
                            TextButton(
                              onPressed: _load,
                              child: Text(context.tr('重试')),
                            )
                          else if (grants.isEmpty)
                            Padding(
                              padding: EdgeInsets.only(top: 12),
                              child: Text(context.tr('暂无网络授权')),
                            ),
                        ],
                      );
                    }
                    final grant = grants![i - 1];
                    return Padding(
                      padding: const EdgeInsets.only(top: 12),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          const Divider(),
                          Text(
                            grant.appName.isEmpty ? grant.appId : grant.appName,
                            style: TextStyle(
                              color: Theme.of(context).colorScheme.onSurface,
                              fontSize: 18,
                              fontWeight: FontWeight.w600,
                            ),
                          ),
                          Text(
                            [
                              grant.group,
                              if (grant.preview) context.tr('预览版'),
                              grant.persist
                                  ? context.tr('持久授权')
                                  : context.tr('临时授权'),
                            ].join(' · '),
                            style: TextStyle(
                              color: Theme.of(
                                context,
                              ).colorScheme.onSurfaceVariant,
                              fontSize: 14,
                            ),
                          ),
                          const SizedBox(height: 6),
                          Text(
                            grant.origins.join('\n'),
                            style: TextStyle(
                              color: Theme.of(context).colorScheme.onSurface,
                              fontSize: 15,
                            ),
                          ),
                          Align(
                            alignment: Alignment.centerRight,
                            child: TextButton(
                              style: TextButton.styleFrom(
                                foregroundColor: Theme.of(
                                  context,
                                ).colorScheme.error,
                              ),
                              onPressed: _revoking == null
                                  ? () => _revoke(grant)
                                  : null,
                              child: Text(
                                _revoking == grant.id
                                    ? context.tr('撤销中')
                                    : context.tr('撤销授权'),
                                semanticsLabel: context.tr('撤销 {0} 的 {1} 授权', [
                                  grant.appName,
                                  grant.group,
                                ]),
                              ),
                            ),
                          ),
                        ],
                      ),
                    );
                  },
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}
