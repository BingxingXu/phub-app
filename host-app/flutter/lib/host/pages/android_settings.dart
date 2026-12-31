import '../strings.dart';
import '../widgets/host_glass.dart';

import 'dart:async';
import 'dart:convert';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:phub_media/phub_media.dart';

import '../services/business.dart';
import '../services/role_transport.dart' show RoleTransport;
import 'profile_route.dart';
import '../services/speech_api.dart';
import 'speech_api_page.dart';

part 'android_settings_models.dart';
part 'android_settings_videos.dart';

const _titles = {
  'profile.appearance': '外观',
  'profile.language': '语言',
  'profile.model': '对话模型',
  'profile.voice': '语音模型',
  'profile.asr': '语音识别模型',
  'profile.lexicon': '陪玩词典',
  'profile.api': '自定义 API',
  'profile.videos': '下载与分析',
  'profile.storage': '数据与缓存',
  'profile.network': '应用代理',
};

Future<void> openAndroidSettings(
  BuildContext context,
  Business b,
  String page,
) async {
  if (!_titles.containsKey(page)) throw ArgumentError.value(page);
  final origin = ModalRoute.of(context)?.settings.name;
  await pushProfilePage<void>(
    context,
    page,
    (_) => _SettingsPage(b, page, origin: origin),
  );
}

class _SettingsPage extends StatefulWidget {
  const _SettingsPage(
    this.business,
    this.page, {
    this.origin,
    this.videoId,
    this.cloudVoice = false,
  });
  final bool cloudVoice;
  final String? origin;
  final String? videoId;
  final Business business;
  final String page;

  @override
  State<_SettingsPage> createState() => _SettingsState();
}

typedef _Data = Map<String, dynamic>;

String _size(num bytes) {
  if (bytes < 1024) return '$bytes B';
  if (bytes < 1048576) return '${(bytes / 1024).toStringAsFixed(1)} KB';
  if (bytes < 1073741824) return '${(bytes / 1048576).toStringAsFixed(1)} MB';
  return '${(bytes / 1073741824).toStringAsFixed(2)} GB';
}

class _SettingsState extends State<_SettingsPage> {
  Business get b => widget.business;
  String get page => widget.page;
  late final String scope;
  _Data data = {};
  String? message;
  bool busy = false, reading = false, networkEnabled = false;
  Completer<void>? _videoRefresh;
  bool _videoDetailOpen = false;
  Timer? poll;
  AppLifecycleListener? companionLifecycle;
  bool tinyBusy = false;
  String? tinyResult;
  Future<void> tinyAction(String language, bool test) async {
    if (tinyBusy || scope != b.scope) return;
    setState(() {
      tinyBusy = true;
      tinyResult = null;
    });
    try {
      if (test) {
        final result = await b.tryTinyAsr();
        if (mounted && scope == b.scope) tinyResult = result;
      } else {
        await b.selectAsrLanguage(language);
      }
    } catch (e) {
      if (mounted && scope == b.scope) {
        tinyResult = test ? b.tinyMessage(e) : '无法保存识别语言，请重试。';
      }
    } finally {
      if (mounted) {
        setState(() {
          tinyBusy = false;
        });
      }
    }
  }

  bool playingCustom = false;
  Widget customSpeech(SpeechKind kind) {
    final active = b.speech.active(kind);
    return ProfileGroup([
      ListTile(
        leading: Icon(
          active == null
              ? CupertinoIcons.link
              : CupertinoIcons.checkmark_circle_fill,
        ),
        title: Text(context.tr('自定义 API')),
        subtitle: active == null ? null : Text(active.label),
        trailing: const Icon(CupertinoIcons.chevron_forward),
        onTap: () async {
          if (playingCustom) b.playback.stop();
          await pushProfilePage<void>(
            context,
            'profile.${kind.name}.api',
            (_) => SpeechApiPage(b, kind),
          );
          if (mounted && scope == b.scope) changePlan(() {});
        },
      ),
    ]);
  }

  Future<void> previewCustom(SpeechConfig config) async {
    if (playingCustom) {
      b.playback.stop();
      return;
    }
    changePlan(() {
      playingCustom = true;
      message = null;
    });
    final text = context.tr('今天终于等到你了，我们一起去看海吧。');
    try {
      await b.stopVoice();
      if (mounted && scope == b.scope) await b.playback.play(config, text);
    } catch (e) {
      if (mounted) message = businessError(e);
    } finally {
      if (mounted) changePlan(() => playingCustom = false);
    }
  }

  bool checkingCloud = false, checkedCloud = false, cloudFailed = false;

  Future<void> refreshCloud() async {
    if (checkingCloud || scope != b.scope) return;
    setState(() {
      checkingCloud = checkedCloud = true;
      cloudFailed = false;
    });
    try {
      final result = await b.androidCall('hostSettings', {
        'page': page,
        'action': 'cloudList',
      });
      if (!mounted || scope != b.scope) return;
      // A selection or a download may have changed while the catalog was loading.
      data['cloudModels'] = result['cloudModels'] as List;
      if (page == 'profile.voice' && data['mode'] == 'PHUB') {
        final current = rows('cloudModels')
            .where((m) => m['id'] == data['selected'])
            .firstOrNull;
        if (current != null) data['label'] = current['label'];
      }
    } catch (_) {
      cloudFailed = true;
    } finally {
      if (mounted) setState(() => checkingCloud = false);
    }
  }

  String? watchRoleId;
  Set<String>? plugins;
  void changePlan(VoidCallback change) => setState(change);
  final address = TextEditingController();
  final searchAddress = TextEditingController();
  final model = TextEditingController();
  final secret = TextEditingController();
  final sampleName = TextEditingController();
  final transcript = TextEditingController();

  List<Map> rows(String key) => (data[key] as List?)?.cast<Map>() ?? const [];
  Map? get _videoRow =>
      rows('videos').where((row) => row['id'] == widget.videoId).firstOrNull;

  @override
  void initState() {
    super.initState();
    scope = b.scope;
    if (page == 'profile.lexicon' && b.supports('gameCompanion')) {
      companionLifecycle = AppLifecycleListener(
        onResume: () {
          if (mounted && ModalRoute.of(context)?.isCurrent == true) run('read');
        },
      );
    }
    if (page == 'profile.asr' && !b.supports('profile.videos')) {
      data = {'prepSupported': false};
    } else {
      run('read');
    }
  }

  @override
  void dispose() {
    companionLifecycle?.dispose();
    poll?.cancel();
    if (playingCustom && b.scope == scope) b.playback.stop();
    if (page == 'profile.voice' && b.scope == scope) unawaited(_stopVoice());
    for (final c in [
      address,
      searchAddress,
      model,
      secret,
      sampleName,
      transcript,
    ]) {
      c.dispose();
    }
    super.dispose();
  }

  Future<void> _stopVoice() async {
    try {
      await b.androidCall('hostSettings', {'page': page, 'action': 'stop'});
    } on PlatformException {
      // Engine disposal also releases the player.
    }
  }

  void _pollWhenActive() {
    poll?.cancel();
    // A list refresh may still be in flight when the detail route opens.
    if (_videoDetailOpen) return;
    final active = switch (page) {
      'profile.asr' => data['speechModel']?['downloading'] == true,
      'profile.model' => data['working'] == true,
      'profile.videos' =>
        data['audioModel']?['downloading'] == true ||
            rows('videos').any(
              (v) =>
                  v['active'] == true ||
                  v['analyzing'] == true ||
                  v['prep']?['stage'] != null,
            ),
      'profile.voice' =>
        data['playing'] == true ||
            data['online'] == null ||
            rows('voices').any((v) => v['downloading'] == true),
      _ => false,
    };
    if (active) {
      poll = Timer(const Duration(seconds: 1), () {
        if (mounted) run('read', silent: true);
      });
    }
  }

  Future<void> run(
    String action, {
    _Data args = const {},
    bool silent = false,
  }) async {
    // A silent progress read must not swallow an explicit cancel or retry.
    if (action != 'read' && _videoRefresh != null) {
      if (action == 'cancel' &&
          args['preparing'] == true &&
          mounted &&
          b.scope == scope) {
        b.videos.withdrawPreparation(args['id'], args['jobId']);
      }
      await _videoRefresh!.future;
    }
    if (busy || reading || !mounted || b.scope != scope) return;
    if (b.busy &&
        ['profile.api', 'profile.model'].contains(page) &&
        action != 'read' &&
        action != 'search' &&
        action != 'cancel') {
      setState(() => message = context.tr('请等回复结束后再切换模型'));
      return;
    }
    poll?.cancel();
    reading = true;
    if (silent && page == 'profile.videos') _videoRefresh = Completer<void>();
    if (!silent) {
      setState(() {
        busy = true;
        message = null;
      });
    }
    try {
      if (page == 'profile.model' && b.supports('hostPreferences')) {
        if (action == 'useLocal') {
          await b.configure({'engine': 'local'});
          action = 'read';
        } else if (action == 'import') {
          await b.account(
            args['vision'] == true ? 'installVision' : 'installModel',
            modelId: args['id'] as String,
          );
          action = 'read';
        } else if (action == 'installModel' || action == 'installVision') {
          await b.account(action);
          action = 'read';
        }
      }
      if (action == 'preview') await b.stopVoice();
      if (page == 'profile.voice' && playingCustom && action != 'read') {
        b.playback.stop();
      }
      if (!mounted || scope != b.scope) return;
      final result = page == 'profile.videos'
          ? await _videoAction(action, args, silent: silent)
          : await b.androidCall('hostSettings', {
              'page': page == 'profile.asr' ? 'profile.videos' : page,
              'action': action,
              ...args,
            });
      if (!mounted || scope != b.scope) return;
      if (action == 'inspect') {
        await _showPlaybackInfo(result['query'] as String);
        return;
      }
      final weightFinished =
          page == 'profile.model' &&
          ((data['working'] == true && data['operation'] != 'benchmark') ||
              action == 'download' ||
              action == 'import' ||
              action == 'delete') &&
          result['working'] != true;
      if (page == 'profile.voice' &&
          const {'select', 'cloud', 'import'}.contains(action) &&
          result['error'] == null) {
        final config = b.speech.active(SpeechKind.tts);
        if (config != null) {
          await b.saveSpeech(SpeechKind.tts, config, enabled: false);
        }
        if (!mounted || scope != b.scope) return;
      }
      if (page == 'profile.videos' &&
          result['error'] != null &&
          result['videos'] is! List) {
        message = result['error'];
        _pollWhenActive();
        return;
      }
      final previous = widget.videoId == null ? null : _videoRow;
      data = result;
      // The checkpoint contains only unfinished producers. Reset once upon
      // interruption so a later refresh does not discard manual edits.
      if (previous != null &&
          data['mediaVersion'] == 2 &&
          (action == 'analyze' ||
              previous['active'] == true ||
              previous['analyzing'] == true ||
              previous['prep']?['stage'] != null) &&
          _videoRow?['pendingAnalysis'] != null) {
        plugins = null;
      }
      if (!checkedCloud &&
          (page != 'profile.voice' || widget.cloudVoice) &&
          data['cloud'] == true &&
          data['cloudRefresh'] == true) {
        unawaited(refreshCloud());
      }
      if (widget.videoId != null &&
          data['error'] == null &&
          (action == 'delete' || action == 'discard')) {
        Navigator.of(context).pop();
        return;
      }
      final failed = data['error'] as String?;
      if (failed != null) {
        message = failed;
      } else if (data['badRow'] != null) {
        message = context.tr('第 {0} 行格式不正确，请检查后重新导入', [data["badRow"]]);
      } else if (action == 'test') {
        message = data['tested'] == true
            ? context.tr('连接成功')
            : context.tr('无法通过此代理连接 PHub');
      } else if (action == 'save') {
        message = context.tr('设置已保存');
      }
      if (page == 'profile.network' && action != 'test') {
        networkEnabled = data['enabled'] == true;
        address.text = data['address'] ?? '';
      }
      if (page == 'profile.api' && failed == null) {
        if (action == 'read' || action == 'search') {
          searchAddress.text = data['searchAddress'] ?? '';
        }
        if (action == 'search') {
          message = data['searchEnabled'] == true
              ? context.tr('已开启外部搜索')
              : context.tr('已关闭外部搜索');
        }
      }
      if (page == 'profile.api' && action != 'search' && failed == null) {
        address.text = data['address'] ?? '';
        model.text = data['model'] ?? '';
        secret.clear();
      }
      if (action == 'import' && page != 'profile.videos') {
        sampleName.clear();
        transcript.clear();
      }
      if ((weightFinished ||
              (page == 'profile.voice' && action == 'import') ||
              ['select', 'save', 'set', 'clear', 'cloud'].contains(action)) &&
          failed == null) {
        await b.refresh();
      }
      if (mounted && scope == b.scope) _pollWhenActive();
    } catch (e) {
      if (mounted && scope == b.scope) {
        message = page == 'profile.videos' && e is PlatformException
            ? switch (e.code) {
                'stale_session' => context.tr('播放器状态已更改，请重新操作。'),
                'stale_job' => context.tr('分析任务已结束，请刷新后重试。'),
                'invalid' when action == 'playPrepared' => context.tr(
                  '角色或模型已变更，请重新选择并确认。',
                ),
                _ => businessError(e),
              }
            : businessError(e);
        if (page == 'profile.videos') _pollWhenActive();
      }
    } finally {
      reading = false;
      _videoRefresh?.complete();
      _videoRefresh = null;
      if (action == 'inspect' && mounted && scope == b.scope) _pollWhenActive();
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> confirm(
    String title,
    String detail,
    String action, [
    _Data args = const {},
  ]) async {
    if (page == 'profile.videos') poll?.cancel();
    final ok = await showDialog<bool>(
      context: context,
      builder: (c) => AlertDialog(
        title: Text(title),
        scrollable: true,
        content: Text(detail),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(c),
            child: Text(context.tr('取消')),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(c, true),
            child: Text(context.tr('确认')),
          ),
        ],
      ),
    );
    if (mounted && ok == true && scope == b.scope) {
      await run(action, args: args);
    } else if (mounted && page == 'profile.videos' && scope == b.scope) {
      _pollWhenActive();
    }
  }

  Widget group(String title, List<Widget> children) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      Padding(
        padding: const EdgeInsets.fromLTRB(14, 0, 14, 8),
        child: Text(
          title,
          style: Theme.of(context).textTheme.titleSmall?.copyWith(
            fontWeight: FontWeight.w600,
            color: Theme.of(context).colorScheme.onSurfaceVariant,
          ),
        ),
      ),
      ProfileGroup(children),
    ],
  );

  Widget note(String text) => Padding(
    padding: const EdgeInsets.fromLTRB(16, 10, 16, 12),
    child: Text(text, style: Theme.of(context).textTheme.bodySmall),
  );

  Widget choice(
    String label,
    bool selected,
    VoidCallback? onTap, {
    String? subtitle,
  }) => ListTile(
    selected: selected,
    enabled: onTap != null,
    title: Text(label),
    subtitle: subtitle == null ? null : Text(subtitle),
    trailing: Icon(
      selected ? CupertinoIcons.checkmark_circle_fill : CupertinoIcons.circle,
      color: selected
          ? Theme.of(context).colorScheme.primary
          : Theme.of(context).colorScheme.outline,
    ),
    onTap: onTap,
  );

  Widget field(
    TextEditingController controller,
    String label, {
    String? hint,
    bool hidden = false,
    int? limit,
    bool multiline = false,
  }) => Padding(
    padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
    child: TextField(
      controller: controller,
      enabled: !busy,
      obscureText: hidden,
      autocorrect: false,
      enableSuggestions: !hidden,
      keyboardType: hidden ? TextInputType.visiblePassword : null,
      maxLength: limit,
      maxLines: multiline ? 3 : 1,
      decoration: InputDecoration(labelText: label, hintText: hint),
    ),
  );

  Widget button(String label, VoidCallback? onPressed) => Padding(
    padding: const EdgeInsets.fromLTRB(16, 8, 16, 12),
    child: FilledButton(onPressed: onPressed, child: Text(label)),
  );

  List<Widget> preferences() {
    final appearance = page == 'profile.appearance';
    final values = appearance
        ? {
            'auto': context.tr('跟随系统'),
            'light': context.tr('浅色'),
            'dark': context.tr('深色'),
          }
        : {'': context.tr('跟随系统'), 'zh': '简体中文', 'en': 'English'};
    return [
      group(appearance ? context.tr('深色模式') : context.tr('界面语言'), [
        for (final e in values.entries)
          choice(
            e.value,
            data['value'] == e.key,
            () => run('set', args: {'value': e.key}),
          ),
      ]),
    ];
  }

  List<Widget> network() => [
    group(data['httpOnly'] == true ? 'HTTP' : 'HTTP / SOCKS5', [
      SwitchListTile(
        title: Text(context.tr('使用代理')),
        value: networkEnabled,
        onChanged: (value) => setState(() {
          networkEnabled = value;
          message = null;
        }),
      ),
      note(
        data['httpOnly'] == true
            ? context.tr('保存后应用于登录、聊天和市场下载。仅使用可信代理，代理可看到访问的域名。')
            : context.tr('保存后应用于登录、聊天、市场下载和小程序网络请求。'),
      ),
      if (b.supports('hostPreferences'))
        note(context.tr('关闭后直接连接。开启后留空跟随系统设置，也可以填写代理地址。')),
      field(address, context.tr('代理地址'), hint: '127.0.0.1:7890'),
      if (!b.supports('hostPreferences'))
        note(
          data['system'] == null
              ? context.tr('未检测到系统代理，请填写主机和端口。')
              : context.tr('留空使用系统代理 {0}', [data["system"]]),
        ),
      if (data['enabled'] == true && data['available'] != true)
        note(context.tr('当前代理不可用，请更正地址或关闭代理。')),
      button(
        context.tr('保存设置'),
        () => run(
          'save',
          args: {'address': address.text.trim(), 'enabled': networkEnabled},
        ),
      ),
      if (data['canTest'] == true)
        TextButton(
          onPressed: () => run('test', args: {'address': address.text.trim()}),
          child: Text(context.tr('测试连接')),
        )
      else
        note(context.tr('未配置用于测试连接的服务器。')),
    ]),
  ];

  Future<void> saveSearch(bool enabled) => run(
    'search',
    args: {
      'searchAddress': enabled
          ? searchAddress.text.trim()
          : data['searchAddress'] ?? '',
      'searchEnabled': enabled,
    },
  );

  List<Widget> api() => [
    if (data['searchAvailable'] == true)
      group(context.tr('外部搜索 · SearXNG'), [
        SwitchListTile(
          title: Text(context.tr('允许所有 Agent 搜索')),
          value: data['searchEnabled'] == true,
          onChanged: busy ? null : saveSearch,
        ),
        note(
          context.tr(
            '输入“搜索 + 关键词”可在聊天时查询。开启后，备课、陪看和游戏还会用视频或应用标题查询背景。关键词会发给该服务，摘要会交给当前模型。',
          ),
        ),
        field(
          searchAddress,
          context.tr('SearXNG 地址'),
          hint: 'https://search.example.com',
        ),
        note(context.tr('请使用支持 JSON 的 HTTPS 服务。开关只影响当前账号和设备。')),
        button(
          data['searchEnabled'] == true
              ? context.tr('更新搜索地址')
              : context.tr('保存并开启搜索'),
          () => saveSearch(true),
        ),
      ]),
    group(
      data['enabled'] == true
          ? context.tr('正在使用自定义 API')
          : context.tr('兼容 Chat Completions 的服务'),
      [
        note(context.tr('保存并启用后，对话内容和角色提示词将发送至指定服务。API 密钥按账号加密保存在此设备上。')),
        if (data['legacy'] == true)
          note(context.tr('检测到旧版共用的 API 配置。原配置仍保留，请在当前账号下重新填写地址和密钥。')),
        field(
          address,
          context.tr('HTTPS 服务地址'),
          hint: 'https://example.com/v1',
        ),
        field(model, context.tr('模型 ID')),
        field(
          secret,
          data['address'] == null ? 'API Key' : context.tr('API Key（地址不变可留空）'),
          hidden: true,
        ),
        button(
          context.tr('保存并使用'),
          () => run(
            'save',
            args: {
              'address': address.text,
              'model': model.text,
              'secret': secret.text,
            },
          ),
        ),
        if (data['address'] != null)
          TextButton(
            onPressed: () => confirm(
              context.tr('清除配置'),
              context.tr('将删除当前账号的自定义服务地址、模型和密钥。'),
              'clear',
            ),
            child: Text(context.tr('清除配置')),
          ),
      ],
    ),
  ];

  List<Widget> storage() => [
    group(
      data['previewOnly'] == true ? context.tr('角色预览缓存') : context.tr('媒体缓存'),
      [
        for (final entry in {
          'IMAGES': context.tr('图片'),
          'FILES': context.tr('其他媒体'),
          'STREAM': context.tr('音视频分片'),
          'ALL': context.tr('全部缓存'),
        }.entries)
          if (data['previewOnly'] != true || entry.key == 'IMAGES')
            ListTile(
              title: Text(entry.value),
              subtitle: Text(_size(data[entry.key] ?? 0)),
              trailing: TextButton(
                onPressed: (data[entry.key] ?? 0) > 0
                    ? () => confirm(
                        context.tr('清除{0}', [entry.value]),
                        data['previewOnly'] == true
                            ? context.tr('仅清除当前账号的角色预览图片缓存，保留已安装的头像、原声和聊天记录。')
                            : context.tr('将影响本设备所有账号的媒体缓存，保留应用和聊天记录。'),
                        'clear',
                        {'id': entry.key},
                      )
                    : null,
                child: Text(context.tr('清除')),
              ),
            ),
      ],
    ),
  ];

  Widget companionSettings() {
    final allowed = data['companionAllowed'] as bool?;
    final roleIds = data['companionRoleIds'] as List?;
    final roles = b.roles
        .where((r) => roleIds == null || roleIds.contains(r.id))
        .toList();
    final engine = switch (b.engine) {
      'cloud' => context.tr('PHub 云端'),
      'custom' => context.tr('自定义 API'),
      _ => context.tr('本地模型'),
    };
    final defaults = data['companionDefault'] == true;
    final apps = <Map>[
      if (defaults || !data.containsKey('companionApps'))
        {
          'roleId': data['companionRole'],
          if (defaults) 'title': context.tr('默认陪玩角色'),
        },
      ...rows('companionApps'),
    ];
    return group(context.tr('游戏陪玩'), [
      if (allowed != null)
        SwitchListTile(
          key: const ValueKey('companion-access'),
          title: Text(context.tr('允许游戏请求陪玩和代玩')),
          subtitle: Text(
            context.tr('开启后仍需在游戏内确认。关闭会撤销当前陪玩和代玩授权，不影响独立多角色对局和 AI 工具。'),
          ),
          value: allowed,
          onChanged: busy
              ? null
              : (value) => run('setCompanionAllowed', args: {'allowed': value}),
        ),
      if (b.supports('profile.model'))
        ListTile(
          title: Text(context.tr('与角色聊天共用模型')),
          subtitle: Text(
            [
              engine,
              if (b.model.isNotEmpty && b.model != engine) b.model,
            ].join(' · '),
          ),
          trailing: const Icon(CupertinoIcons.chevron_forward),
          onTap: busy
              ? null
              : () async {
                  if (widget.origin == 'profile.model') {
                    Navigator.of(context).pop();
                    return;
                  }
                  await openAndroidSettings(context, b, 'profile.model');
                  if (mounted && scope == b.scope) await run('read');
                },
        ),
      if (roles.isNotEmpty)
        for (final app in apps)
          Padding(
            padding: const EdgeInsets.all(16),
            child: DropdownButtonFormField<String>(
              icon: const Icon(CupertinoIcons.chevron_down, size: 18),
              key: ValueKey((app['entryId'], app['roleId'], message)),
              initialValue:
                  (defaults && app['entryId'] != null && app['roleId'] == '') ||
                      roles.any((role) => role.id == app['roleId'])
                  ? app['roleId']
                  : null,
              hint: Text(context.tr('选择角色')),
              isExpanded: true,
              decoration: InputDecoration(
                labelText: app['title'] as String? ?? context.tr('陪玩角色'),
                helperText: context.tr('下次在游戏中开启陪玩时生效。只向模型提供角色设定和本局事件。'),
                helperMaxLines: 3,
              ),
              items: [
                if (defaults && app['entryId'] != null)
                  DropdownMenuItem(
                    value: '',
                    child: Text(context.tr('跟随默认角色')),
                  ),
                for (final role in roles)
                  DropdownMenuItem(
                    value: role.id,
                    child: Text(role.name, overflow: TextOverflow.ellipsis),
                  ),
              ],
              onChanged: busy
                  ? null
                  : (id) {
                      if (id != null && id != app['roleId']) {
                        run(
                          'selectCompanion',
                          args: {'id': id, 'entryId': ?app['entryId']},
                        );
                      }
                    },
            ),
          ),
    ]);
  }

  List<Widget> lexicon() => [
    if (b.supports('gameCompanion')) companionSettings(),
    group(context.tr('词典设置'), [
      SwitchListTile(
        title: Text(context.tr('启用陪玩词典')),
        subtitle: Text(context.tr('匹配关键词，为对话提供语气示例。')),
        value: data['enabled'] == true,
        onChanged: (v) => run('set', args: {'enabled': v}),
      ),
    ]),
    group(context.tr('自定义词典'), [
      ListTile(
        title: Text(
          data['count'] == 0
              ? context.tr('使用内置词典')
              : context.tr('已导入 {0} 个关键词', [data["count"]]),
        ),
      ),
      if (b.supports('hostPreferences') && b.cloudReady)
        note(context.tr('使用云端模型时，匹配到的例句会随当前对话发送给模型。')),
      note(context.tr('导入 UTF-8 CSV 文件，每行填写关键词和回复，用逗号分隔。文件大小上限为 2 MB。')),
      button(
        data['count'] == 0 ? context.tr('导入词典') : context.tr('替换词典'),
        () => run('import'),
      ),
      if ((data['count'] ?? 0) > 0)
        TextButton(
          onPressed: () => confirm(
            context.tr('移除词典'),
            context.tr('移除自定义词典后将使用内置词典。'),
            'remove',
          ),
          child: Text(context.tr('移除自定义词典')),
        ),
    ]),
  ];

  @override
  Widget build(BuildContext context) {
    final contents = data.isEmpty || scope != b.scope
        ? <Widget>[]
        : switch (page) {
            'profile.appearance' || 'profile.language' => preferences(),
            'profile.network' => network(),
            'profile.api' => api(),
            'profile.lexicon' => lexicon(),
            'profile.storage' => storage(),
            'profile.model' => models(),
            'profile.asr' => [
              group(context.tr('音频转文字'), [
                for (final language in ['zh-Hans', 'en'])
                  ListTile(
                    leading: Icon(
                      b.speech.language == language &&
                              b.speech.active(SpeechKind.asr) == null
                          ? CupertinoIcons.checkmark_circle_fill
                          : CupertinoIcons.mic,
                    ),
                    title: Text(
                      language == 'en' ? 'TinyASR · English' : 'TinyASR · 中文',
                    ),
                    subtitle: Text(context.tr('内置 · 离线识别 · 16 位 PCM WAV')),
                    trailing: tinyBusy
                        ? const SizedBox.square(
                            dimension: 20,
                            child: CircularProgressIndicator(strokeWidth: 2),
                          )
                        : TextButton(
                            onPressed: () => tinyAction(
                              language,

                              b.speech.language == language &&
                                  b.speech.active(SpeechKind.asr) == null,
                            ),
                            child: Text(
                              context.tr(
                                b.speech.language == language &&
                                        b.speech.active(SpeechKind.asr) == null
                                    ? '测试识别'
                                    : '使用',
                              ),
                            ),
                          ),
                  ),
                if (tinyResult != null)
                  Padding(
                    padding: const EdgeInsets.all(16),
                    child: SelectableText(tinyResult!),
                  ),
              ]),
              customSpeech(SpeechKind.asr),
              if (b.supports('profile.videos'))
                group(context.tr('视频陪看'), [
                  ListTile(title: Text(context.tr('备课使用上方选中的识别模型'))),
                  if (b.supports('profile.videos'))
                    ListTile(
                      title: Text(context.tr('下载与分析')),
                      trailing: const Icon(CupertinoIcons.chevron_forward),
                      onTap: () async {
                        await openAndroidSettings(context, b, 'profile.videos');
                        if (mounted) await run('read');
                      },
                    ),
                ]),
            ],
            'profile.voice' => voices(),
            'profile.videos' => videos(),
            _ => throw StateError(page),
          };
    return Scaffold(
      appBar: HostAppBar(
        title: Text(
          widget.cloudVoice
              ? context.tr('PHub 云端')
              : widget.videoId == null
              ? context.tr(_titles[page]!)
              : context.tr('视频详情'),
        ),
      ),
      body: Semantics(
        identifier: page,
        child: SafeArea(
          bottom: false,
          child: Align(
            alignment: Alignment.topCenter,
            child: ConstrainedBox(
              constraints: profileWidth,
              child: Column(
                children: [
                  if (busy) const LinearProgressIndicator(),
                  if (message != null)
                    ListTile(
                      title: Text(context.tr(message!)),
                      trailing: data.isEmpty
                          ? TextButton(
                              onPressed: busy ? null : () => run('read'),
                              child: Text(context.tr('重试')),
                            )
                          : IconButton(
                              tooltip: context.tr('关闭提示'),
                              onPressed: () => setState(() => message = null),
                              icon: const Icon(CupertinoIcons.xmark),
                            ),
                    ),
                  Expanded(
                    child: AbsorbPointer(
                      absorbing: busy,
                      child: ListView(
                        padding: profileScrollInsets(context),
                        children: contents,
                      ),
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
