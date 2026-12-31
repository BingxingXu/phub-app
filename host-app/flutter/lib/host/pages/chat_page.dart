import '../strings.dart';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/foundation.dart' show defaultTargetPlatform;
import 'package:flutter/services.dart';

import '../services/business.dart';
import 'android_roles.dart';
import '../widgets/chat/transcript.dart';
import '../widgets/chat/voice_input.dart';
import '../widgets/avatar_view.dart';
import '../widgets/chat_avatar_scene.dart';

class ChatPage extends StatefulWidget {
  const ChatPage({
    super.key,
    required this.business,
    required this.onSettings,
    this.onBack,
  });

  final Business business;
  final VoidCallback onSettings;
  final VoidCallback? onBack;

  @override
  State<ChatPage> createState() => _ChatPageState();
}

class _ChatPageState extends State<ChatPage> {
  final _input = TextEditingController();
  final _focus = FocusNode();
  final _avatar = GlobalKey<ChatAvatarSceneState>();
  bool _avatarVisible = false;
  bool _voiceMode = false;
  bool _hasAvatar(ChatRole? role) =>
      role != null &&
      role.avatarRevision.isNotEmpty &&
      (b.supports('nativeChatAvatar') || avatarAvailable);
  Business get b => widget.business;
  String? _scope;
  ChatKey? _thread;

  @override
  void initState() {
    super.initState();
    _sync();
    b.addListener(_sync);
    b.drafts.addListener(_sync);
  }

  @override
  void didUpdateWidget(ChatPage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.business != b) {
      oldWidget.business.removeListener(_sync);
      oldWidget.business.drafts.removeListener(_sync);
      _sync();
      b.addListener(_sync);
      b.drafts.addListener(_sync);
    }
  }

  void _sync() {
    // Never replace the composing region on a normal IME keystroke.
    final changed = b.scope != _scope || b.selected != _thread;
    if (changed || b.draft != _input.text) {
      _input.value = TextEditingValue(
        text: b.draft,
        selection: TextSelection.collapsed(offset: b.draft.length),
      );
    }
    _scope = b.scope;
    _thread = b.selected;
  }

  @override
  void dispose() {
    b.removeListener(_sync);
    b.drafts.removeListener(_sync);
    _focus.dispose();
    _input.dispose();
    super.dispose();
  }

  void _editText() {
    setState(() => _voiceMode = false);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) _focus.requestFocus();
    });
  }

  void _suggest(String text) {
    if (_voiceMode) _editText();
    b.draft = text;
    _input.value = TextEditingValue(
      text: text,
      selection: TextSelection.collapsed(offset: text.length),
    );
    _focus.requestFocus();
  }

  void _send() {
    final text = _input.text.trim();
    if ((text.isEmpty && b.attachment == null) ||
        b.busy ||
        b.loadingHistory ||
        b.roleId.isEmpty) {
      return;
    }
    if (!_ready) {
      widget.onSettings();
      return;
    }
    b.send(text);
  }

  bool get _ready => b.engine == 'custom'
      ? b.customReady
      : b.engine == 'local'
      ? b.localReady
      : b.cloudReady;

  Future<void> _editRole(ChatRole role) async {
    _focus.unfocus();
    final scope = b.scope;
    try {
      await b.rolePage('role.edit', role: role);
    } on PlatformException catch (e) {
      if (mounted && scope == b.scope) {
        ScaffoldMessenger.of(
          context,
        ).showSnackBar(SnackBar(content: Text(context.tr(businessError(e)))));
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final role = b.roles.where((r) => r.id == b.roleId).firstOrNull;
    return LayoutBuilder(
      builder: (context, size) {
        final cramped = size.maxHeight < 350;
        final narrow = size.maxWidth < 365;
        return Align(
          alignment: Alignment.topCenter,
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 840),
            child: Padding(
              padding: EdgeInsets.symmetric(
                horizontal: size.maxWidth < 500 ? 12 : 24,
              ),
              child: Column(
                children: [
                  if (size.maxHeight >= 210) _header(role, cramped, narrow),
                  Expanded(
                    child: Stack(
                      fit: StackFit.expand,
                      children: [
                        ChatTranscript(
                          key: PageStorageKey((b.scope, b.selected)),
                          business: b,
                          role: role,
                          focus: _focus,
                          empty: _Welcome(role: role, onSuggest: _suggest),
                          bubble: (user, text, line) => _Bubble(
                            role: role,
                            user: user,
                            text: text,
                            line: line,
                            business: b,
                          ),
                        ),
                        if (role != null && _hasAvatar(role))
                          ChatAvatarScene(
                            key: _avatar,
                            onVisibility: (visible) {
                              if (mounted && _avatarVisible != visible) {
                                setState(() => _avatarVisible = visible);
                              }
                            },
                            business: b,
                            role: role,
                            scope: b.scope,
                          ),
                      ],
                    ),
                  ),
                  if (!b.busy &&
                      b.error != null &&
                      b.chatStatus.value.lastOrNull?.phase == StepPhase.failed)
                    ChatActivity(steps: b.chatStatus.value),
                  if (b.error != null || (!_ready && role != null))
                    ConstrainedBox(
                      constraints: BoxConstraints(
                        maxHeight: size.maxHeight * .25,
                      ),
                      child: SingleChildScrollView(child: _notice()),
                    ),
                  if (b.attachment != null)
                    Row(
                      children: [
                        ClipRRect(
                          borderRadius: BorderRadius.circular(10),
                          child: Image.memory(
                            b.attachment!,
                            width: cramped ? 30 : 56,
                            height: cramped ? 30 : 56,
                            fit: BoxFit.cover,
                          ),
                        ),
                        const SizedBox(width: 8),
                        Expanded(
                          child: Text(
                            context.tr(
                              b.engine == 'local'
                                  ? '仅供本地模型识别'
                                  : b.engine == 'custom'
                                  ? '发送至自定义 API'
                                  : '发送至云端模型',
                            ),
                            style: TextStyle(
                              color: Theme.of(context)
                                  .colorScheme
                                  .onSurfaceVariant,
                            ),
                          ),
                        ),
                        IconButton(
                          onPressed: b.removeAttachment,
                          tooltip: context.tr('移除图片'),
                          icon: Icon(CupertinoIcons.xmark),
                        ),
                      ],
                    ),
                  _composer(cramped),
                ],
              ),
            ),
          ),
        );
      },
    );
  }

  Widget _header(ChatRole? role, bool compact, bool narrow) {
    final editable = role != null && role.editable && b.supports('role.edit');
    return Padding(
      padding: EdgeInsets.symmetric(vertical: compact ? 0 : 8),
      child: Row(
        children: [
          if (widget.onBack != null)
            IconButton(
              tooltip: context.tr('返回会话列表'),
              onPressed: () {
                _focus.unfocus();
                widget.onBack!();
              },
              icon: Icon(
                CupertinoIcons.chevron_back,
                color: Theme.of(context).colorScheme.onSurface,
                size: 20,
              ),
            ),
          Expanded(
            child: TextButton(
              style: TextButton.styleFrom(
                alignment: Alignment.centerLeft,
                padding: const EdgeInsets.symmetric(vertical: 5, horizontal: 2),
                minimumSize: const Size(48, 48),
                foregroundColor: Theme.of(context).colorScheme.onSurface,
              ),
              onPressed: editable && !b.busy ? () => _editRole(role) : null,
              child: Tooltip(
                message: editable ? context.tr('编辑角色') : '',
                child: Row(
                  children: [
                    if (!compact && !narrow) ...[
                      ChatAvatar(role, 40),
                      const SizedBox(width: 10),
                    ],
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Row(
                            children: [
                              Flexible(
                                child: Text(
                                  role?.name ?? context.tr('聊天'),
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: TextStyle(
                                    color: Theme.of(context)
                                        .colorScheme
                                        .onSurface,
                                    fontSize: 18,
                                    fontWeight: FontWeight.bold,
                                  ),
                                ),
                              ),
                              if (editable) ...[
                                const SizedBox(width: 6),
                                const Icon(CupertinoIcons.pencil, size: 16),
                              ],
                            ],
                          ),
                          if (!compact)
                            Text(
                              b.busy
                                  ? context.tr('正在回复…')
                                  : [
                                      if (b.thread != null) context.tr('独立会话'),
                                      b.engine == 'custom'
                                          ? context.tr('自定义 API')
                                          : b.engine == 'local'
                                          ? context.tr('本地')
                                          : context.tr('云端'),
                                      if (b.model.isNotEmpty) b.model,
                                    ].join(' · '),
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(
                                color: Theme.of(context)
                                    .colorScheme
                                    .onSurfaceVariant,
                                fontSize: 12,
                                fontWeight: FontWeight.normal,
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
          if (_hasAvatar(role))
            Semantics(
              toggled: _avatarVisible,
              child: IconButton(
                tooltip: _avatarVisible
                    ? context.tr('隐藏 Live2D')
                    : context.tr('显示 Live2D'),
                color: _avatarVisible
                    ? Theme.of(context).colorScheme.primary
                    : Theme.of(context).colorScheme.onSurfaceVariant,
                icon: Icon(
                  _avatarVisible
                      ? CupertinoIcons.smiley_fill
                      : CupertinoIcons.smiley,
                ),
                onPressed: () => _avatar.currentState?.command('toggle'),
                onLongPress: () => _avatar.currentState?.command('reset'),
              ),
            ),
          if (b.supports('voice'))
            ListenableBuilder(
              listenable: b,
              builder: (_, _) => IconButton(
                tooltip: b.voice ? context.tr('关闭朗读') : context.tr('开启朗读'),
                onPressed: () => b.setVoice(!b.voice),
                color: b.voice
                    ? Theme.of(context).colorScheme.primary
                    : Theme.of(context).colorScheme.onSurfaceVariant,
                icon: Icon(
                  b.voice
                      ? CupertinoIcons.speaker_2_fill
                      : CupertinoIcons.speaker_slash,
                ),
              ),
            ),
        ],
      ),
    );
  }

  Widget _notice() => Semantics(
    liveRegion: true,
    child: Row(
      children: [
        Expanded(
          child: Text(
            b.error != null
                ? context.tr(b.error!)
                : (b.engine == 'local'
                      ? context.tr('请先安装本地模型，或切换到云端。')
                      : context.tr('云端模型暂不可用，请检查登录或切换到本地。')),
            style: TextStyle(color: Color(0xff903746), fontSize: 14),
          ),
        ),
        TextButton(onPressed: widget.onSettings, child: Text(context.tr('设置'))),
      ],
    ),
  );

  Widget _composer(bool compact) => Container(
    margin: EdgeInsets.only(top: compact ? 2 : 8, bottom: compact ? 2 : 14),
    padding: const EdgeInsets.fromLTRB(16, 4, 4, 4),
    decoration: BoxDecoration(
      color: MediaQuery.highContrastOf(context)
          ? Colors.white
          : Theme.of(context).colorScheme.surface,
      borderRadius: BorderRadius.circular(28),
      border: Border.all(color: Colors.white),
      boxShadow: const [
        BoxShadow(
          color: Color(0x14374a88),
          blurRadius: 20,
          offset: Offset(0, 5),
        ),
      ],
    ),
    child: Row(
      crossAxisAlignment: CrossAxisAlignment.end,
      children: [
        if (b.supports('recordChatVoice'))
          IconButton(
            tooltip: context.tr(_voiceMode ? '键盘输入' : '语音输入'),
            icon: Icon(
              _voiceMode ? CupertinoIcons.keyboard : CupertinoIcons.waveform,
            ),
            color: Theme.of(context).colorScheme.primary,
            onPressed: b.transcribing && !b.busy
                ? null
                : () {
                    if (_voiceMode) {
                      _editText();
                      return;
                    }
                    _focus.unfocus();
                    setState(() => _voiceMode = true);
                  },
          ),
        if (b.supports('pickChatImage'))
          IconButton(
            tooltip: context.tr('添加图片'),
            icon: const Icon(CupertinoIcons.photo),
            onPressed:
                b.busy || b.transcribing || b.pickingImage || b.roleId.isEmpty
                ? null
                : () {
                    if (_voiceMode) setState(() => _voiceMode = false);
                    b.pickImage();
                  },
          ),
        Expanded(
          child: _voiceMode && b.supports('recordChatVoice')
              ? VoiceInput(
                  key: ValueKey((b.scope, b.selected, b.engine)),
                  business: b,
                  onEdit: _editText,
                  onUnavailable: widget.onSettings,
                )
              : TextField(
                  key: const ValueKey('chat-input'),
                  controller: _input,
                  focusNode: _focus,
                  onChanged: (text) => b.draft = text,
                  onSubmitted: (_) => _send(),
                  onEditingComplete: () {},
                  textInputAction: TextInputAction.send,
                  keyboardType: TextInputType.multiline,
                  minLines: 1,
                  maxLines: compact ? 1 : 4,
                  style: TextStyle(
                    color: Theme.of(context).colorScheme.onSurface,
                    fontSize: 16,
                  ),
                  decoration: InputDecoration(
                    filled: false,
                    focusedBorder: InputBorder.none,
                    border: InputBorder.none,
                    hintText: b.attachment == null
                        ? context.tr('输入消息')
                        : context.tr('想了解图片中的什么？'),
                    hintStyle: TextStyle(
                      color: Theme.of(context).colorScheme.onSurfaceVariant,
                    ),
                    contentPadding: const EdgeInsets.symmetric(vertical: 12),
                  ),
                ),
        ),
        if (b.busy)
          IconButton.filled(
            key: const ValueKey('chat-stop'),
            tooltip: context.tr('停止生成'),
            style: IconButton.styleFrom(
              backgroundColor: Theme.of(context).colorScheme.onSurface,
            ),
            onPressed: b.cancel,
            icon: Icon(CupertinoIcons.stop_fill),
          )
        else if (!_voiceMode)
          ValueListenableBuilder<TextEditingValue>(
            valueListenable: _input,
            builder: (context, value, _) => IconButton.filled(
              key: const ValueKey('chat-send'),
              tooltip: context.tr('发送'),
              style: IconButton.styleFrom(
                backgroundColor: Theme.of(context).colorScheme.primary,
                foregroundColor: Theme.of(context).colorScheme.onPrimary,
              ),
              onPressed:
                  (value.text.trim().isEmpty && b.attachment == null) ||
                      b.pickingImage ||
                      b.loadingHistory ||
                      b.roleId.isEmpty
                  ? null
                  : _send,
              icon: Icon(CupertinoIcons.arrow_up),
            ),
          ),
      ],
    ),
  );
}

class _Welcome extends StatelessWidget {
  const _Welcome({required this.role, required this.onSuggest});
  final ChatRole? role;
  final ValueChanged<String> onSuggest;

  @override
  Widget build(BuildContext context) {
    final current = role;
    if (current == null) {
      return Center(
        child: Text(
          context.tr('请选择聊天角色'),
          style: TextStyle(
            color: Theme.of(context).colorScheme.onSurfaceVariant,
          ),
        ),
      );
    }
    return Center(
      child: SingleChildScrollView(
        key: const PageStorageKey('chat-suggestions'),
        primary: false,
        padding: const EdgeInsets.symmetric(vertical: 16),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            ChatAvatar(current, 94),
            const SizedBox(height: 18),
            Text(
              context.tr('你好，我是{0}', [current.name]),
              textAlign: TextAlign.center,
              style: TextStyle(
                color: Theme.of(context).colorScheme.onSurface,
                fontSize: 26,
                fontWeight: FontWeight.w700,
              ),
            ),
            if (current.description.isNotEmpty) ...[
              const SizedBox(height: 8),
              ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 390),
                child: Text(
                  current.description,
                  textAlign: TextAlign.center,
                  maxLines: 3,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    fontSize: 15,
                    color: Theme.of(context).colorScheme.onSurfaceVariant,
                    height: 1.55,
                  ),
                ),
              ),
            ],
            const SizedBox(height: 26),
            Wrap(
              alignment: WrapAlignment.center,
              spacing: 10,
              runSpacing: 10,
              children: [
                for (final (icon, title, prompt) in [
                  (
                    CupertinoIcons.chat_bubble_2,
                    context.tr('聊聊今天'),
                    context.tr('今天有点累，陪我聊会儿吧。'),
                  ),
                  (
                    CupertinoIcons.gamecontroller,
                    context.tr('来局游戏'),
                    context.tr('我们玩个猜词游戏吧，你来出题。'),
                  ),
                  (
                    CupertinoIcons.film,
                    context.tr('选部电影'),
                    context.tr('推荐一部适合今晚看的轻松电影，别剧透。'),
                  ),
                ])
                  OutlinedButton.icon(
                    onPressed: () => onSuggest(prompt),
                    style: OutlinedButton.styleFrom(
                      foregroundColor: Theme.of(context).colorScheme.onSurface,
                      backgroundColor: Theme.of(context).colorScheme.surface,
                      minimumSize: const Size(48, 48),
                      side: const BorderSide(color: Colors.white),
                      padding: const EdgeInsets.symmetric(
                        horizontal: 16,
                        vertical: 8,
                      ),
                    ),
                    icon: Icon(
                      icon,
                      size: 19,
                      color: Theme.of(context).colorScheme.primary,
                    ),
                    label: Text(title),
                  ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

class _Bubble extends StatelessWidget {
  const _Bubble({
    required this.role,
    required this.user,
    required this.text,
    required this.line,
    required this.business,
  });
  final ChatLine? line;
  final Business business;
  final ChatRole? role;
  final bool user;
  final String text;

  Widget _messageSemantics(SelectableText child) {
    if (defaultTargetPlatform != TargetPlatform.macOS) return child;
    // Flutter's macOS AX bridge can call startEditing on a read-only
    // field when a streaming reply replaces its placeholder.
    return Semantics(
      container: true,
      excludeSemantics: true,
      label: text,
      onCopy: () => Clipboard.setData(ClipboardData(text: text)),
      child: child,
    );
  }

  @override
  Widget build(BuildContext context) => Align(
    alignment: user ? Alignment.centerRight : Alignment.centerLeft,
    child: FractionallySizedBox(
      widthFactor: .87,
      child: Padding(
        padding: const EdgeInsets.symmetric(vertical: 6),
        child: Row(
          mainAxisAlignment: user
              ? MainAxisAlignment.end
              : MainAxisAlignment.start,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            if (!user) ...[ChatAvatar(role, 32), const SizedBox(width: 8)],
            Flexible(
              child: Container(
                padding: const EdgeInsets.symmetric(
                  vertical: 12,
                  horizontal: 16,
                ),
                decoration: BoxDecoration(
                  color: user
                      ? Theme.of(context).colorScheme.primary
                      : Theme.of(context).colorScheme.surface,
                  borderRadius: BorderRadius.circular(21).copyWith(
                    topLeft: Radius.circular(user ? 21 : 6),
                    topRight: Radius.circular(user ? 6 : 21),
                  ),
                ),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    if (user &&
                        line != null &&
                        (line!.image != null || line!.preview != null))
                      _ChatPhoto(
                        key: ObjectKey(line),
                        line: line!,
                        business: business,
                      ),
                    if (user && line?.recording != null)
                      TextButton.icon(
                        style: TextButton.styleFrom(
                          foregroundColor: Theme.of(context)
                              .colorScheme
                              .onPrimary,
                          disabledForegroundColor: Theme.of(context)
                              .colorScheme
                              .onPrimary,
                          minimumSize: const Size(88, 36),
                          padding: EdgeInsets.zero,
                        ),
                        onPressed: business.canReplay(line!)
                            ? () => business.replayVoice(line!)
                            : null,
                        icon: Icon(
                          identical(business.replaying, line)
                              ? CupertinoIcons.stop_circle
                              : CupertinoIcons.waveform,
                        ),
                        label: Text('${(line!.durationMs / 1000).ceil()}″'),
                      )
                    else if (!user || text.isNotEmpty)
                      text.isEmpty
                          ? Semantics(
                              liveRegion: true,
                              child: Text(
                                context.tr('正在思考…'),
                                style: TextStyle(
                                  color: Theme.of(context)
                                      .colorScheme
                                      .onSurfaceVariant,
                                ),
                              ),
                            )
                          : _messageSemantics(
                              SelectableText(
                                text,
                                contextMenuBuilder: (_, editable) =>
                                    AdaptiveTextSelectionToolbar.buttonItems(
                                      anchors: editable.contextMenuAnchors,
                                      buttonItems: [
                                        ...editable.contextMenuButtonItems
                                            .where(
                                              (item) =>
                                                  item.type !=
                                                  ContextMenuButtonType.share,
                                            ),
                                        ContextMenuButtonItem(
                                          label: context.tr('复制整条'),
                                          onPressed: () {
                                            editable.hideToolbar();
                                            Clipboard.setData(
                                              ClipboardData(text: text),
                                            );
                                          },
                                        ),
                                      ],
                                    ),
                                style: TextStyle(
                                  fontSize: 16,
                                  height: 1.45,
                                  color: user
                                      ? Theme.of(context).colorScheme.onPrimary
                                      : Theme.of(context).colorScheme.onSurface,
                                ),
                              ),
                            ),
                  ],
                ),
              ),
            ),
            if (!user && line != null && business.canReplay(line!))
              IconButton(
                tooltip: identical(business.replaying, line)
                    ? context.tr('停止朗读')
                    : context.tr('朗读这条回复'),
                iconSize: 20,
                color: identical(business.replaying, line)
                    ? Theme.of(context).colorScheme.primary
                    : Theme.of(context).colorScheme.onSurfaceVariant,
                icon: Icon(
                  identical(business.replaying, line)
                      ? CupertinoIcons.stop_circle_fill
                      : CupertinoIcons.speaker_2,
                ),
                onPressed: () => business.replayVoice(line!),
              ),
          ],
        ),
      ),
    ),
  );
}

class _ChatPhoto extends StatefulWidget {
  const _ChatPhoto({
    required super.key,
    required this.line,
    required this.business,
  });
  final ChatLine line;
  final Business business;
  @override
  State<_ChatPhoto> createState() => _ChatPhotoState();
}

class _ChatPhotoState extends State<_ChatPhoto> {
  late final data = widget.line.preview == null
      ? widget.business.loadImage(widget.line)
      : Future.value(widget.line.preview);
  @override
  Widget build(BuildContext context) => FutureBuilder(
    future: data,
    builder: (context, snapshot) {
      final bytes = snapshot.data;
      if (bytes == null) {
        return Icon(
          snapshot.hasError
              ? CupertinoIcons.exclamationmark_triangle
              : CupertinoIcons.photo,
          color: Colors.white,
        );
      }
      return Padding(
        padding: const EdgeInsets.only(bottom: 8),
        child: ClipRRect(
          borderRadius: BorderRadius.circular(10),
          child: Image.memory(
            bytes,
            width: 190,
            height: 160,
            fit: BoxFit.contain,
            semanticLabel: context.tr('聊天图片'),
            errorBuilder: (_, _, _) => Icon(
              CupertinoIcons.exclamationmark_triangle,
              color: Colors.white,
            ),
          ),
        ),
      );
    },
  );
}

class ChatAvatar extends StatelessWidget {
  const ChatAvatar(this.role, this.diameter, {super.key});
  final ChatRole? role;
  final double diameter;

  @override
  Widget build(BuildContext context) {
    final name = role?.name.trim() ?? '';
    final fallback = ExcludeSemantics(
      child: Container(
        width: diameter,
        height: diameter,
        decoration: BoxDecoration(
          shape: BoxShape.circle,
          gradient: const LinearGradient(
            begin: Alignment.topLeft,
            end: Alignment.bottomRight,
            colors: [Color(0xffcaedff), Color(0xffa9b8ff), Color(0xffdfc3ff)],
          ),
          border: Border.all(color: Colors.white, width: diameter > 50 ? 3 : 1),
          boxShadow: diameter > 50
              ? const [
                  BoxShadow(
                    color: Color(0x266359c4),
                    blurRadius: 24,
                    offset: Offset(0, 9),
                  ),
                ]
              : null,
        ),
        child: role?.id == 'phub.builtin.xiaopi' || name == '小皮'
            ? const CustomPaint(painter: _Penguin())
            : Center(
                child: name.isEmpty
                    ? Icon(
                        CupertinoIcons.person,
                        color: Theme.of(context).colorScheme.onSurface,
                      )
                    : FittedBox(
                        child: Text(
                          name.characters.first.toUpperCase(),
                          style: TextStyle(
                            color: Theme.of(context).colorScheme.onSurface,
                            fontWeight: FontWeight.w700,
                            fontSize: diameter * .45,
                          ),
                        ),
                      ),
              ),
      ),
    );
    if (role == null) return fallback;
    return AndroidRolePortrait(
      roleId: role!.id,
      size: diameter,
      fallback: fallback,
    );
  }
}

// A small vector portrait for the built-in companion, also legible at 32 px.
class _Penguin extends CustomPainter {
  const _Penguin();
  @override
  void paint(Canvas canvas, Size size) {
    canvas.scale(size.width / 100, size.height / 100);
    canvas.clipPath(Path()..addOval(const Rect.fromLTWH(0, 0, 100, 100)));
    final brush = Paint();
    void oval(double x, double y, double w, double h, Color c) {
      canvas.drawOval(
        Rect.fromCenter(center: Offset(x, y), width: w, height: h),
        brush..color = c,
      );
    }

    const dark = Color(0xff262b52);
    oval(50, 65, 78, 92, dark);
    oval(35, 49, 36, 40, Colors.white);
    oval(65, 49, 36, 40, Colors.white);
    oval(50, 72, 68, 62, Colors.white);
    for (final x in [35.0, 65.0]) {
      oval(x, 51, 7.5, 10, dark);
      oval(x + 1, 49, 2.7, 3, Colors.white);
      oval(x < 50 ? 27 : 73, 61, 11, 6, const Color(0xffffb6b6));
    }
    oval(50, 60, 16, 10, const Color(0xffffad43));
    oval(50, 58, 16, 6, const Color(0xffffcf5a));
    canvas.drawPath(
      Path()
        ..moveTo(47, 23)
        ..quadraticBezierTo(39, 13, 29, 15)
        ..quadraticBezierTo(37, 7, 49, 17)
        ..quadraticBezierTo(54, 8, 65, 12)
        ..quadraticBezierTo(56, 15, 54, 23)
        ..close(),
      brush..color = dark,
    );
  }

  @override
  bool shouldRepaint(_Penguin oldDelegate) => false;
}
