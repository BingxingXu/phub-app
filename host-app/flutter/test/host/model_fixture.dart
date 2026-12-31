import 'dart:async';

import 'package:flutter/widgets.dart';
import 'package:flutter/services.dart';
import 'package:phub_desktop/host/services/chat_store.dart';
import 'package:phub_desktop/host/services/role_transport.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:phub_desktop/host/services/business.dart';
import 'package:phub_desktop/host/services/host_state.dart';
import 'package:phub_desktop/host/services/role_chat.dart';

/// Widget tests use a fake clock, which cannot run the Rust worker isolate.
/// The device test exercises RoleChatTurn against the real packaged ABI.
class ModelFixture extends RoleChatTurn {
  void Function(String)? _onDelta;
  late final ChatStatus status;
  @override
  void delta(String piece) => _onDelta?.call(piece);
  @override
  Future<Map> run(
    Map<String, Object?> args,
    ChatModel model,
    void Function(String) onDelta,
    ChatStatus onStatus, {
    required Future<Map> Function() readContext,
  }) {
    _onDelta = onDelta;
    status = onStatus;
    return model(args);
  }
}

typedef FixtureHandler = Future<dynamic> Function(MethodCall call);

class FixtureStore extends ChatStore {
  FixtureStore(String owner, this.handle) : super(owner, '');
  final FixtureHandler handle;
  Map _args(ChatKey k) => {'scope': owner, 'role': k.role, 'thread': ?k.thread};
  @override
  Future<Map> read(ChatKey k, int limit) async => {
    'id': 0,
    'rows': await handle(MethodCall('history', {..._args(k), 'limit': limit})),
  };
  @override
  Future<List<Map>> list(
    Map<String, String> names, {
    bool archive = false,
  }) async =>
      ((await handle(MethodCall('conversations', {'scope': owner}))) as List)
          .cast<Map>();
  @override
  Future<void> clear(ChatKey k, {int? revision}) async {
    await handle(MethodCall('clear', _args(k)));
  }

  @override
  Future<Uint8List> media(ChatKey k, String token, String kind) async =>
      await handle(MethodCall('mediaRead', {..._args(k), kind: token}));
  @override
  Future<String> append(
    ChatKey key,
    int revision,
    String question,
    String answer,
    List<ChatStep> steps, {
    Uint8List? jpeg,
    Uint8List? wav,
    int durationMs = 0,
  }) async => 'rig:1';
}

class FixtureTransport extends RoleTransport {
  FixtureTransport(
    this.handle, {
    this.onStream,
    this.scope,
    this.checkAccess = false,
  });
  final FixtureHandler handle;
  final void Function(String, void Function(String))? onStream;
  final String? scope;
  final bool checkAccess;
  @override
  Future<Map> local(
    Map input,
    Future<Map> Function() access,
    Uint8List? jpeg,
    void Function(String) delta,
  ) async {
    if (checkAccess) await access();
    onStream?.call(input['requestId'], delta);
    return await handle(
      MethodCall('fixtureGenerate', {
        'scope': ?scope,
        'engine': 'local',
        ...input,
      }),
    );
  }

  @override
  Future<Map> complete({
    required Map input,
    required Future<Map> Function(bool) access,
    required void Function(String) delta,
    Uint8List? jpeg,
    required bool cloud,
  }) async => await handle(MethodCall('remote', input));
}

Widget withModelFixture(Widget app, FixtureHandler handler) => ProviderScope(
  overrides: [
    businessProvider.overrideWith((ref) {
      final b = Business(
        createChatTurn: ModelFixture.new,
        createStore: (owner, _) => FixtureStore(owner, handler),
        createTransport: () => FixtureTransport(handler),
      );
      b.addListener(ref.notifyListeners);
      ref.onDispose(b.dispose);
      unawaited(b.refresh());
      return b;
    }),
  ],
  child: app,
);
