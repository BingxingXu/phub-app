import '../strings.dart';
import '../widgets/host_glass.dart';
import '../widgets/avatar_view.dart';

import 'dart:async';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../services/business.dart';
import '../services/chat_ffi.dart' show normalizeRoleEdit, chatData;
import '../services/host_state.dart';

part 'android_roles_editor.dart';
part 'android_roles_history.dart';

typedef _Data = Map<String, dynamic>;

Future<void> openAndroidRoles(
  BuildContext context,
  Business b,
  String page,
  String? roleId,
) async {
  if (!const {
        'role.create',
        'role.edit',
        'role.directory',
        'roles',
      }.contains(page) ||
      (page == 'role.edit') != (roleId != null)) {
    throw ArgumentError.value(page);
  }
  final bridge = _RoleBridge(b, page);
  await Navigator.of(context).push<void>(
    MaterialPageRoute(
      settings: RouteSettings(name: page),
      builder: (_) => page == 'role.create' || page == 'role.edit'
          ? _Editor(bridge, roleId)
          : _Library(bridge),
    ),
  );
}

Future<void> importRole(BuildContext context, Business b) async {
  final bridge = _RoleBridge(b, 'role.create');
  final file = await b.pickManifest(role: true);
  if (!context.mounted || !bridge.current || file == null) return;
  final row = file['data'] is Map ? file['data'] as Map : file;
  final fields = {
    'name': row['name'],
    'prompt': row['prompt'] ?? row['systemPrompt'] ?? row['description'],
    'scenario': row['scenario'] ?? '',
    'greeting': row['greeting'] ?? row['first_mes'] ?? '',
  };
  if (fields.values.any((v) => v is! String) ||
      fields['name'].trim().isEmpty ||
      fields['prompt'].trim().isEmpty) {
    throw PlatformException(code: 'invalid_role_file');
  }
  await Navigator.push<void>(
    context,
    MaterialPageRoute(builder: (_) => _Editor(bridge, null, imported: fields)),
  );
  if (bridge.current) await b.refresh();
}

/// A late file picker, network or preview result must never apply to a replacement account.
class _RoleBridge {
  _RoleBridge(this.b, this.page) : scope = b.scope;
  final Business b;
  final String page, scope;
  bool get basic => b.supports('localRoles');
  bool get current => scope.isNotEmpty && b.scope == scope;
  Future<_Data> call(
    String action, [
    Map<String, Object?> args = const {},
  ]) async {
    if (!current) throw PlatformException(code: 'account_changed');
    final value = await b.androidCall('hostRoles', {
      'page': page,
      'action': action,
      ...args,
    });
    if (!current) throw PlatformException(code: 'account_changed');
    return value;
  }

  Future<void> release(String action, [String? draft]) async {
    if (!current) return;
    try {
      await call(action, {'draft': ?draft});
    } on PlatformException {
      // Engine disposal also releases its pending editor and preview.
    }
  }
}

// Inbox changes (including resume and new messages) do not change a portrait.
final _photos = FutureProvider.autoDispose.family<Uint8List?, (String, bool)>((
  ref,
  key,
) async {
  final (active, _, _) = ref.watch(
    businessProvider.select(
      (b) => (
        b.supports('rolePortrait') || b.supports('androidPlugins'),
        b.scope,
        !key.$2 && b.roles.any((role) => role.id == key.$1),
      ),
    ),
  );
  if (!active) return null;
  final bridge = _RoleBridge(
    ref.read(businessProvider),
    key.$2 ? 'role.directory' : 'roles',
  );
  return (await bridge.call('portrait', {'id': key.$1}))['photo'] as Uint8List?;
}, retry: (_, _) => null);

/// A single account-bound read shared by the inbox, message list, and header.
class AndroidRolePortrait extends StatelessWidget {
  const AndroidRolePortrait({
    super.key,
    required this.roleId,
    required this.size,
    required this.fallback,
    this.remote = false,
  });
  final String roleId;
  final double size;
  final Widget fallback;
  final bool remote;
  @override
  Widget build(BuildContext context) {
    if (roleId.isEmpty) return fallback;
    return Consumer(
      builder: (context, ref, _) {
        final portrait = ref.watch(_photos((roleId, remote)));
        // A pending disk read is not evidence that the role has no portrait.
        if (portrait.isLoading) {
          return SizedBox.square(
            dimension: size,
            child: DecoratedBox(
              decoration: BoxDecoration(
                shape: BoxShape.circle,
                color: Theme.of(context).colorScheme.surfaceContainerHighest,
              ),
            ),
          );
        }
        final photo = portrait.asData?.value;
        if (photo == null) return fallback;
        return ClipOval(
          child: Image.memory(
            photo,
            width: size,
            height: size,
            fit: BoxFit.cover,
            cacheWidth: (size * MediaQuery.devicePixelRatioOf(context)).ceil(),
            errorBuilder: (_, _, _) => fallback,
          ),
        );
      },
    );
  }
}

List<_Data> _rows(dynamic items) => [
  for (final item in items as List) _Data.from(item as Map),
];

Future<bool?> _confirmRoleRemoval(
  BuildContext context,
  _RoleBridge api,
  _Data row,
) async {
  final personal = (row['id'] as String).startsWith('local:');
  var clear = true;
  final yes = await confirmRemoval(
    context,
    title: context.tr('移除「{0}」？', [row['name']]),
    message: api.basic
        ? context.tr('角色将从本机列表移除，聊天记录可在全部历史中接续或删除。')
        : personal
        ? context.tr('自建角色及其头像、模型和提示词将被删除，无法恢复。聊天记录会保留。')
        : context.tr('角色将从本机列表移除，聊天记录会保留。'),
    action: context.tr('从本机移除'),
    extra: personal
        ? null
        : StatefulBuilder(
            builder: (ctx, update) => CheckboxListTile(
              contentPadding: EdgeInsets.zero,
              value: clear,
              title: Text(ctx.tr('同时清除个人设置')),
              onChanged: (v) => update(() => clear = v!),
            ),
          ),
  );
  return yes == true ? clear : null;
}

Future<void> _removeRole(_RoleBridge api, _Data row, bool reset) async {
  await api.call('remove', {
    'id': row['id'],
    'reset': reset,
    if (api.basic) 'revision': row['revision'],
  });
}

Future<void> removeRoleShortcut(
  BuildContext context,
  Business b,
  String id,
) async {
  final api = _RoleBridge(b, 'roles');
  final data = await api.call('list');
  if (!context.mounted || !api.current || b.busy) return;
  final row = _rows(data['rows'])
      .where((item) => item['id'] == id)
      .singleOrNull;
  if (row == null || row['builtin'] == true || row['local'] != true) return;
  final reset = await _confirmRoleRemoval(context, api, row);
  if (!context.mounted || !api.current || reset == null || b.busy) return;
  await _removeRole(api, row, reset);
  if (api.current) await b.refresh();
}

class _Library extends ConsumerStatefulWidget {
  const _Library(this.bridge);
  final _RoleBridge bridge;
  @override
  ConsumerState<_Library> createState() => _LibraryState();
}

class _LibraryState extends ConsumerState<_Library> {
  _RoleBridge get api => widget.bridge;
  Business get b => api.b;
  bool get market => api.page == 'role.directory';
  List<_Data> rows = [];
  String query = '', category = '全部';
  String? error;
  bool more = false, busy = false, favorites = false;
  String? tag;

  @override
  void initState() {
    super.initState();
    load();
  }

  Future<void> load({bool next = false}) async {
    if (busy) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      final value = await api.call('list', {'more': next});
      if (!mounted) return;
      rows = _rows(value['rows']);
      more = value['more'] == true;
      if (value['partial'] == true) error = context.tr('部分标签或收藏未能同步，请重试。');
    } catch (e) {
      error = businessError(e);
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> editor([String? id]) async {
    await openAndroidRoles(
      context,
      b,
      id == null ? 'role.create' : 'role.edit',
      id,
    );
    if (!mounted || !api.current) return;
    await b.refresh();
    if (mounted && api.current) await load();
  }

  Future<void> details(_Data row) async {
    if (busy) return;
    final id = row['id'] as String;
    final local = row['local'] == true;
    final allowed = local || b.signedIn;
    final result = await showModalBottomSheet<String>(
      context: context,
      showDragHandle: true,
      isScrollControlled: true,
      constraints: BoxConstraints(
        maxHeight: MediaQuery.sizeOf(context).height * .85,
      ),
      builder: (ctx) => SafeArea(
        child: ListView(
          shrinkWrap: true,
          padding: const EdgeInsets.all(20),
          children: [
            Center(child: avatar(row, 76)),
            Text(
              row['name'],
              textAlign: TextAlign.center,
              style: Theme.of(ctx).textTheme.headlineSmall,
            ),
            const SizedBox(height: 12),
            Text(
              row['description'].toString().isEmpty
                  ? context.tr('本机角色')
                  : row['description'],
            ),
            if (row['model'] == true)
              Text(
                !api.basic || avatarAvailable
                    ? context.tr('包含动态模型')
                    : context.tr('此构建未启用动态形象，仅安装角色资料'),
              ),
            if (row['prompt'] is String &&
                row['prompt'] != '' &&
                row['prompt'] != row['description'])
              ListTile(
                contentPadding: EdgeInsets.zero,
                title: Text(context.tr('提示词')),
                subtitle: Text(row['prompt']),
              ),
            if (row['greeting'] is String && row['greeting'] != '')
              ListTile(
                contentPadding: EdgeInsets.zero,
                title: Text(context.tr('开场白')),
                subtitle: Text(row['greeting']),
              ),
            if (market && b.signedIn)
              Wrap(
                children: [
                  TextButton.icon(
                    onPressed: () => Navigator.pop(ctx, 'like'),
                    icon: Icon(
                      row['liked'] == true
                          ? CupertinoIcons.heart_fill
                          : CupertinoIcons.heart,
                    ),
                    label: Text(
                      '${row['liked'] == true ? context.tr('已赞') : context.tr('点赞')} ${row['likes'] ?? ''}',
                    ),
                  ),
                  TextButton.icon(
                    onPressed: () => Navigator.pop(ctx, 'favorite'),
                    icon: Icon(
                      row['favorite'] == true
                          ? CupertinoIcons.star_fill
                          : CupertinoIcons.star,
                    ),
                    label: Text(
                      row['favorite'] == true
                          ? context.tr('取消收藏')
                          : context.tr('收藏角色'),
                    ),
                  ),
                ],
              ),
            if (market && row['recording'] == true && b.signedIn)
              _Listen(api, {'id': id}, 'recording', context.tr('试听角色原声')),
            const Divider(),
            if (local &&
                (!api.basic ||
                    (row['builtin'] != true && row['editable'] != false)))
              ListTile(
                leading: const Icon(CupertinoIcons.square_pencil),
                title: Text(context.tr('编辑角色')),
                onTap: () => Navigator.pop(ctx, 'edit'),
              ),
            if (local && row['builtin'] != true)
              ListTile(
                leading: const Icon(CupertinoIcons.trash),
                title: Text(context.tr('从本机移除')),
                onTap: () => Navigator.pop(ctx, 'remove'),
              ),
            if (!local && allowed)
              OutlinedButton(
                onPressed: () => Navigator.pop(ctx, 'install'),
                child: Text(context.tr('添加到本机')),
              ),
            FilledButton(
              onPressed: allowed || b.supports('login')
                  ? () => Navigator.pop(ctx, allowed ? 'chat' : 'login')
                  : null,
              child: Text(
                allowed ? context.tr('新建独立对话') : context.tr('登录后添加角色'),
              ),
            ),
          ],
        ),
      ),
    );
    if (result == null || !mounted || !api.current || busy) return;
    if (result == 'edit') return editor(id);
    final reset = result == 'remove'
        ? await _confirmRoleRemoval(context, api, row)
        : null;
    if (!mounted || !api.current || result == 'remove' && reset == null) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      if (result == 'login') {
        await b.account('login');
        return;
      }
      if (result == 'like' || result == 'favorite') {
        final previous = row[result == 'like' ? 'liked' : 'favorite'];
        row.addAll(
          await api.call(result, {'id': id, 'enabled': previous != true}),
        );
        return;
      }
      if (result == 'remove') {
        await _removeRole(_RoleBridge(b, 'roles'), row, reset!);
      } else if (!local) {
        String? token;
        try {
          if (api.basic && avatarAvailable && row['model'] == true) {
            final bundle = await api.call('avatarPackage', {'id': id});
            token = bundle['token'] as String;
            if (!mounted || !api.current) return;
            await validateAvatar(bundle['zip'], bundle['digest']);
            if (!mounted || !api.current) return;
          }
          await api.call('install', {'id': id, 'modelToken': ?token});
        } finally {
          if (token != null && api.current) {
            try {
              await b.avatar('discard', {'token': token});
            } on PlatformException {
              // Account replacement also discards pending models.
            }
          }
        }
      }
      if (!mounted || !api.current) return;
      await b.refresh();
      if (!mounted || !api.current) return;
      if (result == 'chat' && await b.newThread(id)) {
        if (!mounted || !api.current) return;
        ref.read(navigationProvider.notifier)
          ..select(0)
          ..showDetail(true);
        Navigator.popUntil(
          context,
          (route) => !{'role.directory', 'roles'}.contains(route.settings.name),
        );
        return;
      }
      if (market) {
        row['local'] = b.roles.any((r) => r.id == id);
        if (api.basic) row['editable'] = row['local'];
        if (api.basic && row['local'] == true) {
          final installed = await _RoleBridge(b, 'roles').call('list');
          if (!mounted || !api.current) return;
          row['revision'] = _rows(installed['rows'])
              .firstWhere((r) => r['id'] == id)['revision'];
        }
      } else {
        rows.removeWhere((item) => item['id'] == id);
      }
    } catch (e) {
      error = businessError(e);
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Widget avatar(_Data row, double size) => AndroidRolePortrait(
    roleId: row['id'],
    size: size,
    remote: market && row['local'] != true,
    fallback: CircleAvatar(
      radius: size / 2,
      child: Text(row['name'].toString().characters.firstOrNull ?? '·'),
    ),
  );

  @override
  Widget build(BuildContext context) {
    final visible = rows.where((row) {
      final tags = (row['tags'] as List).join(' ');
      final description = row['description'] as String;
      final fiction =
          tags.contains('文游') ||
          description.contains('文字游戏') ||
          description.contains('文游');
      return (!favorites || row['favorite'] == true) &&
          (tag == null || (row['tags'] as List).contains(tag)) &&
          (category == '全部' || (category == '文游') == fiction) &&
          '${row['name']} $description $tags'.toLowerCase().contains(
            query.toLowerCase(),
          );
    }).toList();
    return Scaffold(
      appBar: HostAppBar(
        title: Text(market ? context.tr('角色目录') : context.tr('管理角色')),
        actions: [
          if (!market && b.supports('allConversations'))
            IconButton(
              tooltip: context.tr('全部历史'),
              icon: const Icon(CupertinoIcons.clock),
              onPressed: busy
                  ? null
                  : () => Navigator.push<void>(
                      context,
                      MaterialPageRoute(
                        builder: (_) => _History(api),
                        settings: const RouteSettings(name: 'roles.history'),
                      ),
                    ),
            ),
          if (!market && b.supports('role.create'))
            IconButton(
              tooltip: context.tr('创建角色'),
              icon: const Icon(CupertinoIcons.person_badge_plus),
              onPressed: busy ? null : editor,
            ),
        ],
      ),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 680),
            child: RefreshIndicator(
              onRefresh: load,
              child: ListView(
                physics: const AlwaysScrollableScrollPhysics(),
                padding: const EdgeInsets.all(16),
                children: [
                  TextField(
                    decoration: InputDecoration(
                      prefixIcon: Icon(CupertinoIcons.search),
                      hintText: context.tr('搜索角色或标签'),
                    ),
                    onChanged: (s) => setState(() => query = s.trim()),
                  ),
                  if (market)
                    Wrap(
                      spacing: 8,
                      children: [
                        if (b.signedIn)
                          FilterChip(
                            label: Text(context.tr('收藏')),
                            selected: favorites,
                            onSelected: (v) => setState(() => favorites = v),
                          ),
                        for (final name in ['全部', '聊天角色', '文游'])
                          ChoiceChip(
                            label: Text(context.tr(name)),
                            selected: category == name,
                            onSelected: (_) => setState(() => category = name),
                          ),
                      ],
                    ),
                  if (market)
                    SingleChildScrollView(
                      scrollDirection: Axis.horizontal,
                      child: Row(
                        children: [
                          for (final item in {
                            ?tag,
                            for (final row in rows)
                              ...(row['tags'] as List).cast<String>(),
                          })
                            Padding(
                              padding: const EdgeInsets.only(right: 8),
                              child: FilterChip(
                                label: Text('#$item'),
                                selected: tag == item,
                                onSelected: (v) =>
                                    setState(() => tag = v ? item : null),
                              ),
                            ),
                        ],
                      ),
                    ),
                  if (!market && b.supports('role.directory'))
                    ListTile(
                      leading: const Icon(CupertinoIcons.compass),
                      title: Text(context.tr('角色目录')),
                      trailing: const Icon(CupertinoIcons.chevron_forward),
                      onTap: busy
                          ? null
                          : () async {
                              await b.rolePage('role.directory');
                              if (mounted && api.current) await load();
                            },
                    ),
                  if (busy) const LinearProgressIndicator(),
                  if (error != null)
                    ListTile(
                      title: Text(context.tr(error!)),
                      trailing: TextButton(
                        onPressed: load,
                        child: Text(context.tr('重试')),
                      ),
                    ),
                  if (!busy && error == null && visible.isEmpty)
                    Padding(
                      padding: EdgeInsets.all(32),
                      child: Center(child: Text(context.tr('没有找到角色'))),
                    ),
                  for (final row in visible)
                    ListTile(
                      leading: avatar(row, 44),
                      title: Text(row['name']),
                      subtitle: Text(
                        row['description'],
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                      ),
                      trailing: market && row['local'] == true
                          ? const Icon(CupertinoIcons.checkmark_circle)
                          : const Icon(CupertinoIcons.chevron_forward),
                      onTap: busy ? null : () => details(row),
                    ),
                  if (more)
                    TextButton(
                      onPressed: busy ? null : () => load(next: true),
                      child: Text(context.tr('加载更多')),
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

class _Listen extends StatefulWidget {
  const _Listen(this.api, this.args, this.action, this.title);
  final _RoleBridge api;
  final Map<String, Object?> args;
  final String action, title;
  @override
  State<_Listen> createState() => _ListenState();
}

class _ListenState extends State<_Listen> {
  bool playing = false;
  @override
  void dispose() {
    if (playing) unawaited(widget.api.release('stop'));
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => TextButton.icon(
    icon: Icon(playing ? CupertinoIcons.stop_fill : CupertinoIcons.play_fill),
    label: Text(playing ? context.tr('停止试听') : widget.title),
    onPressed: () async {
      if (playing) {
        await widget.api.release('stop');
        return;
      }
      setState(() => playing = true);
      try {
        await widget.api.call(widget.action, widget.args);
      } catch (e) {
        if (context.mounted &&
            !(e is PlatformException && e.code == 'cancelled')) {
          ScaffoldMessenger.of(
            context,
          ).showSnackBar(SnackBar(content: Text(context.tr(businessError(e)))));
        }
      } finally {
        if (mounted) setState(() => playing = false);
      }
    },
  );
}
