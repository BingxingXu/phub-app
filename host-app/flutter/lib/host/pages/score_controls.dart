import '../strings.dart';
import '../services/distribution.dart';
import 'dart:async';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';

import '../services/business.dart';

/// The grant remains visible and revocable while switching between tabs.
class ScoreControls extends StatefulWidget {
  const ScoreControls({super.key, required this.business});
  final Business business;

  @override
  State<ScoreControls> createState() => _ScoreControlsState();
}

class _ScoreControlsState extends State<ScoreControls> {
  static const systemLabels = {
    'install': '安装',
    'uninstall': '卸载',
    'enable': '启用',
    'disable': '停用',
    'authorize': '本次授权',
    'revoke': '撤销授权',
    'start': '运行',
    'stop': '停止',
    'grantRead': '允许小皮读取一次',
    'revokeRead': '撤销小皮读取权限',
  };
  static const systemNotices = {
    'expired': '单次读取权限已过期。',
    'finished': '本次读取权限已结束。',
    'exited': '服务已退出，请重新授权。',
    'failed': '服务已停止，请检查安装状态。',
  };
  bool busy = false;
  String? error;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    // A different route would obscure the revocation controls.
    if (ModalRoute.isCurrentOf(context) == false) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) {
          unawaited(widget.business.scoreAction('close').catchError((_) {}));
        }
      });
    }
  }

  Future<void> send(String action) async {
    if (busy) return;
    final b = widget.business;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      await b.scoreAction(action);
      if (action == 'grantRead' && mounted && b.score?['reading'] == true) {
        b.expandScore(false);
      }
    } catch (e) {
      error = businessError(e);
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final b = widget.business;
    final data = b.score;
    if (data == null) return const SizedBox.shrink();
    final expanded = b.scoreExpanded;
    final actions = (data['actions'] as List).cast<String>();
    final status = data['installed'] != true
        ? context.tr('未安装')
        : data['enabled'] != true
        ? context.tr('已停用')
        : data['running'] == true
        ? context.tr('运行中')
        : context.tr('已启用');
    final info = ServicePresentation.forId(
      data['serviceId'],
    ).localized(Localizations.localeOf(context).languageCode == 'en');
    final title = info['title'] ?? context.tr('服务');
    Map<String, String> copy(String key) => {
      if (info[key] is Map)
        for (final entry in (info[key] as Map).entries)
          if (entry.value is String &&
              (entry.value as String).trim().isNotEmpty)
            entry.key.toString(): entry.value as String,
    };
    final labels = {
      if (info['step'] case final int step)
        'increment': context.tr('增加 {0}', [step]),
      if (info['minimum'] case final int minimum)
        'reset': context.tr('重置为 {0}', [minimum]),
      ...copy('labels'),
      ...systemLabels,
    };
    final notices = {...copy('notices'), ...systemNotices};
    final notice = error ?? notices[data['notice']];
    // The native snapshot has a normalized value. Legacy profiles may use
    // their own key, which can overlap session metadata when no value exists.
    final value = data['score'] ?? data[info['valueKey']];
    final score = data['running'] == true && value is int ? value : null;
    Widget button(String action) => TextButton(
      key: ValueKey('score-$action'),
      onPressed: busy ? null : () => send(action),
      child: Text(context.tr(labels[action] ?? action)),
    );
    return Material(
      color: Theme.of(context).colorScheme.surfaceContainerLow,
      child: ConstrainedBox(
        constraints: BoxConstraints(
          maxHeight: MediaQuery.sizeOf(context).height * .45,
        ),
        child: SingleChildScrollView(
          primary: false,
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 4),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(
                      context.tr('{0} · {1}', [
                        title,
                        score == null ? status : '$score ${info['unit'] ?? ''}',
                      ]),
                      style: Theme.of(context).textTheme.titleMedium,
                    ),
                  ),
                  if (!expanded && data['authorized'] == true)
                    button(data['reading'] == true ? 'revokeRead' : 'revoke'),
                  IconButton(
                    tooltip: expanded
                        ? context.tr('收起{0}', [title])
                        : context.tr('展开{0}', [title]),
                    onPressed: () => b.expandScore(!expanded),
                    icon: Icon(
                      expanded
                          ? CupertinoIcons.chevron_up
                          : CupertinoIcons.chevron_down,
                    ),
                  ),
                  IconButton(
                    tooltip: context.tr('关闭{0}', [title]),
                    onPressed: busy ? null : () => send('close'),
                    icon: const Icon(CupertinoIcons.xmark),
                  ),
                ],
              ),
              if (notice != null) Text(context.tr(notice)),
              if (expanded) ...[
                Text(
                  '${info['version']} · API ${info['apiVersion']} · $status · ${data['authorized'] == true ? context.tr('本次已授权') : context.tr('未授权')}',
                ),
                if (score != null)
                  Text(
                    (info['valueText'] as String? ?? '{0}')
                        .replaceAll('{0}', score.toString())
                        .replaceAll('{1}', data['revision'].toString()),
                  ),
                if (info['description'] case final String description)
                  Text(description),
                if (data['running'] == true)
                  Text(
                    data['localReady'] == true
                        ? info['readDescription'] ?? ''
                        : context.tr('请在「我的」选择可用的本地模型后再授权小皮读取。'),
                  ),
                Wrap(
                  spacing: 6,
                  children: [
                    for (final key in actions)
                      if (labels.containsKey(key)) button(key),
                  ],
                ),
                if (data['busy'] == true) const LinearProgressIndicator(),
              ],
            ],
          ),
        ),
      ),
    );
  }
}
