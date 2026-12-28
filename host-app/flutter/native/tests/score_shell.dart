// Compiled only by check-score-shell.sh in a disposable macOS Flutter project.
import 'dart:io';
import 'dart:convert';
import 'dart:ui' as ui;
import 'package:flutter/rendering.dart';
import 'package:phub_desktop/runner.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:phub_desktop/host/services/host_state.dart';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:liquid_glass_widgets/liquid_glass_widgets.dart';
import 'package:phub_desktop/host/bootstrap.dart';

const _panel = MethodChannel('phub/test/score');
final _binding = WidgetsFlutterBinding.ensureInitialized();

Element? _find(bool Function(Widget) matches) {
  Element? found;
  void visit(Element element) {
    if (found != null) return;
    if (matches(element.widget)) {
      found = element;
    } else {
      element.visitChildren(visit);
    }
  }

  _binding.rootElement?.visitChildren(visit);
  return found;
}

Future<void> _wait(String description, bool Function() ready) async {
  final elapsed = Stopwatch()..start();
  while (!ready()) {
    if (elapsed.elapsed.inSeconds >= 35) throw StateError(description);
    await Future<void>.delayed(const Duration(milliseconds: 80));
    await _binding.endOfFrame;
  }
}

Future<void> _tap(String label) async {
  Element? target() => _find(
    (w) =>
        (w is Text && w.data == label) ||
        w.key == ValueKey(label) ||
        (w is IconButton && w.tooltip == label),
  );
  await _wait(label, () => target() != null);
  await _press(target()!);
}

Future<void> _press(Element element) async {
  final box = element.findRenderObject()! as RenderBox;
  final at = box.localToGlobal(box.size.center(Offset.zero));
  _binding.handlePointerEvent(PointerDownEvent(position: at, pointer: 1));
  _binding.handlePointerEvent(PointerUpEvent(position: at, pointer: 1));
  await _binding.endOfFrame;
}

final _screen = GlobalKey();

Future<void> _capture(String name) async {
  await _wait('stable route', () {
    final element = _find((w) => w is BackButton);
    return element == null ||
        ModalRoute.of(element)?.animation?.isCompleted == true;
  });
  await Future<void>.delayed(const Duration(milliseconds: 750));
  await _binding.endOfFrame;
  final surface =
      _screen.currentContext!.findRenderObject()! as RenderRepaintBoundary;
  final image = await surface.toImage();
  final data = await image.toByteData(format: ui.ImageByteFormat.png);
  image.dispose();
  stdout.writeln(
    'PHUB_IMAGE $name ${base64Encode(data!.buffer.asUint8List())}',
  );
  await stdout.flush();
}

Future<void> _saveRole(String name) async {
  Element? field(String label) =>
      _find((w) => w is TextField && w.decoration?.labelText == label);
  await _wait(
    'role form',
    () => field('角色名称') != null && field('系统提示词') != null,
  );
  for (final entry in {'角色名称': name, '系统提示词': '简洁地解释游戏规则。'}.entries) {
    final input = field(entry.key)!.widget as TextField;
    input.controller!.text = entry.value;
    input.onChanged?.call(entry.value);
  }
  await Future<void>.delayed(const Duration(milliseconds: 400));
  await _tap('保存');
}

Future<void> _scoreAction(String action) async {
  Element? target() => _find(
    (w) =>
        w is TextButton &&
        w.key == ValueKey('score-$action') &&
        w.onPressed != null,
  );
  await _wait(action, () => target() != null);
  await Scrollable.ensureVisible(target()!);
  await _binding.endOfFrame;
  await _press(target()!);
}

Future<void> _query([String prompt = '/score']) async {
  await _tap('chat-input');
  final input =
      _find((w) => w.key == const ValueKey('chat-input'))!.widget as TextField;
  input.controller!.text = prompt;
  input.onChanged!(prompt);
  await _binding.endOfFrame;
  await _tap('chat-send');
}

Future<void> _independentChat() async {
  const prompt = '只回答数字，七加五等于几？';
  await _tap('新建对话');
  bool independent(Widget w) =>
      w is Text && (w.data?.startsWith('独立会话') ?? false);
  await _wait('new chat did not open', () => _find(independent) != null);
  await _query(prompt);
  bool arithmetic(Widget w) =>
      w is SelectableText && (w.data?.contains(RegExp(r'12|十二')) ?? false);
  await _wait('isolated Rig response', () => _find(arithmetic) != null);
  final answer = (_find(arithmetic)!.widget as SelectableText).data!;
  await _wait(
    'thread preview',
    () => _find((w) => w is Text && w.data == answer) != null,
  );
  await _capture('thread');
  if (Platform.environment['PHUB_VERIFY_SHARE'] == '1') {
    final business = ProviderScope.containerOf(
      _find(arithmetic)!,
      listen: false,
    ).read(businessProvider);
    final line = business.messages.last;
    if (line.text != answer || !business.canShare(line)) {
      throw StateError('unavailable share');
    }
    await _panel.invokeMethod('watchShare');
    await _tap('分享这条回复');
    await Future<void>.delayed(const Duration(seconds: 2));
    if (await _panel.invokeMethod<bool>('didShareMenu') != true ||
        business.error != null) {
      throw StateError(
        'system menu not observed, failure=${business.error != null}',
      );
    }
    stdout.writeln(
      'PASS native share menu opened and cancelled without selecting a service',
    );
  }
  if (Platform.environment['PHUB_VERIFY_REPLAY'] == '1') {
    bool replay(Widget w) => w is IconButton && w.tooltip == '朗读这条回复';
    bool stop(Widget w) => w is IconButton && w.tooltip == '停止朗读';
    await _tap('朗读这条回复');
    await _wait('manual replay did not start', () => _find(stop) != null);
    await _tap('停止朗读');
    await _wait('manual replay did not stop', () => _find(replay) != null);
    final elapsed = Stopwatch()..start();
    await _tap('朗读这条回复');
    await _wait('second replay did not start', () => _find(stop) != null);
    await _wait('replay did not finish', () => _find(replay) != null);
    if (elapsed.elapsedMilliseconds < 140 ||
        _find((w) => w is Text && w.data == '设置') != null ||
        _find((w) => w is IconButton && w.tooltip == '开启朗读') == null) {
      throw StateError('replay failed or changed the voice preference');
    }
    stdout.writeln(
      'PASS isolated assistant replay stopped then finished in ${elapsed.elapsedMilliseconds} ms, automatic voice off',
    );
  }
  runApp(const SizedBox.shrink());
  await _binding.endOfFrame;
  runApp(const HostApp(nativeMac: true, sessions: []));
  await _wait(
    'default home did not reload',
    () => _find((w) => w is Text && w.data == '聊聊今天') != null,
  );
  if (_find(arithmetic) != null) {
    throw StateError('independent reply leaked into home');
  }
  await _tap(answer);
  await _wait(
    'independent chat not restored',
    () =>
        _find(arithmetic) != null &&
        _find((w) => w is SelectableText && w.data == prompt) != null,
  );
  await _tap('清空聊天记录');
  await _wait(
    'wrong clear target',
    () =>
        _find((w) => w is Text && (w.data?.contains('这条独立会话') ?? false)) !=
        null,
  );
  await Future<void>.delayed(const Duration(milliseconds: 450));
  await _tap('清空');
  await _wait(
    'independent chat not removed',
    () =>
        _find(arithmetic) == null &&
        _find(independent) == null &&
        _find((w) => w is Text && w.data == answer) == null &&
        _find((w) => w is Text && w.data == '聊聊今天') != null,
  );
  stdout.writeln(
    'PASS independent local Rig chat created, persisted, reselected and cleared without changing home',
  );
}

Future<void> main() async {
  try {
    WidgetsFlutterBinding.ensureInitialized();
    await LiquidGlassWidgets.initialize();
    runApp(
      RepaintBoundary(
        key: _screen,
        child: HostApp(
          nativeMac: true,
          sessions: createSessions(includeGames: true),
        ),
      ),
    );
    await _binding.endOfFrame;
    await _wait(
      'foreground',
      () => _binding.lifecycleState == AppLifecycleState.resumed,
    );
    await _wait(
      'inbox',
      () => _find((w) => w is Text && w.data == '最近会话') != null,
    );
    if (Platform.environment['PHUB_VERIFY_ROLES'] == '1') {
      await Future<void>.delayed(const Duration(milliseconds: 500));
      await _tap('创建角色');
      await _saveRole('小松');
      await _wait(
        'created role',
        () => _find((w) => w is Text && w.data == '小松') != null,
      );
      stdout.writeln('PASS created local role in Flutter editor');
      await Future<void>.delayed(const Duration(milliseconds: 500));
      await _tap('小松');
      await Future<void>.delayed(const Duration(milliseconds: 500));
      await _tap('编辑角色');
      await _saveRole('松果');
      await _wait(
        'edited role',
        () => _find((w) => w is Text && w.data == '松果') != null,
      );
      await Future<void>.delayed(const Duration(milliseconds: 500));
      await _tap('松果');
      await _wait(
        'role profile',
        () => _find((w) => w is Text && w.data == '进入对话') != null,
      );
      await Future<void>.delayed(const Duration(milliseconds: 450));
      await _capture('roles');
      await _tap('进入对话');
      await _wait(
        'role selected',
        () => ProviderScope.containerOf(
          _find((w) => w is Text && w.data == '松果')!,
          listen: false,
        ).read(businessProvider).roleId.startsWith('local:'),
      );
      stdout.writeln(
        'PASS Mac role created, renamed, profile reopened and chat selected',
      );
      exit(0);
    }
    await _capture('chat');
    await _tap('应用');
    await _wait(
      'catalog',
      () => _find((w) => w is Text && w.data == '下载管理') != null,
    );
    await _capture('apps');
    await _tap('下载管理');
    await _wait('downloads', () => _find((w) => w is BackButton) != null);
    await _capture('downloads');
    await _press(_find((w) => w is BackButton)!);
    await Future<void>.delayed(const Duration(milliseconds: 450));
    await _tap('应用市场');
    await _wait('market', () => _find((w) => w is BackButton) != null);
    await _capture('market');
    await _press(_find((w) => w is BackButton)!);
    await Future<void>.delayed(const Duration(milliseconds: 450));
    await _tap('我的');
    await _capture('profile');
    await _tap('设备');
    await _capture('devices');
    final inventory = ProviderScope.containerOf(
      _find((w) => w is Text && w.data == '管理服务')!,
      listen: false,
    ).read(businessProvider).usesServiceInventory;
    await _tap('管理服务');
    if (inventory) await _tap('打开内置计分板');
    for (final action in ['install', 'authorize', 'start', 'increment']) {
      await _scoreAction(action);
    }
    await _wait(
      'score=1',
      () =>
          _find(
            (w) => w is Text && (w.data?.startsWith('当前分数  1 ') ?? false),
          ) !=
          null,
    );
    await _scoreAction('grantRead');
    await _wait(
      'compact bar',
      () => _find((w) => w is IconButton && w.tooltip == '展开计分板') != null,
    );
    await _tap('聊天');
    await _query();
    bool receipt(Widget w) => w is SelectableText && w.data == '当前分数是 1 分。';
    await _wait('missing verified score', () => _find(receipt) != null);
    if (_find((w) => w is IconButton && w.tooltip == '朗读这条回复') != null) {
      throw StateError('temporary score exposed a replay action');
    }
    await _capture('score');
    stdout.writeln('PASS Flutter chat rendered the real local score=1');
    await _query();
    await _wait(
      'grant reused',
      () =>
          _find((w) => w is Text && (w.data?.contains('允许小皮读取一次') ?? false)) !=
          null,
    );
    await _tap('展开计分板');
    await _scoreAction('revoke');
    await _scoreAction('uninstall');
    await _wait(
      'uninstalled',
      () => _find((w) => w.key == const ValueKey('score-install')) != null,
    );
    await _tap('关闭计分板');
    runApp(const SizedBox.shrink());
    await _binding.endOfFrame;
    runApp(
      RepaintBoundary(
        key: _screen,
        child: const HostApp(nativeMac: true, sessions: []),
      ),
    );
    await _wait(
      'reload chat',
      () => _find((w) => w is Text && w.data == '聊聊今天') != null,
    );
    if (_find(receipt) != null) throw StateError('score persisted');
    stdout.writeln(
      'PASS second read denied, uninstalled and reloaded without score history',
    );
    await _independentChat();
    exit(0);
  } catch (error) {
    stderr.writeln('FAIL score shell: $error');
    exit(1);
  }
}
