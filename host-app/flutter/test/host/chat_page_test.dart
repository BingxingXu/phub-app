import 'dart:async';

import 'package:phub_desktop/host/services/chat_recorder.dart';

import 'dart:convert';

import 'package:phub_desktop/host/services/speech_api.dart';

import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_chat_core/flutter_chat_core.dart';
import 'package:flutter_chat_ui/flutter_chat_ui.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:phub_desktop/host/services/host_state.dart';
import 'package:phub_desktop/host/services/business.dart';
import 'package:phub_desktop/host/pages/chat_page.dart';

import 'model_fixture.dart';

class _Recorder implements ChatRecorder {
  _Recorder(this.calls);
  final List<MethodCall> calls;
  @override
  int get peak => 500;
  @override
  Future<bool> start() async => true;
  @override
  Future<void> cancel() async {
    calls.add(const MethodCall('cancelRecording'));
  }

  @override
  Future<({String token, Uint8List wav})> finish() async {
    calls.add(const MethodCall('finishRecording'));
    return (token: 'clip', wav: Uint8List(44 + 32000 * 6));
  }
}

class _VoiceBusiness extends Business {
  _VoiceBusiness({
    required super.channel,
    required super.recorder,
    required super.createChatTurn,
    required super.createTransport,
    required super.createStore,
  });
  @override
  Future<String> recognizeRecording(
    Uint8List wav,
    SpeechApi api,
    SpeechConfig? config,
    String language,
  ) async => '语音测试';
}

void main() {
  late FixtureHandler handle;
  final messenger =
      TestWidgetsFlutterBinding.ensureInitialized().defaultBinaryMessenger;
  const channel = MethodChannel('phub/chat-test/v1');
  const input = ValueKey('chat-input');
  late ModelFixture agent;
  late _VoiceBusiness business;
  late String scope;
  late bool voice, local;
  late Completer<Map<String, dynamic>> reply;
  late List<MethodCall> requests;
  late List<Map<String, String>> history;
  Completer<void>? delayHistory;
  int settings = 0;
  final playbacks = <Completer<bool>>[];
  bool replaySupported = false;
  var engine = 'local';
  bool images = false;
  final photo = base64Decode(
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=',
  );

  setUp(() async {
    scope = 'guest';
    voice = false;
    local = true;
    history = [];
    delayHistory = null;
    settings = 0;
    playbacks.clear();
    replaySupported = false;
    engine = 'local';
    images = false;
    requests = [];
    handle = (call) async {
      requests.add(call);
      if (call.method == 'history') await delayHistory?.future;
      return switch (call.method) {
        'state' => {
          'scope': scope,
          'name': '访客',
          'engine': engine,
          'signedIn': engine == 'cloud',
          'cloudReady': true,
          'customReady': true,
          'model': 'Qwen',
          'localReady': local,
          'voice': voice,
          'capabilities': [
            'voice',
            'role.edit',

            if (images) ...['pickChatImage', 'chatScene'],
            if (replaySupported) ...['replayVoice', 'threads', 'shareText'],
          ],
          'roles': [
            {
              'id': 'xiaopi',
              'name': '小皮',
              'editable': true,
              'description': '陪你看电影、玩游戏、聊日常。',
            },
            {'id': 'li', 'name': '小李', 'description': '户外爱好者'},
          ],
        },
        'history' => history,
        'pickChatImage' => {'token': 'picked', 'bytes': photo},
        'discardChatImage' => true,
        'mediaRead' => photo,
        'speakText' => (playbacks..add(Completer<bool>())).last.future,
        'remote' ||
        'fixtureGenerate' => (reply = Completer<Map<String, dynamic>>()).future,
        'settings' => () {
          voice = call.arguments['voice'];
          return true;
        }(),
        'nativePage' ||
        'clear' ||
        'cancel' ||
        'stopVoice' ||
        'shareText' => true,
        _ => throw UnimplementedError(call.method),
      };
    };
    messenger.setMockMethodCallHandler(channel, handle);
    business = _VoiceBusiness(
      recorder: _Recorder(requests),
      channel: channel,
      createStore: (owner, _) => FixtureStore(owner, handle),
      createTransport: () => FixtureTransport(handle),
      createChatTurn: () => agent = ModelFixture(),
    );
    await business.refresh();
  });
  tearDown(() {
    business.dispose();
    messenger.setMockMethodCallHandler(channel, null);
  });
  Future<void> mount(
    WidgetTester tester,
    Size size, {
    double scale = 1,
    bool settle = true,
    VoidCallback? onBack,
  }) async {
    await tester.binding.setSurfaceSize(size);
    addTearDown(() => tester.binding.setSurfaceSize(null));
    await tester.pumpWidget(
      ProviderScope(
        overrides: [businessProvider.overrideWithValue(business)],
        child: MaterialApp(
          home: MediaQuery(
            data: MediaQueryData(
              size: size,
              textScaler: TextScaler.linear(scale),
            ),
            child: Scaffold(
              body: SafeArea(
                child: ListenableBuilder(
                  listenable: business,
                  builder: (_, _) => ChatPage(
                    business: business,
                    onBack: onBack,
                    onSettings: () {
                      settings++;
                    },
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
    );
    if (settle) await tester.pumpAndSettle();
  }

  testWidgets('macOS exposes chat bubbles as text and keeps them selectable', (
    t,
  ) async {
    engine = 'cloud';
    await business.refresh();
    expect(t.binding.semanticsEnabled, isTrue);
    await mount(t, const Size(820, 600));
    await t.enterText(find.byKey(input), 'Reply only OK');
    await t.pump();
    await t.testTextInput.receiveAction(TextInputAction.send);
    await t.pump();
    reply.complete({'text': 'OK'});
    await t.pumpAndSettle();
    expect(find.byType(SelectableText), findsNWidgets(2));
    for (final text in ['Reply only OK', 'OK']) {
      final node = t.getSemantics(find.bySemanticsLabel(text));
      expect(node.label, text);
      expect(node.flagsCollection.isTextField, isFalse);
    }
    final editor = find.descendant(
      of: find.byKey(input),
      matching: find.byType(EditableText),
    );
    expect(t.getSemantics(editor).flagsCollection.isTextField, isTrue);
  }, variant: TargetPlatformVariant.only(TargetPlatform.macOS));

  testWidgets('Speaker reflects saved state without rebuilding the shell', (
    t,
  ) async {
    await t.pumpWidget(
      ProviderScope(
        overrides: [businessProvider.overrideWithValue(business)],
        child: MaterialApp(
          home: Scaffold(
            body: ChatPage(business: business, onSettings: () {}),
          ),
        ),
      ),
    );
    await t.pumpAndSettle();
    requests.clear();
    for (final action in ['开启朗读', '关闭朗读']) {
      await t.tap(find.byTooltip(action));
      await t.pumpAndSettle();
      expect(voice, action == '开启朗读');
    }
    expect(find.byTooltip('开启朗读'), findsOneWidget);
    expect(requests.map((c) => c.method), [
      'settings',
      'settings',
      'stopVoice',
    ]);
  });

  for (final mode in ['cloud', 'custom']) {
    testWidgets('$mode can send a photo without typing and retry safely', (
      t,
    ) async {
      engine = mode;
      images = true;
      await business.refresh();
      await mount(t, const Size(360, 740));
      await t.tap(find.byTooltip('添加图片'));
      await t.pumpAndSettle();
      expect(find.byTooltip('移除图片'), findsOneWidget);
      await t.tap(find.byKey(const ValueKey('chat-send')));
      await t.pump();
      final args =
          requests.singleWhere((c) => c.method == 'remote').arguments as Map;
      expect(args['attachment'], 'picked');
      expect(args['text'], isNotEmpty);
      reply.completeError(PlatformException(code: 'offline'));
      await t.pumpAndSettle();
      expect(business.draft, isEmpty);
      expect(business.attachment, isNotNull);
      engine = 'local';
      await business.refresh();
      await t.pumpAndSettle();
      expect(business.attachment, isNull);
    });
  }

  testWidgets(
    'Voice mode replaces the file picker and supports slide to cancel',
    (t) async {
      await mount(t, const Size(360, 740));
      expect(find.byTooltip('音频转文字'), findsNothing);
      await t.tap(find.byTooltip('语音输入'));
      await t.pumpAndSettle();
      final press = await t.startGesture(t.getCenter(find.text('按住 说话')));
      await t.pump(const Duration(milliseconds: 450));
      await t.pump();
      expect(find.text('松手 发语音'), findsOneWidget);
      await press.moveTo(t.getCenter(find.text('取消')));
      await t.pump();
      expect(find.text('松手 取消'), findsOneWidget);
      await press.up();
      await t.pumpAndSettle();
      expect(requests.map((e) => e.method), contains('cancelRecording'));
      expect(requests.map((e) => e.method), isNot(contains('fixtureGenerate')));
      expect(business.draft, isEmpty);
    },
  );

  testWidgets('Backgrounding a compact recording cancels without sending', (
    t,
  ) async {
    images = true;
    await business.refresh();
    await mount(t, const Size(320, 215), scale: 2);
    await t.tap(find.byTooltip('语音输入'));
    await t.pumpAndSettle();
    final press = await t.startGesture(t.getCenter(find.text('按住 说话')));
    await t.pump(const Duration(milliseconds: 450));
    await t.pump();
    expect(find.text('松手 发语音'), findsOneWidget);
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    await t.pump();
    await press.up();
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await t.pumpAndSettle();
    expect(find.text('松手 发语音'), findsNothing);
    expect(requests.map((e) => e.method), contains('cancelRecording'));
    expect(requests.map((e) => e.method), isNot(contains('finishRecording')));
  });

  testWidgets('Sliding right edits the transcript and keeps a typed draft', (
    t,
  ) async {
    business.draft = '开头';
    await mount(t, const Size(360, 740));
    await t.tap(find.byTooltip('语音输入'));
    await t.pumpAndSettle();
    final press = await t.startGesture(t.getCenter(find.text('按住 说话')));
    await t.pump(const Duration(milliseconds: 400));
    await t.pump();
    await press.moveTo(t.getCenter(find.text('滑到这里 转文字')));
    await t.pump();
    expect(find.text('松手 编辑'), findsOneWidget);
    await press.up();
    await t.pumpAndSettle();
    expect(requests.map((e) => e.method), isNot(contains('fixtureGenerate')));
    expect(business.draft, '开头\n语音测试');
    expect(find.byKey(input), findsOneWidget);
  });

  testWidgets('Release sends a playable clip and preserves typed text', (
    t,
  ) async {
    replaySupported = true;
    await business.refresh();
    business.draft = '草稿';
    await mount(t, const Size(360, 740));
    await t.tap(find.byTooltip('语音输入'));
    await t.pumpAndSettle();
    final press = await t.startGesture(t.getCenter(find.text('按住 说话')));
    await t.pump(const Duration(milliseconds: 400));
    await t.pump();
    await press.up();
    await t.pump();
    final args =
        requests.singleWhere((e) => e.method == 'fixtureGenerate').arguments
            as Map;
    expect(args['text'], '语音测试');
    expect(args['recording'], 'clip');
    expect(args.values.whereType<Uint8List>(), isEmpty);
    reply.complete({'text': '收到'});
    await t.pumpAndSettle();
    expect(business.draft, '草稿');
    expect(find.text('6″'), findsOneWidget);
    expect(business.canReplay(business.messages.first), isTrue);
    history = [
      {
        'role': 'user',
        'text': '语音测试',
        'recording': 'clip',
        'durationMs': '6000',
      },
      {'role': 'assistant', 'text': '收到'},
    ];
    await business.refresh();
    await t.pumpAndSettle();
    expect(find.text('6″'), findsOneWidget);
    expect(business.canReplay(business.messages.first), isTrue);
  });

  testWidgets('Chat image belongs to its conversation and has no scene input', (
    t,
  ) async {
    images = true;
    await business.refresh();
    await mount(t, const Size(760, 800));
    expect(find.byTooltip('对话场景'), findsNothing);
    await t.tap(find.byTooltip('添加图片'));
    await t.pumpAndSettle();
    expect(find.byTooltip('移除图片'), findsOneWidget);
    await t.tap(find.byTooltip('移除图片'));
    await t.pumpAndSettle();
    expect(requests.last.method, 'discardChatImage');
    await business.pickImage();
    await t.pumpAndSettle();
    await t.enterText(find.byKey(input), '画面里有什么？');
    await t.pump();
    await t.tap(find.byKey(const ValueKey('chat-send')));
    await t.pump();
    final send =
        requests.singleWhere((e) => e.method == 'fixtureGenerate').arguments
            as Map;
    expect(send.containsKey('scene'), isFalse);
    expect(send['attachment'], 'picked');
    expect(send.values.whereType<Uint8List>(), isEmpty);
    reply.complete({'text': '一只猫'});
    await t.pumpAndSettle();
    expect(business.attachment, isNull);
    await business.pickImage();
    await business.selectRole('li');
    await t.pumpAndSettle();
    expect(business.attachment, isNull);
  });

  testWidgets(
    'Visible history fetches only a stored user image from the current thread',
    (t) async {
      images = true;
      history = [
        {'role': 'user', 'text': '看这个', 'image': 'phub-image:1'},
        {'role': 'assistant', 'text': '好的'},
      ];
      await business.refresh();
      final original = business.messages.first;
      await mount(t, const Size(760, 800));
      expect(requests.where((c) => c.method == 'mediaRead').single.arguments, {
        'scope': 'guest',
        'role': 'xiaopi',
        'image': 'phub-image:1',
      });
      await business.selectRole('li');
      expect(await business.loadImage(original), isNull);
    },
  );

  testWidgets(
    'replay only persisted assistant messages, using the selected thread',
    (tester) async {
      history = [
        {'role': 'user', 'text': '问题'},
        {'role': 'assistant', 'text': '回答'},
        {'role': 'assistant', 'text': '回答'},
      ];
      await business.refresh();
      await mount(tester, const Size(768, 690));
      expect(find.byTooltip('朗读这条回复'), findsNothing);
      replaySupported = true;
      await business.refresh();
      await business.selectRole('li', thread: 'local-thread');
      await tester.pumpAndSettle();
      final play = find.byTooltip('朗读这条回复');
      final stop = find.byTooltip('停止朗读');
      expect(play, findsNWidgets(2));
      await tester.tap(play.first);
      await tester.pumpAndSettle();
      expect(stop, findsOneWidget);
      expect(requests.last.arguments, {
        'scope': 'guest',
        'role': 'li',
        'text': '回答',
        'replay': true,
      });
      await tester.tap(play.last);
      await tester.pumpAndSettle();
      expect(playbacks.length, 2);
      playbacks.first.complete(false);
      await tester.pumpAndSettle();
      expect(stop, findsOneWidget);
      await tester.tap(stop);
      await tester.pumpAndSettle();
      expect(requests.last.method, 'stopVoice');
      expect(stop, findsNothing);
      playbacks.last.complete(true);
      await tester.pumpAndSettle();
      expect(voice, isFalse);
      expect(requests.any((c) => c.method == 'settings'), isFalse);
    },
  );

  testWidgets('short chat starts at top and offers copy without sharing', (
    tester,
  ) async {
    history = [
      {'role': 'user', 'text': '分享测试问题'},
      {'role': 'assistant', 'text': '只分享这条回答'},
    ];
    await business.refresh();

    replaySupported = true;
    await business.refresh();
    await business.selectRole('li', thread: 'branch');
    await mount(tester, const Size(768, 690), settle: false);
    final firstTop = tester.getTopLeft(find.text('分享测试问题')).dy;
    expect(firstTop, lessThan(150));
    await tester.binding.setSurfaceSize(const Size(768, 475));
    await tester.pump();
    expect(tester.getTopLeft(find.text('分享测试问题')).dy, closeTo(firstTop, 1));
    await tester.pumpAndSettle();
    expect(find.byTooltip('分享这条消息'), findsNothing);
    expect(find.byTooltip('分享这条回复'), findsNothing);
    expect(tester.getTopLeft(find.text('分享测试问题')).dy, lessThan(150));
    expect(
      tester.getTopLeft(find.text('只分享这条回答')).dy,
      greaterThan(tester.getTopLeft(find.text('分享测试问题')).dy),
    );
    await tester.longPress(find.text('只分享这条回答'));
    await tester.pumpAndSettle();
    expect(find.text('分享整条'), findsNothing);
    expect(find.text('复制整条'), findsOneWidget);
  });

  testWidgets('resume does not move a short transcript while history reloads', (
    t,
  ) async {
    history = [
      {'role': 'assistant', 'text': '原位置'},
    ];
    await business.refresh();
    await mount(t, const Size(390, 780));
    final message = find.text('原位置');
    final top = t.getTopLeft(message).dy;
    expect(top, lessThan(150));
    delayHistory = Completer<void>();
    final refreshing = business.refresh();
    await t.pump();
    await t.pump(const Duration(milliseconds: 80));
    expect(business.loadingHistory, isTrue);
    expect(t.getTopLeft(message).dy, closeTo(top, 1));
    expect(find.byType(CircularProgressIndicator), findsNothing);
    delayHistory!.complete();
    await refreshing;
    await t.pump();
    expect(t.getTopLeft(message).dy, closeTo(top, 1));
    await t.pumpAndSettle();
    expect(t.getTopLeft(message).dy, closeTo(top, 1));
  });

  testWidgets('reserved score never reaches a remote model without a service', (
    tester,
  ) async {
    engine = 'cloud';
    await business.refresh();
    await mount(tester, const Size(390, 800));
    await business.send('/score');
    await tester.pumpAndSettle();
    expect(business.error, isNotNull);
    expect(
      requests.where(
        (c) => ['remote', 'fixtureGenerate', 'readCounter'].contains(c.method),
      ),
      isEmpty,
    );
    expect(business.messages, isEmpty);
  });

  testWidgets('streaming and temporary replies have no replay action', (
    tester,
  ) async {
    replaySupported = true;
    await business.refresh();
    await mount(tester, const Size(320, 570), scale: 2);
    final score = business.send('显示临时分数');
    await tester.pumpAndSettle();
    expect(find.byTooltip('朗读这条回复'), findsNothing);
    reply.complete({'text': '临时分数', 'temporary': true});
    await score;

    await tester.pumpAndSettle();
    expect(find.byTooltip('朗读这条回复'), findsNothing);
    final normal = business.send('测试');
    await tester.pumpAndSettle();
    reply.complete({'text': '一条新的回复'});
    await normal;
    await tester.pumpAndSettle();
    expect(find.byTooltip('朗读这条回复'), findsOneWidget);
    await tester.tap(find.byTooltip('朗读这条回复'));
    await tester.pumpAndSettle();
    expect(find.byTooltip('停止朗读'), findsOneWidget);
    scope = 'another';
    await business.refresh();
    playbacks.single.completeError(PlatformException(code: 'invalid'));
    await tester.pumpAndSettle();
    expect(find.byTooltip('停止朗读'), findsNothing);
    expect(business.error, isNull);
    expect(tester.takeException(), isNull);
  });

  testWidgets(
    'changing roles ends manual playback and rejects the stale line',
    (tester) async {
      replaySupported = true;
      history = [
        {'role': 'assistant', 'text': '相同的一条回复'},
      ];
      await business.refresh();
      final old = business.messages.single;
      final spoken = business.replayVoice(old);
      await business.selectRole('li');
      expect(
        requests.map((r) => r.method),
        containsAllInOrder(['speakText', 'stopVoice', 'history']),
      );
      expect(business.replaying, isNull);
      await business.replayVoice(old);
      expect(playbacks.length, 1);
      playbacks.single.completeError(PlatformException(code: 'invalid'));
      await spoken;
      expect(business.error, isNull);
    },
  );
  for (final size in [
    const Size(320, 550),
    const Size(768, 540),
    const Size(1280, 720),
    const Size(320, 215),
  ]) {
    testWidgets('chat at double text scale on $size', (tester) async {
      history = [
        {'role': 'user', 'text': '你好，这是一条较长的消息。'},
        {'role': 'assistant', 'text': '今天有什么有趣的事吗？'},
      ];
      await business.refresh();
      await mount(tester, size, scale: 2, onBack: () {});
      await tester.enterText(find.byKey(input), '测试文本');
      await tester.pumpAndSettle();
      expect(find.byTooltip('发送'), findsOneWidget);
      expect(tester.takeException(), isNull);
    });
  }
  testWidgets('suggestion, stream, cancellation, account isolation', (
    tester,
  ) async {
    await mount(tester, const Size(390, 800));
    await tester.tap(find.text('来局游戏'));
    await tester.pumpAndSettle();
    expect(business.draft, contains('猜词'));
    await tester.tap(find.byKey(const ValueKey('chat-send')));
    await tester.pumpAndSettle();
    agent.delta('第一条线索');
    await tester.pump();
    expect(find.text('第一条线索'), findsOneWidget);
    await tester.tap(find.byKey(const ValueKey('chat-stop')));
    await tester.pumpAndSettle();
    expect(requests.last.method, 'cancel');
    expect(business.draft, contains('猜词'));
    scope = 'new-owner';
    await business.refresh();
    reply.complete({'text': '旧回复'});
    await tester.pumpAndSettle();
    expect(
      tester.widget<TextField>(find.byKey(input)).controller!.text,
      isEmpty,
    );
    expect(find.text('旧回复'), findsNothing);
  });
  testWidgets('draft persists across role selection, voice and settings work', (
    tester,
  ) async {
    await mount(tester, const Size(390, 800));
    await tester.enterText(find.byKey(input), '小皮的草稿');
    await tester.tap(find.byTooltip('编辑角色'));
    await tester.pumpAndSettle();
    expect(find.text('聊天角色'), findsNothing);
    final edit =
        requests.singleWhere((e) => e.method == 'nativePage').arguments as Map;
    expect(edit['page'], 'role.edit');
    expect(edit['role'], 'xiaopi');
    expect(find.text('小皮的草稿'), findsOneWidget);
    await business.selectRole('li');
    await tester.pumpAndSettle();
    expect(business.roleId, 'li');
    expect(business.draft, isEmpty);
    await business.selectRole('xiaopi');
    await tester.pumpAndSettle();
    expect(find.text('小皮的草稿'), findsOneWidget);
    requests.clear();
    await tester.tap(find.byTooltip('开启朗读'));
    await tester.pumpAndSettle();
    expect(find.byTooltip('关闭朗读'), findsOneWidget);
    await tester.tap(find.byTooltip('关闭朗读'));
    await tester.pumpAndSettle();
    expect(requests.map((r) => r.method), [
      'settings',
      'settings',
      'stopVoice',
    ]);
    expect(business.voice, isFalse);
    expect(find.text('小皮的草稿'), findsOneWidget);
    local = false;
    await business.refresh();
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('发送'));
    expect(settings, 1);
    expect(requests.where((e) => e.method == 'fixtureGenerate'), isEmpty);
  });
  testWidgets('chat header omits delete and settings', (tester) async {
    history = [
      {'role': 'assistant', 'text': '先别删除'},
    ];
    await business.refresh();
    await mount(tester, const Size(1280, 720));
    expect(find.byTooltip('清空聊天记录'), findsNothing);
    expect(find.byTooltip('对话设置'), findsNothing);
    expect(find.text('先别删除'), findsOneWidget);
  });

  testWidgets('Flyer streams a single reply with expandable tool activity', (
    t,
  ) async {
    await mount(t, const Size(390, 800));
    await t.enterText(find.byKey(input), '现在几点？');
    await t.testTextInput.receiveAction(TextInputAction.send);
    await t.pumpAndSettle();
    final controller = t.widget<Chat>(find.byType(Chat)).chatController;
    final pending = controller.messages.last;
    expect(pending, isA<TextStreamMessage>());
    agent.status(const ChatStep('role-chat', StepPhase.done));
    agent.status(const ChatStep('local_time', StepPhase.running, tool: true));
    agent.delta('现在');
    await t.pump();
    expect(find.text('Skill · role-chat ✓'), findsOneWidget);
    expect(find.text('MCP · local_time …'), findsOneWidget);
    expect(find.text('现在'), findsOneWidget);
    agent.status(
      const ChatStep('local_time', StepPhase.done, tool: true, result: '12:43'),
    );
    agent.delta('是 12:43');
    await t.pump();
    expect(find.text('现在是 12:43'), findsOneWidget);
    reply.complete({'text': '现在是 12:43'});
    await t.pumpAndSettle();
    expect(controller.messages, hasLength(2));
    expect(controller.messages.last, isA<CustomMessage>());
    expect(controller.messages.last.id, pending.id);
    expect(find.text('MCP · local_time …'), findsNothing);
    expect(
      t.getSemantics(find.text('Skill · role-chat ✓')).label,
      'Skill · role-chat ✓',
    );
    expect(
      t.getSemantics(find.text('MCP · local_time ✓')).label,
      'MCP · local_time ✓',
    );
    await t.tap(find.text('MCP · local_time ✓'));
    await t.pumpAndSettle();
    expect(find.text('12:43'), findsOneWidget);
    expect(find.text('现在是 12:43'), findsOneWidget);
    expect(business.messages.last.steps, hasLength(2));
  });

  testWidgets('stream and final score update the same selectable reply', (
    tester,
  ) async {
    var returns = 0;
    await mount(tester, const Size(390, 800), onBack: () => returns++);
    await tester.enterText(find.byKey(input), '显示临时分数');
    await tester.testTextInput.receiveAction(TextInputAction.send);
    await tester.pumpAndSettle();
    final controller = tester.widget<Chat>(find.byType(Chat)).chatController;
    expect(find.byType(ChatAnimatedListReversed), findsOneWidget);
    expect(controller.messages, hasLength(2));
    final id = controller.messages.last.id;
    for (final part in ['临时', '分数']) {
      agent.delta(part);
      await tester.pump();
    }
    expect(find.text('临时分数'), findsOneWidget);
    expect(controller.messages.last.id, id);
    final revision = business.inboxRevision;
    reply.complete({'text': '临时分数 12', 'temporary': true});
    await tester.pumpAndSettle();
    expect(controller.messages, hasLength(2));
    expect(controller.messages.last.id, id);
    expect(business.inboxRevision, revision);
    expect((controller.messages.last as TextMessage).text, '临时分数 12');
    expect(
      find.byWidgetPredicate((w) => w is SelectableText && w.data == '临时分数 12'),
      findsOneWidget,
    );
    await tester.tap(find.byTooltip('返回会话列表'));
    expect(returns, 1);
  });

  testWidgets(
    'earlier history keeps duplicate IDs distinct and scroll anchored',
    (tester) async {
      history = List.generate(50, (_) => {'role': 'assistant', 'text': '重复消息'});
      await business.refresh();
      await mount(tester, const Size(1024, 720));
      final controller = tester.widget<Chat>(find.byType(Chat)).chatController;
      final scroll = tester
          .widget<ChatAnimatedListReversed>(
            find.byType(ChatAnimatedListReversed),
          )
          .scrollController!;
      final ids = controller.messages.map((e) => e.id).toList();
      expect(ids.toSet(), hasLength(50));
      scroll.jumpTo(scroll.position.maxScrollExtent);
      await tester.pumpAndSettle();
      final offset = scroll.offset;
      history = [
        {'role': 'assistant', 'text': '更早的记录'},
        ...history,
      ];
      await tester.tap(find.text('加载更早的消息'));
      await tester.pumpAndSettle();
      expect(controller.messages.skip(1).map((e) => e.id), orderedEquals(ids));
      expect(scroll.offset, closeTo(offset, 1));
      expect(find.text('更早的记录'), findsOneWidget);
      await tester.enterText(find.byKey(input), '新消息');
      await tester.pumpAndSettle();
      expect(scroll.offset, 0);
    },
  );

  testWidgets('changing role or account cannot display the previous thread', (
    tester,
  ) async {
    history = List.generate(
      15,
      (i) => {'role': 'assistant', 'text': '旧账户消息 $i'},
    );
    await business.refresh();
    await mount(tester, const Size(390, 800));
    final chat = find.byType(Chat);
    final initial = tester.widget<Chat>(chat).chatController;
    final timeline = find.byType(ChatAnimatedListReversed);
    ScrollController scroll() =>
        tester.widget<ChatAnimatedListReversed>(timeline).scrollController!;
    scroll().jumpTo(150);
    await tester.pumpAndSettle();
    final records = history;
    history = [
      {'role': 'assistant', 'text': '另一角色'},
    ];
    await business.selectRole('li');
    await tester.pumpAndSettle();
    expect(tester.widget<Chat>(chat).chatController, isNot(same(initial)));
    expect(find.text('另一角色'), findsOneWidget);
    expect(scroll().offset, 0);
    history = records;
    delayHistory = Completer<void>();
    final switching = business.selectRole('xiaopi');
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 120));
    expect(find.text('另一角色'), findsNothing);
    expect(business.loadingHistory, isTrue);
    delayHistory!.complete();
    await switching;
    await tester.pumpAndSettle();
    expect(scroll().offset, 150);
    scope = 'another-account';
    history = [];
    await business.refresh();
    await tester.pumpAndSettle();
    expect(scroll().offset, 0);
    expect(tester.widget<Chat>(chat).chatController.messages, isEmpty);
    expect(find.textContaining('旧账户消息'), findsNothing);
  });
}
