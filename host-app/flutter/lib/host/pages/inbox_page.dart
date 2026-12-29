import '../strings.dart';
import '../widgets/host_glass.dart';
import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../services/business.dart';
import '../services/host_state.dart';
import 'chat_page.dart';
import 'android_roles.dart';

class InboxPage extends ConsumerWidget {
  const InboxPage({super.key, required this.split});
  final bool split;

  String _time(int stamp) {
    if (stamp == 0) return '';
    final d = DateTime.fromMillisecondsSinceEpoch(stamp);
    if (!DateUtils.isSameDay(d, DateTime.now())) return '${d.month}/${d.day}';
    return '${d.hour.toString().padLeft(2, "0")}:${d.minute.toString().padLeft(2, "0")}';
  }

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final colors = Theme.of(context).colorScheme;
    final ink = colors.onSurface;
    final secondary = colors.onSurfaceVariant;
    final accent = colors.primary;
    final (owner, active, busy, _, _) = ref.watch(
      businessProvider.select(
        (b) => (b.scope, b.selected, b.busy, b.draftRevision, b.inboxRevision),
      ),
    );
    final b = ref.read(businessProvider);
    final data = ref.watch(inboxProvider(owner));
    bool valid() => context.mounted && owner == b.scope;
    Future<void> handle(Future<void> Function() action) async {
      if (!valid()) return;
      try {
        await action();
      } catch (e) {
        if (context.mounted && valid()) {
          ScaffoldMessenger.of(
            context,
          ).showSnackBar(SnackBar(content: Text(context.tr(businessError(e)))));
        }
      }
    }

    Future<void> open(ChatRole role, {String? thread, bool create = false}) =>
        handle(() async {
          FocusManager.instance.primaryFocus?.unfocus();
          if (create) {
            if (!await b.newThread(role.id)) return;
          } else {
            await b.selectRole(role.id, thread: thread);
            if (b.selected != (role: role.id, thread: thread)) return;
          }
          if (valid()) {
            ref.read(navigationProvider.notifier).showDetail(true);
          }
        });

    Future<void> options(ChatRole role, {Conversation? entry}) async {
      final action = await showModalBottomSheet<String>(
        context: context,
        showDragHandle: true,
        useSafeArea: true,
        builder: (ctx) => SafeArea(
          child: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                ListTile(
                  leading: ChatAvatar(role, 46),
                  title: Text(role.name),
                  subtitle: role.description.isEmpty
                      ? null
                      : Text(role.description),
                ),
                const Divider(),
                if (entry != null ||
                    !b.supports('newThread') ||
                    !b.supports('threads'))
                  ListTile(
                    leading: Icon(CupertinoIcons.chat_bubble),
                    title: Text(context.tr('进入对话')),
                    onTap: () => Navigator.pop(ctx, 'open'),
                  ),
                if (b.supports('newThread') && b.supports('threads'))
                  ListTile(
                    enabled: !busy,
                    leading: Icon(CupertinoIcons.plus_bubble),
                    title: Text(context.tr('新建对话')),
                    onTap: () => Navigator.pop(ctx, 'new'),
                  ),
                if (role.editable && b.supports('role.edit'))
                  ListTile(
                    enabled: !busy,
                    leading: Icon(CupertinoIcons.square_pencil),
                    title: Text(context.tr('编辑角色')),
                    onTap: () => Navigator.pop(ctx, 'edit'),
                  ),
                if (entry != null)
                  ListTile(
                    enabled: !busy,
                    leading: Icon(CupertinoIcons.trash),
                    title: Text(
                      busy ? context.tr('回复结束后可删除') : context.tr('删除会话'),
                    ),
                    onTap: () => Navigator.pop(ctx, 'delete'),
                  ),
              ],
            ),
          ),
        ),
      );
      if (!context.mounted || !valid()) return;
      if (action == 'edit') {
        return handle(() => b.rolePage('role.edit', role: role));
      }
      if (action == 'open') return open(role, thread: entry?.thread);
      if (action == 'new') return open(role, create: true);
      if (action != 'delete' || entry == null) return;
      final confirmed = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          title: Text(context.tr('删除会话？')),
          content: Text(
            context.tr('将清除与{0}的这条会话及草稿，其他会话不受影响。无法撤销。', [role.name]),
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: Text(context.tr('取消')),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: Text(context.tr('删除')),
            ),
          ],
        ),
      );
      if (confirmed == true) await handle(() => b.clearConversation(entry.key));
    }

    Widget shortcut(ChatRole role) {
      void showRole() => open(role);
      void editRole() => options(role);

      final selected = split && active == (role: role.id, thread: null);
      return Semantics(
        label: context.tr('与{0}聊天', [role.name]),
        button: true,
        selected: selected,
        excludeSemantics: true,
        onTap: showRole,
        onLongPress: editRole,
        child: wideHome(context)
            ? ListTile(
                selected: selected,
                leading: ChatAvatar(role, 48),
                title: Text(role.name),
                subtitle: role.description.isEmpty
                    ? null
                    : Text(
                        role.description,
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                      ),
                onTap: showRole,
                onLongPress: editRole,
              )
            : InkWell(
                borderRadius: BorderRadius.circular(16),
                onTap: showRole,
                onLongPress: editRole,
                child: SizedBox(
                  width: 74,
                  child: Column(
                    mainAxisAlignment: MainAxisAlignment.center,
                    children: [
                      DecoratedBox(
                        decoration: BoxDecoration(
                          shape: BoxShape.circle,
                          border: Border.all(
                            color: selected ? accent : Colors.transparent,
                            width: 2,
                          ),
                        ),
                        child: Padding(
                          padding: const EdgeInsets.all(2),
                          child: ChatAvatar(role, 48),
                        ),
                      ),
                      const SizedBox(height: 5),
                      Text(
                        role.name,
                        style: TextStyle(
                          color: selected ? accent : ink,
                          fontWeight: FontWeight.w600,
                          fontSize: 13,
                        ),
                        overflow: TextOverflow.ellipsis,
                        maxLines: 1,
                      ),
                    ],
                  ),
                ),
              ),
      );
    }

    Widget recent(Conversation entry) {
      final role = entry.role;
      final draft = b.draftFor(entry.key).trim();
      final preview = busy && entry.key == active
          ? context.tr('正在回复…')
          : draft.isEmpty
          ? entry.text
          : context.tr('草稿 · {0}', [draft]);
      final selected = split && active == entry.key;
      return Semantics(
        key: ValueKey(entry.key),
        label: context.tr('最近与{0}的对话，{1}', [role.name, preview]),
        button: true,
        selected: selected,
        excludeSemantics: true,
        onTap: () => open(role, thread: entry.thread),
        onLongPress: () => options(role, entry: entry),
        child: Ink(
          color: selected ? colors.primaryContainer : Colors.transparent,
          child: InkWell(
            onTap: () => open(role, thread: entry.thread),
            onLongPress: () => options(role, entry: entry),
            onSecondaryTap: () => options(role, entry: entry),
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 13),
              child: Row(
                children: [
                  ChatAvatar(role, 42),
                  const SizedBox(width: 10),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Row(
                          children: [
                            Expanded(
                              child: Text(
                                role.name,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(
                                  color: ink,
                                  fontWeight: FontWeight.bold,
                                  fontSize: 16,
                                ),
                              ),
                            ),
                            if (entry.thread != null)
                              Padding(
                                padding: EdgeInsets.only(right: 5),
                                child: Icon(
                                  CupertinoIcons.chat_bubble_2,
                                  size: 15,
                                  color: secondary,
                                  semanticLabel: context.tr('独立会话'),
                                ),
                              ),
                            if (entry.updatedAt != 0)
                              Text(
                                _time(entry.updatedAt),
                                style: TextStyle(
                                  fontSize: 11,
                                  color: secondary,
                                ),
                              ),
                          ],
                        ),
                        const SizedBox(height: 4),
                        Text(
                          preview,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(
                            fontSize: 13,
                            color: draft.isEmpty ? secondary : accent,
                          ),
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

    final canImport = b.supports('localRoles') || b.supports('flutterPages');
    final rows = data.value ?? const <Conversation>[];
    final seen = rows.map((e) => e.key).toSet();
    final roles = {for (final role in b.roles) role.id: role};
    final items = [
      for (final key in {if (busy) active, ...b.draftKeys})
        if (!seen.contains(key) &&
            ((busy && key == active) || b.draftFor(key).trim().isNotEmpty))
          if (roles[key.role] case final role?)
            Conversation(role, '', 0, thread: key.thread),
      ...rows,
    ];
    return Material(
      color: Colors.transparent,
      child: Center(
        child: ConstrainedBox(
          constraints: homeWidth,
          child: RefreshIndicator(
            onRefresh: b.refresh,
            child: HomeSections(
              key: PageStorageKey('inbox-$owner'),
              header: HomeHeader(
                context.tr('聊天'),
                context.tr('角色市场'),
                b.supports('role.directory')
                    ? () => handle(() => b.rolePage('role.directory'))
                    : null,
              ),
              first: HomeCard(
                title: context.tr('我的角色'),
                icon: CupertinoIcons.person_2,
                addLabel: b.supports('role.create')
                    ? context.tr(canImport ? '导入角色' : '创建角色')
                    : null,
                onAdd: busy
                    ? null
                    : () => handle(
                        () => canImport
                            ? importRole(context, b)
                            : b.rolePage('role.create'),
                      ),
                children: [
                  if (roles.isEmpty)
                    HomeEmpty(context.tr('暂无角色'))
                  else if (wideHome(context))
                    for (final (i, role) in roles.values.indexed) ...[
                      if (i > 0) const Divider(height: 1, indent: 68),
                      shortcut(role),
                    ]
                  else
                    SingleChildScrollView(
                      scrollDirection: Axis.horizontal,
                      child: Row(
                        children: [
                          for (final role in roles.values)
                            KeyedSubtree(
                              key: ValueKey(role.id),
                              child: shortcut(role),
                            ),
                        ],
                      ),
                    ),
                ],
              ),
              second: HomeCard(
                title: context.tr('最近对话'),
                icon: CupertinoIcons.chat_bubble_2,
                inset: false,
                children: [
                  if (data.hasError)
                    TextButton.icon(
                      icon: Icon(CupertinoIcons.arrow_clockwise),
                      onPressed: () => ref.invalidate(inboxProvider(owner)),
                      label: Text(context.tr('重试加载会话')),
                    ),
                  if (data.isLoading && !data.hasValue)
                    const LinearProgressIndicator(),
                  if (items.isEmpty && !data.isLoading && !data.hasError)
                    HomeEmpty(context.tr('选择角色开始聊天')),
                  for (final (i, entry) in items.indexed) ...[
                    if (i > 0)
                      const Divider(height: 1, indent: 68, endIndent: 16),
                    recent(entry),
                  ],
                  if (b.supports('roles'))
                    TextButton(
                      onPressed: busy
                          ? null
                          : () => handle(() => b.openNativePage('roles')),
                      child: Text(
                        b.supports('allConversations')
                            ? context.tr('全部历史与角色管理')
                            : context.tr('管理角色'),
                      ),
                    ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}
