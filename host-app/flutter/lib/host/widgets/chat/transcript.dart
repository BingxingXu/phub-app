import '../../strings.dart';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/rendering.dart' show SliverConstraints;
import 'package:flutter_chat_core/flutter_chat_core.dart';
import 'package:flutter_chat_ui/flutter_chat_ui.dart';

import '../../services/business.dart';

/// A receipt belongs to the same row as the reply. It never becomes a
/// history message, gets read aloud or changes the indices used for replay.
class ChatActivity extends StatelessWidget {
  const ChatActivity({super.key, required this.steps});
  final List<ChatStep> steps;

  @override
  Widget build(BuildContext context) {
    if (steps.isEmpty) return const SizedBox.shrink();
    return Padding(
      padding: const EdgeInsetsDirectional.only(start: 40, top: 6, end: 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          for (final (index, step) in steps.indexed)
            _StepRow(key: ValueKey((index, step.name)), step: step),
        ],
      ),
    );
  }
}

class _StepRow extends StatefulWidget {
  const _StepRow({super.key, required this.step});
  final ChatStep step;
  @override
  State<_StepRow> createState() => _StepRowState();
}

class _StepRowState extends State<_StepRow> {
  bool expanded = false;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final step = widget.step;
    final label = step.tool ? 'MCP · ${step.name}' : 'Skill · ${step.name}';
    final suffix = switch (step.phase) {
      StepPhase.running => ' …',
      StepPhase.done => ' ✓',
      StepPhase.failed => ' · ${context.tr('失败')}',
    };
    final color = step.phase == StepPhase.failed
        ? colors.error
        : step.tool
        ? colors.primary
        : colors.onSurfaceVariant;
    final text = Text(
      '$label$suffix',
      style: theme.textTheme.labelMedium?.copyWith(color: color),
    );
    // Android merges a label with the following selectable reply as hintText
    // unless the activity has a distinct accessibility node.
    if (!step.tool) {
      return Semantics(container: true, liveRegion: true, child: text);
    }
    final canExpand = step.result != null;
    return Semantics(
      container: true,
      liveRegion: true,
      expanded: canExpand ? expanded : null,
      child: Padding(
        padding: const EdgeInsets.only(top: 4),
        child: Material(
          color: colors.primaryContainer.withValues(alpha: .45),
          borderRadius: BorderRadius.circular(12),
          child: InkWell(
            borderRadius: BorderRadius.circular(12),
            onTap: canExpand
                ? () => setState(() => expanded = !expanded)
                : null,
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Flexible(child: text),
                      if (canExpand) ...[
                        const SizedBox(width: 10),
                        Icon(
                          expanded
                              ? CupertinoIcons.chevron_up
                              : CupertinoIcons.chevron_down,
                          size: 14,
                          color: color,
                        ),
                      ],
                    ],
                  ),
                  if (canExpand && expanded)
                    Padding(
                      padding: const EdgeInsets.only(top: 6),
                      child: Text(
                        step.result!,
                        style: theme.textTheme.bodySmall,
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

/// One controller per account and role. Business owns persistence and generation.
class ChatTranscript extends StatefulWidget {
  const ChatTranscript({
    required super.key,
    required this.business,
    required this.role,
    required this.focus,
    required this.empty,
    required this.bubble,
  });

  final Business business;
  final ChatRole? role;
  final FocusNode focus;
  final Widget empty;
  final Widget Function(bool user, String text, ChatLine? line) bubble;

  @override
  State<ChatTranscript> createState() => _ChatTranscriptState();
}

class _ChatTranscriptState extends State<ChatTranscript> {
  Business get b => widget.business;
  final _scroll = ScrollController();
  // Preserve the reverse list's history offsets. Measure during layout so the
  // first frame and every IME/stream resize already paint at the right origin.
  final _gap = ValueNotifier<double>(0);
  Widget _measure(BuildContext context, SliverConstraints constraints) {
    final height = constraints.viewportMainAxisExtent;
    _gap.value = (height - constraints.precedingScrollExtent - 12).clamp(
      0.0,
      height,
    );
    return const SliverToBoxAdapter();
  }

  late final InMemoryChatController _chat;
  late final (String, ChatKey) _owner;
  List<ChatLine>? _source;
  bool _streaming = false;
  int _nextId = 0;

  @override
  void initState() {
    super.initState();
    _owner = (b.scope, b.selected);
    _chat = InMemoryChatController();
    _sync();
    b.addListener(_sync);
    widget.focus.addListener(_onFocus);
  }

  @override
  void didUpdateWidget(ChatTranscript oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.business != b) {
      oldWidget.business.removeListener(_sync);
      _sync();
      b.addListener(_sync);
    }
    if (oldWidget.focus != widget.focus) {
      oldWidget.focus.removeListener(_onFocus);
      widget.focus.addListener(_onFocus);
    }
  }

  @override
  void dispose() {
    b.removeListener(_sync);
    widget.focus.removeListener(_onFocus);
    _chat.dispose();
    _gap.dispose();
    _scroll.dispose();
    super.dispose();
  }

  void _onFocus() {
    if (widget.focus.hasFocus && _scroll.hasClients) _scroll.jumpTo(0);
  }

  void _sync() {
    if (_owner != (b.scope, b.selected)) return;
    final lines = b.messages;
    final previous = _chat.messages;
    // Token deltas only touch the single pending reply, preserving selection
    // and the reader's position in older messages.
    if (identical(lines, _source) && _streaming == b.busy) {
      return;
    }
    _source = lines;
    if (_streaming &&
        !b.busy &&
        lines.length == previous.length &&
        lines.last.role == 'assistant') {
      _streaming = false;
      final pending = previous.last;
      _chat.updateMessage(pending, _message(pending.id, lines.last));
      return;
    }

    // Native history returns a growing suffix, without message IDs. Match
    // backwards on page loads so duplicate messages retain distinct IDs.
    final offset = !b.busy && !_streaming ? lines.length - previous.length : 0;
    if (b.busy && !_streaming && _scroll.hasClients) _scroll.jumpTo(0);
    _streaming = b.busy;
    final messages = <Message>[];
    for (var i = 0; i < lines.length; i++) {
      final line = lines[i];
      final index = i - offset;
      final old = index >= 0 && index < previous.length
          ? previous[index]
          : null;
      final same =
          old != null &&
          old.authorId == line.role &&
          (old is TextMessage && old.text == line.text && line.steps.isEmpty ||
              old is CustomMessage && identical(old.metadata?['line'], line));
      messages.add(same ? old : _message('${_nextId++}', line));
    }
    if (_streaming) {
      final id = '${_nextId++}';
      messages.add(
        TextStreamMessage(id: id, authorId: 'assistant', streamId: id),
      );
    }
    _chat.setMessages(messages, animated: false);
  }

  Message _message(String id, ChatLine line) {
    if (line.steps.isNotEmpty) {
      return CustomMessage(
        id: id,
        authorId: line.role,
        metadata: {'line': line},
      );
    }
    return TextMessage(id: id, authorId: line.role, text: line.text);
  }

  @override
  Widget build(BuildContext context) {
    // Attaching an empty reversed list before the first history page arrives
    // would clamp the restored PageStorage offset to zero.
    if (b.loadingHistory && b.messages.isEmpty) {
      return const Center(child: CircularProgressIndicator.adaptive());
    }
    return Chat(
      currentUserId: 'user',
      resolveUser: (id) async =>
          User(id: id, name: id == 'user' ? b.name : widget.role?.name),
      chatController: _chat,
      backgroundColor: Colors.transparent,
      builders: Builders(
        // PHub's composer lives outside the timeline so the host can retain IME
        // state, drafts, model availability notices and the stop action.
        composerBuilder: (_) => const SizedBox.shrink(),
        emptyChatListBuilder: (_) => widget.empty,
        textStreamMessageBuilder:
            (_, message, index, {required isSentByMe, groupStatus}) {
              // Only the pending bubble subscribes to text deltas. Skill and
              // tool activity has an independent update stream.
              return Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  ValueListenableBuilder<List<ChatStep>>(
                    valueListenable: b.chatStatus,
                    builder: (_, steps, _) => ChatActivity(steps: steps),
                  ),
                  ListenableBuilder(
                    listenable: b.streaming,
                    builder: (_, _) => widget.bubble(false, b.partial, null),
                  ),
                ],
              );
            },
        customMessageBuilder:
            (_, message, index, {required isSentByMe, groupStatus}) {
              final line = message.metadata?['line'];
              if (line is! ChatLine ||
                  _chat.messages.elementAtOrNull(index)?.id != message.id) {
                return const SizedBox.shrink();
              }
              return Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  ChatActivity(steps: line.steps),
                  widget.bubble(false, line.text, line),
                ],
              );
            },
        textMessageBuilder:
            (_, message, index, {required isSentByMe, groupStatus}) {
              // Flyer may still be animating a removed row. Only bind actions
              // to a current row with the matching ID, author and text.
              final row =
                  _chat.messages.elementAtOrNull(index)?.id == message.id
                  ? b.messages.elementAtOrNull(index)
                  : null;
              return widget.bubble(
                isSentByMe,
                message.text,
                row?.role == message.authorId && row?.text == message.text
                    ? row
                    : null,
              );
            },
        chatMessageBuilder: (
          _,
          _,
          _,
          _,
          child, {
          required isSentByMe,
          isRemoved,
          groupStatus,
        }) => isRemoved == true ? const SizedBox.shrink() : child,
        chatAnimatedListBuilder: (_, itemBuilder) => Flow(
          delegate: _TopAlign(_gap, b.messages.isNotEmpty && !b.hasMore),
          children: [
            ChatAnimatedListReversed(
              itemBuilder: itemBuilder,
              scrollController: _scroll,
              handleSafeArea: false,
              shouldScrollToEndWhenSendingMessage: false,
              topPadding: 12,
              bottomPadding: 8,
              // On resume, the existing history stays visible while it refreshes.
              // Only a real older-page request can replace the top-alignment
              // measurement with a loading indicator.
              topSliver: b.messages.isNotEmpty && b.hasMore
                  ? SliverToBoxAdapter(
                      child: Center(
                        child: b.loadingHistory
                            ? const Padding(
                                padding: EdgeInsets.all(16),
                                child: CircularProgressIndicator.adaptive(),
                              )
                            : TextButton(
                                onPressed: b.busy ? null : b.moreHistory,
                                child: Text(context.tr('加载更早的消息')),
                              ),
                      ),
                    )
                  : b.messages.isEmpty
                  ? null
                  : SliverLayoutBuilder(builder: _measure),
            ),
          ],
        ),
        scrollToBottomBuilder: (_, animation, onPressed) => ScrollToBottom(
          animation: animation,
          onPressed: onPressed,
          handleSafeArea: false,
          bottom: 8,
          right: 4,
          backgroundColor: Theme.of(context).colorScheme.surface,
          foregroundColor: Theme.of(context).colorScheme.primary,
          icon: Icon(
            CupertinoIcons.arrow_down,
            semanticLabel: context.tr('回到最新消息'),
          ),
        ),
      ),
    );
  }
}

// Flow applies the same offset for painting and hit testing. Only the paint
// layer listens to the measurement, avoiding a second list build or layout.
class _TopAlign extends FlowDelegate {
  _TopAlign(this.gap, this.enabled) : super(repaint: gap);

  final ValueNotifier<double> gap;
  final bool enabled;

  @override
  void paintChildren(FlowPaintingContext context) {
    context.paintChild(
      0,
      transform: Matrix4.translationValues(0, enabled ? -gap.value : 0, 0),
    );
  }

  @override
  bool shouldRepaint(_TopAlign oldDelegate) =>
      oldDelegate.enabled != enabled || oldDelegate.gap != gap;
}
