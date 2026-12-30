import 'package:flutter/foundation.dart';

typedef ChatKey = ({String role, String? thread});

/// Drafts never leave this engine. A failed identity read suspends access until
/// the host confirms the same scope. Never restore tokens or pending requests.
class ChatDrafts extends ChangeNotifier {
  final _text = <ChatKey, String>{};
  String? _owner;
  bool _suspended = false;

  Iterable<ChatKey> get keys => _suspended ? const [] : _text.keys;
  String read(ChatKey key) => _suspended ? '' : _text[key] ?? '';

  void bind(String scope) {
    if (_owner != scope) _text.clear();
    _owner = scope;
    _suspended = false;
  }

  void disconnect({required bool temporary}) {
    _suspended = true;
    if (!temporary) {
      _owner = null;
      _text.clear();
    }
  }

  void write(ChatKey key, String value) {
    if (_suspended || key.role.isEmpty || read(key) == value) return;
    if (value.isEmpty) {
      _text.remove(key);
    } else {
      _text[key] = value;
    }
    notifyListeners();
  }

  // The caller publishes the associated conversation change atomically.
  void retain(Set<String> roles, {required bool threads}) {
    _text.removeWhere(
      (key, _) => (!threads && key.thread != null) || !roles.contains(key.role),
    );
  }

  void move(ChatKey source, ChatKey target) {
    final draft = _text.remove(source);
    if (draft != null) _text[target] = draft;
  }
}

/// A token changes only the pending bubble. Turn start/end are published by
/// Business together with the final transcript and busy state.
class StreamingReply extends ChangeNotifier {
  String _text = '';
  String get text => _text;

  void append(String delta) {
    _text += delta;
    notifyListeners();
  }

  void clear() => _text = '';
}
