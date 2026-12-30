import '../../strings.dart';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/rendering.dart' show SliverConstraints;
import 'package:flutter_chat_core/flutter_chat_core.dart';
import 'package:flutter_chat_ui/flutter_chat_ui.dart';

import '../../services/business.dart';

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
    b.streaming.addListener(_sync);
    widget.focus.addListener(_onFocus);
  }

  @override
  void didUpdateWidget(ChatTranscript oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.business != b) {
      oldWidget.business.removeListener(_sync);
      oldWidget.business.streaming.removeListener(_sync);
      _sync();
      b.addListener(_sync);
      b.streaming.addListener(_sync);
    }
    if (oldWidget.focus != widget.focus) {
      oldWidget.focus.removeListener(_onFocus);
      widget.focus.addListener(_onFocus);
    }
  }

  @override
  void dispose() {
    b.removeListener(_sync);
    b.streaming.removeListener(_sync);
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
      if (_streaming) _updateReply(b.partial);
      return;
    }
    _source = lines;
    if (_streaming &&
        !b.busy &&
        lines.length == previous.length &&
        lines.last.role == 'assistant') {
      _streaming = false;
      _updateReply(lines.last.text);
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
      messages.add(
        old is TextMessage && old.authorId == line.role && old.text == line.text
            ? old
            : TextMessage(
                id: '${_nextId++}',
                authorId: line.role,
                text: line.text,
              ),
      );
    }
    if (_streaming) {
      messages.add(
        TextMessage(id: '${_nextId++}', authorId: 'assistant', text: b.partial),
      );
    }
    _chat.setMessages(messages, animated: false);
  }

  void _updateReply(String text) {
    final last = _chat.messages.last as TextMessage;
    if (last.text != text) _chat.updateMessage(last, last.copyWith(text: text));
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
        chatMessageBuilder:
            (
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
