import 'dart:typed_data';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';

import '../palette.dart';
import '../services/business.dart';
import '../services/speech_api.dart';
import '../strings.dart';
import '../widgets/host_glass.dart';
import 'android_settings.dart';
import 'profile_route.dart';
import 'proxy_page.dart';
import 'theme_page.dart';

class ProfilePage extends StatefulWidget {
  const ProfilePage({
    super.key,
    required this.business,
    required this.store,
    this.active = true,
    this.resumeRevision = 0,
  });

  final Business business;
  final bool active;
  final int resumeRevision;
  final Future<void> Function(bool downloads) store;

  @override
  State<ProfilePage> createState() => _ProfilePageState();
}

class _ProfilePageState extends State<ProfilePage> {
  Business get b => widget.business;
  bool working = false;
  Map<String, dynamic> summary = const {};
  String? balance;
  late (String, bool) identityKey;
  int request = 0;
  bool navigating = false;

  @override
  void initState() {
    super.initState();
    identityKey = (b.scope, b.signedIn);
    refreshSummary();
  }

  @override
  void didUpdateWidget(ProfilePage oldWidget) {
    super.didUpdateWidget(oldWidget);
    final key = (b.scope, b.signedIn);
    if (identityKey == key) {
      if (widget.active &&
          (!oldWidget.active ||
              oldWidget.resumeRevision != widget.resumeRevision)) {
        refreshSummary();
      }
      return;
    }
    identityKey = key;
    request++;
    summary = const {};
    balance = null;
    refreshSummary();
  }

  Future<void> refreshSummary() async {
    final cached = b.supports('profileCache');
    if (!b.signedIn || (!cached && !b.supports('accountPages'))) return;
    final owner = b.scope;
    final ticket = ++request;
    for (final action in [if (cached) 'cached', 'read']) {
      for (final page in ['profile.redeem', if (cached) 'profile.profile']) {
        if (!mounted || owner != b.scope || ticket != request) return;
        if (!b.supports(page)) continue;
        try {
          final result = await b.androidCall('hostAccount', {
            'page': page,
            'action': action,
          });
          if (!mounted || owner != b.scope || ticket != request) return;
          if (result.isNotEmpty) {
            setState(() {
              if (page == 'profile.profile') {
                summary = result;
              } else {
                final value = result['balance']?.toString().trim();
                if (value != null && value.isNotEmpty) {
                  // The host returns grouped zh/en credits. Never round up spendable points.
                  balance = value.split('.').first;
                }
              }
            });
          }
        } catch (_) {
          // The detail route provides retry and error handling. Keep the last snapshot here.
        }
      }
    }
  }

  Future<void> act(
    Future<void> Function() action, {
    bool navigation = false,
  }) async {
    if (working || navigating) return;
    if (navigation) {
      navigating = true;
    } else {
      setState(() => working = true);
    }
    try {
      await action();
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(
          context,
        ).showSnackBar(SnackBar(content: Text(context.tr(businessError(e)))));
      }
    } finally {
      navigating = false;
      if (mounted && !navigation) setState(() => working = false);
    }
  }

  Future<void> login() async {
    if (!b.signedIn) return act(() => b.account('login'), navigation: true);
    final owner = b.scope;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(context.tr('退出当前账号？')),
        content: Text(context.tr('当前回复将停止，聊天记录保留在此设备的原账号中。')),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: Text(context.tr('取消')),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: Text(context.tr('退出')),
          ),
        ],
      ),
    );
    if (!mounted || confirmed != true || owner != b.scope || !b.signedIn) {
      return;
    }
    await act(() => b.account('logout'));
  }

  Future<void> chooseModel() async {
    final owner = b.scope;
    final selected = await showDialog<String>(
      context: context,
      builder: (context) => SimpleDialog(
        title: Text(context.tr('对话模型')),
        children: [
          for (final engine in ['local', 'cloud'])
            ListTile(
              leading: Icon(
                engine == 'local' ? CupertinoIcons.cube : CupertinoIcons.cloud,
              ),
              title: Text(
                engine == 'local' ? context.tr('本地模型') : context.tr('PHub 云端'),
              ),
              subtitle: Text(
                engine == 'local'
                    ? (b.localReady
                          ? context.tr('在设备上推理')
                          : context.tr('本地模型未就绪'))
                    : (b.cloudReady
                          ? context.tr('发送对话上下文到云端')
                          : context.tr('云端服务未就绪')),
              ),
              enabled: engine == 'local' ? b.localReady : b.cloudReady,
              trailing: engine == b.engine
                  ? Icon(CupertinoIcons.checkmark)
                  : null,
              onTap: () => Navigator.pop(context, engine),
            ),
          if (b.customReady)
            ListTile(
              leading: Icon(CupertinoIcons.link),
              title: Text(context.tr('自定义 API')),
              subtitle: Text(context.tr('发送对话上下文和角色提示词到已配置的服务')),
              trailing: b.engine == 'custom'
                  ? Icon(CupertinoIcons.checkmark)
                  : null,
              onTap: () => Navigator.pop(context, 'custom'),
            ),
          if ((!b.localReady && b.supports('modelInstall')) ||
              b.supports('qwenInstall'))
            SimpleDialogOption(
              onPressed: () => Navigator.pop(context, 'install'),
              child: Text(
                b.supports('qwenInstall')
                    ? context.tr('安装 Qwen 图片对话模型')
                    : context.tr('安装本地模型'),
              ),
            ),
          if (b.supports('visionInstall'))
            SimpleDialogOption(
              onPressed: () => Navigator.pop(context, 'vision'),
              child: Text(context.tr('安装视觉投影文件')),
            ),
        ],
      ),
    );
    if (!mounted || owner != b.scope || selected == null) return;
    if (selected == 'vision') {
      await act(() => b.account('installVision'));
    } else if (selected == 'install') {
      await act(() => b.account('installModel'));
    } else if (selected != b.engine) {
      await act(() => b.configure({'engine': selected}));
    }
  }

  Widget identity() {
    final palette = Theme.of(context).colorScheme;
    final account = b.supports('profile.account');
    final canSignIn = b.signedIn ? !account : b.supports('login');
    final photo = summary['preview'] as Uint8List?;
    final display = (summary['name'] as String?)?.trim() ?? '';
    final name = display.isNotEmpty
        ? display
        : b.name.trim().isEmpty
        ? (b.signedIn ? context.tr('PHub 用户') : context.tr('访客'))
        : !b.signedIn && const {'访客', 'Guest'}.contains(b.name.trim())
        ? context.tr('访客')
        : b.name.trim();
    return ListTile(
      minTileHeight: 90,
      leading: Container(
        width: 52,
        height: 52,
        alignment: Alignment.center,
        decoration: BoxDecoration(
          shape: BoxShape.circle,
          gradient: LinearGradient(
            begin: Alignment.topLeft,
            end: Alignment.bottomRight,
            colors: [palette.primary.withValues(alpha: .85), palette.primary],
          ),
        ),
        child: photo != null
            ? ClipOval(
                child: Image.memory(
                  photo,
                  width: 52,
                  height: 52,
                  fit: BoxFit.cover,
                ),
              )
            : ExcludeSemantics(
                child: Text(
                  b.signedIn ? name.characters.first : 'P',
                  textScaler: TextScaler.noScaling,
                  style: TextStyle(
                    color: palette.onPrimary,
                    fontSize: 23,
                    fontWeight: FontWeight.w600,
                  ),
                ),
              ),
      ),
      title: Text(
        name,
        style: TextStyle(fontWeight: FontWeight.w700),
        maxLines: 1,
        overflow: TextOverflow.ellipsis,
      ),
      subtitle: Text(
        b.signedIn && b.supports('profile.redeem')
            ? context.tr('积分余额 {0}', [balance ?? '—'])
            : account
            ? context.tr('账号管理')
            : b.signedIn
            ? context.tr('已登录')
            : context.tr('本机使用'),
      ),
      trailing: canSignIn
          ? TextButton(
              onPressed: working ? null : login,
              child: Text(b.signedIn ? context.tr('退出') : context.tr('登录')),
            )
          : account
          ? Icon(CupertinoIcons.chevron_forward)
          : null,
      onTap: account && !working ? () => openPage('profile.account') : null,
    );
  }

  Widget group(List<Widget> items) => ProfileGroup(items, leadingIcons: true);

  Widget badge(IconData icon, Color tint) => DecoratedBox(
    decoration: BoxDecoration(
      color: tint.withValues(alpha: .12),
      borderRadius: BorderRadius.circular(11),
    ),
    child: Padding(
      padding: const EdgeInsets.all(7),
      child: Icon(icon, color: tint, size: 21),
    ),
  );

  Widget tile(
    String title,
    IconData icon,
    Color tint,
    VoidCallback? action, {
    String? detail,
  }) => ListTile(
    minTileHeight: 60,
    leading: badge(icon, tint),
    title: Text(title),
    subtitle: detail == null || detail.isEmpty
        ? null
        : Text(
            detail,
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
            style: TextStyle(
              color: Theme.of(context).colorScheme.onSurfaceVariant,
            ),
          ),
    trailing: action == null
        ? null
        : Icon(
            CupertinoIcons.chevron_forward,
            color: Theme.of(context).colorScheme.onSurfaceVariant,
          ),
    onTap: working ? null : action,
  );

  Widget? native(
    String page,
    String title,
    IconData icon,
    Color tint, [
    String? detail,
  ]) {
    if (!b.supports(page)) return null;
    final value =
        (page == 'profile.voice'
            ? b.speech.active(SpeechKind.tts)?.label
            : null) ??
        b.profileDetails[page] ??
        switch (page) {
          _
              when !b.supports('hostPreferences') &&
                  !b.supports('flutterPages') =>
            detail,
          'profile.appearance' =>
            {
                  'dark': context.tr('深色'),
                  'light': context.tr('浅色'),
                }[b.appearance] ??
                context.tr('跟随系统'),
          'profile.language' =>
            {'zh': '简体中文', 'en': 'English'}[b.language] ?? context.tr('跟随系统'),
          _ => detail,
        };
    return tile(title, icon, tint, () => openPage(page), detail: value);
  }

  Future<void> openPage(String page) => act(() async {
    final owner = b.scope;
    final revision = b.accountRevision;
    await b.openNativePage(page);
    if (mounted &&
        owner == b.scope &&
        revision != b.accountRevision &&
        const {
          'profile.account',
          'profile.profile',
          'profile.redeem',
        }.contains(page)) {
      refreshSummary();
    }
  }, navigation: true);

  Future<void> openProxy() => pushProfilePage<bool>(
    context,
    'profile.network',
    (_) => const ProxyPage(),
  );

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final hasModels = b.supports('profile.model');
    final canChoose =
        b.localReady ||
        b.cloudReady ||
        b.customReady ||
        b.supports('modelInstall') ||
        b.supports('qwenInstall');
    return Align(
      alignment: Alignment.topCenter,
      child: ConstrainedBox(
        constraints: profileWidth,
        child: RefreshIndicator(
          onRefresh: refreshSummary,
          child: ListView(
            physics: const AlwaysScrollableScrollPhysics(),
            padding: homeInsets(context),
            children: [
              Text(
                context.tr('我的'),
                style: TextStyle(
                  fontSize: 28,
                  fontWeight: FontWeight.w700,
                  color: colors.onSurface,
                ),
              ),
              const SizedBox(height: 18),
              group([
                identity(),
                if (b.signedIn && !b.supports('profile.account')) ...[
                  ?native(
                    'profile.profile',
                    context.tr('编辑资料'),
                    CupertinoIcons.square_pencil,
                    colors.primary,
                  ),
                  ?native(
                    'profile.redeem',
                    context.tr('兑换码充值'),
                    CupertinoIcons.gift,
                    colors.primary,
                  ),
                ],
              ]),
              if (working) const LinearProgressIndicator(),
              group([
                ?native(
                  'profile.appearance',
                  context.tr('外观'),
                  CupertinoIcons.sun_max,
                  colors.primary,
                  context.tr('深色模式'),
                ),
                ?native(
                  'profile.language',
                  context.tr('语言'),
                  CupertinoIcons.globe,
                  colors.primary,
                ),
                if (PaletteScope.maybeOf(context) case final palette?)
                  tile(
                    context.tr('主题'),
                    CupertinoIcons.color_filter,
                    colors.primary,
                    () => act(
                      () => pushProfilePage<void>(
                        context,
                        'profile.theme',
                        (_) => const ThemePage(),
                      ),
                      navigation: true,
                    ),
                    detail: context.tr(palette.current.label),
                  ),
              ]),
              group([
                ?native(
                  'profile.model',
                  context.tr('对话模型'),
                  CupertinoIcons.slider_horizontal_3,
                  colors.primary,
                  b.model,
                ),
                ?native(
                  'profile.voice',
                  context.tr('语音模型'),
                  CupertinoIcons.waveform,
                  colors.primary,
                ),
                tile(
                  context.tr('语音识别模型'),
                  CupertinoIcons.mic,
                  colors.primary,
                  () =>
                      act(() => openAndroidSettings(context, b, 'profile.asr')),
                  detail:
                      b.speech.active(SpeechKind.asr)?.label ??
                      (b.speech.language == 'en'
                          ? 'TinyASR · English'
                          : 'TinyASR · 中文'),
                ),
                if (!hasModels)
                  tile(
                    context.tr('对话模型'),
                    CupertinoIcons.cube,
                    colors.primary,
                    canChoose ? chooseModel : null,
                    detail: b.model,
                  ),
              ]),
              group([
                ?native(
                  'profile.lexicon',
                  context.tr('陪玩词典'),
                  CupertinoIcons.book,
                  colors.primary,
                  b.supports('gameCompanion') ? context.tr('陪玩授权、角色和模型') : null,
                ),
                ?native(
                  'profile.videos',
                  context.tr('下载与分析'),
                  CupertinoIcons.play_circle,
                  colors.primary,
                  b.supports('flutterPages')
                      ? context.tr('离线播放、陪看备课与声音分析')
                      : context.tr('视频下载、离线播放与本地分析'),
                ),
              ]),
              group([
                ?native(
                  'profile.storage',
                  context.tr('数据与缓存'),
                  CupertinoIcons.archivebox,
                  colors.primary,
                ),
                if (b.supports('profile.network'))
                  ?native(
                    'profile.network',
                    context.tr('应用代理'),
                    CupertinoIcons.arrow_right_arrow_left,
                    colors.primary,
                  )
                else if (ProxySettings.supported)
                  tile(
                    context.tr('应用代理'),
                    CupertinoIcons.arrow_right_arrow_left,
                    colors.primary,
                    openProxy,
                  ),
                ?native(
                  'apps.scan',
                  context.tr('扫一扫'),
                  CupertinoIcons.qrcode_viewfinder,
                  colors.primary,
                ),
                if (!b.supports('profile.account'))
                  ?native(
                    'settings',
                    context.tr('更多设置'),
                    CupertinoIcons.gear_alt,
                    colors.primary,
                  ),
              ]),
              if (b.appVersion.isNotEmpty)
                Text(
                  'PHub  ·  ${b.appVersion}',
                  textAlign: TextAlign.center,
                  style: TextStyle(
                    color: colors.onSurfaceVariant,
                    fontSize: 13,
                  ),
                ),
            ],
          ),
        ),
      ),
    );
  }
}
