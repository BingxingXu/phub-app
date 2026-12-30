import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import '../services/business.dart';
import '../services/channel.dart';
import '../services/local_apps.dart';
import '../strings.dart';
import '../widgets/app_tile.dart';

/// Resolve website selections in the host. Store rows have already been
/// resolved, and tapping their download button authorizes installation.
class AppInstallDialog extends StatefulWidget {
  const AppInstallDialog.market(
    this.business,
    this.host, {
    this.selection,
    this.offer,
    super.key,
  }) : assert((selection == null) != (offer == null));
  const AppInstallDialog.local(this.business, {super.key})
    : host = null,
      selection = null,
      offer = null;
  final Business business;
  final HostChannel? host;
  final String? selection;
  final StoreItem? offer;

  @override
  State<AppInstallDialog> createState() => _AppInstallDialogState();
}

enum _Step { resolving, review, installing, installed, opening }

class _AppInstallDialogState extends State<AppInstallDialog> {
  Business get business => widget.business;
  late final String owner;
  bool get current => mounted && business.scope == owner;
  late StoreItem? item = widget.offer;
  LocalEntry? local;
  _Step step = _Step.resolving;
  String? error;

  @override
  void initState() {
    super.initState();
    owner = business.scope;
    local = item?.copy;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (current) {
        run(
          widget.selection != null
              ? _Step.resolving
              : item?.installed == true
              ? _Step.opening
              : _Step.installing,
        );
      }
    });
  }

  Future<void> run(_Step next) async {
    if (!current) return;
    setState(() {
      step = next;
      error = null;
    });
    try {
      switch (next) {
        case _Step.resolving:
          final rows = await business.items(
            false,
            '',
            selection: widget.selection,
          );
          if (!current) return;
          if (rows.length != 1 ||
              !rows.single.available ||
              rows.single.ownerOnly) {
            throw PlatformException(code: 'unavailable');
          }
          setState(() {
            item = rows.single;
            step = _Step.review;
          });
        case _Step.installing:
          if (widget.host == null) {
            local = await business.installLocalApp();
            if (!mounted || !current) return;
            if (local == null) {
              Navigator.pop(context);
              return;
            }
          } else if (item!.package != null) {
            local = item!.copy ?? await business.downloadPackage(item!);
          } else if (!await business.changeItem(false, item!.id)) {
            throw PlatformException(code: 'failed');
          }
          if (!current) return;
          business.marketInstalled('app');
          setState(() => step = _Step.installed);
        case _Step.opening:
          if (local != null) {
            await business.changeLocalApp(local!, remove: false);
          } else {
            final host = widget.host!;
            final catalog = await host.catalog();
            if (!current) return;
            final app = item!;
            final entry = catalog
                .where(
                  (e) =>
                      app.remote ? e.id == app.target : e.downloadId == app.id,
                )
                .singleOrNull;
            if (entry == null || !entry.available) {
              throw PlatformException(code: 'unavailable');
            }
            await host.open(
              entry.id,
              'market-${DateTime.now().microsecondsSinceEpoch}',
            );
          }
          if (mounted && current) Navigator.pop(context);
        case _Step.review:
        case _Step.installed:
          break;
      }
    } catch (e) {
      if (!mounted || !current) return;
      if (e is PlatformException && e.code == 'cancelled') {
        Navigator.pop(context);
        return;
      }
      setState(() => error = businessError(e));
    }
  }

  @override
  Widget build(BuildContext context) {
    final app = item;
    final installed = step == _Step.installed || app?.installed == true;
    final busy =
        error == null && (step == _Step.installing || step == _Step.opening);
    final loading = step == _Step.resolving && error == null;
    final label = error != null
        ? '重试'
        : installed
        ? '打开'
        : '下载';
    final details = switch (step) {
      _Step.resolving => '',
      _Step.review => [
        context.tr(app?.kind == 'game' ? '小游戏' : '小程序'),
        if (app!.description != app.title) app.description,
      ].join('\n').trim(),
      _Step.installing => context.tr(
        widget.host == null ? '正在安装…' : '正在下载并安装…',
      ),
      _Step.installed => context.tr('安装完成'),
      _Step.opening => context.tr('正在打开…'),
    };
    return PopScope(
      canPop: !busy,
      child: AlertDialog(
        scrollable: true,
        title: Row(
          children: [
            if (app?.iconUrl?.isNotEmpty == true) ...[
              ClipRRect(
                borderRadius: BorderRadius.circular(12),
                child: SizedBox.square(
                  dimension: 44,
                  child: MarketIcon(
                    app!.iconUrl,
                    const Icon(CupertinoIcons.square_grid_2x2),
                  ),
                ),
              ),
              const SizedBox(width: 12),
            ],
            Expanded(
              child: Text(
                local?.title ??
                    app?.title ??
                    context.tr(widget.host == null ? '本地应用' : '应用市场'),
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
              ),
            ),
          ],
        ),
        content: SizedBox(
          width: 320,
          child: Semantics(
            liveRegion: true,
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisSize: MainAxisSize.min,
              children: [
                if (error != null)
                  Text(context.tr(error!))
                else if (details.isNotEmpty)
                  Text(details),
                if (loading || busy) ...[
                  if (!loading) const SizedBox(height: 16),
                  const LinearProgressIndicator(),
                ],
              ],
            ),
          ),
        ),
        actions: [
          if (!busy)
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: Text(context.tr(step == _Step.installed ? '完成' : '取消')),
            ),
          if (!busy && !loading)
            FilledButton(
              onPressed: () {
                if (error == null &&
                    step != _Step.review &&
                    step != _Step.installed) {
                  return;
                }
                run(
                  error != null
                      ? step
                      : installed
                      ? _Step.opening
                      : _Step.installing,
                );
              },
              child: Text(context.tr(label)),
            ),
        ],
      ),
    );
  }
}
