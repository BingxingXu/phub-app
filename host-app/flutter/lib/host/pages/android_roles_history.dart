part of 'android_roles.dart';

class _History extends ConsumerStatefulWidget {
  const _History(this.api);
  final _RoleBridge api;
  @override
  ConsumerState<_History> createState() => _HistoryState();
}

class _HistoryState extends ConsumerState<_History> {
  Business get b => widget.api.b;
  bool get active => mounted && widget.api.current;
  bool busy = false;
  List<ArchivedChat> chats = [];
  String? error;
  @override
  void initState() {
    super.initState();
    run(load);
  }

  Future<void> load() async {
    chats = await b.allConversations();
  }

  Future<void> run(Future<void> Function() action) async {
    if (!active || busy) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      await action();
    } catch (e) {
      if (active) error = businessError(e);
    } finally {
      if (active) setState(() => busy = false);
    }
  }

  Future<void> remove(ArchivedChat row) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text(context.tr('删除这段对话？')),
        content: Text(context.tr('将删除与「{0}」的这段聊天记录，操作无法撤销。', [row.name])),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: Text(context.tr('取消')),
          ),
          TextButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(context.tr('确认删除')),
          ),
        ],
      ),
    );
    if (!active || confirmed != true) return;
    await b.discardConversation(row);
    if (active) await load();
  }

  Future<void> open(ArchivedChat row, {bool move = false}) async {
    final key = row.key;
    if (key == null || move) {
      final choices = b.roles.where((role) => role.id != key?.role).toList();
      final picked = await showModalBottomSheet<ChatRole>(
        context: context,
        useSafeArea: true,
        builder: (ctx) => SafeArea(
          child: ListView(
            shrinkWrap: true,
            children: [
              ListTile(
                title: Text(context.tr('选择接续对话的角色')),
                subtitle: Text(context.tr('历史记录将移入该角色的新独立会话，其他对话不受影响。')),
              ),
              if (choices.isEmpty)
                ListTile(title: Text(context.tr('请先创建或添加另一个角色'))),
              for (final role in choices)
                ListTile(
                  title: Text(role.name),
                  subtitle: Text(
                    role.description,
                    maxLines: 2,
                    overflow: TextOverflow.ellipsis,
                  ),
                  onTap: () => Navigator.pop(ctx, role),
                ),
            ],
          ),
        ),
      );
      if (!active ||
          picked == null ||
          !await b.restoreConversation(row, picked)) {
        return;
      }
    } else {
      await b.selectRole(key.role, thread: key.thread);
      if (b.selected != key) return;
    }
    if (!mounted || !widget.api.current) return;
    ref.read(navigationProvider.notifier)
      ..select(0)
      ..showDetail(true);
    Navigator.popUntil(
      context,
      (route) => !{'roles.history', 'roles'}.contains(route.settings.name),
    );
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: HostAppBar(
      title: Text(context.tr('全部历史')),
      actions: [
        IconButton(
          tooltip: context.tr('刷新'),
          onPressed: busy ? null : () => run(load),
          icon: const Icon(CupertinoIcons.arrow_clockwise),
        ),
      ],
    ),
    body: SafeArea(
      child: Center(
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 680),
          child: ListView(
            children: [
              if (busy && chats.isEmpty) const LinearProgressIndicator(),
              if (error != null) ListTile(title: Text(context.tr(error!))),
              if (!busy && error == null && chats.isEmpty)
                ListTile(title: Text(context.tr('暂无聊天记录'))),
              for (final row in chats)
                ListTile(
                  enabled: !busy,
                  leading: Icon(
                    row.key == null
                        ? CupertinoIcons.person_crop_circle_badge_xmark
                        : CupertinoIcons.chat_bubble,
                  ),
                  title: Text(
                    row.name,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                  ),
                  subtitle: Text(
                    '${row.key == null ? context.tr('角色已移除 · 点击找回\n') : ""}${row.preview}',
                    maxLines: 3,
                    overflow: TextOverflow.ellipsis,
                  ),
                  onTap: () => run(() => open(row)),
                  trailing: PopupMenuButton<String>(
                    icon: const Icon(CupertinoIcons.ellipsis),
                    enabled: !busy,
                    onSelected: (option) => run(
                      () => option == 'remove'
                          ? remove(row)
                          : open(row, move: true),
                    ),
                    itemBuilder: (_) => [
                      PopupMenuItem(
                        value: 'move',
                        child: Text(
                          row.key == null
                              ? context.tr('找回对话')
                              : context.tr('重新分配角色'),
                        ),
                      ),
                      PopupMenuItem(
                        value: 'remove',
                        child: Text(context.tr('删除对话')),
                      ),
                    ],
                  ),
                ),
            ],
          ),
        ),
      ),
    ),
  );
}
