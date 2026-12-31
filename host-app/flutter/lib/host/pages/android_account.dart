import '../strings.dart';
import '../widgets/host_glass.dart';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';

import '../services/account_policy.dart';
import '../services/business.dart';
import 'profile_route.dart';

const _titles = {
  'login': '登录 PHub',
  'profile.account': '账号管理',
  'profile.profile': '编辑资料',
  'profile.redeem': '兑换码充值',
  'profile.auth': '应用授权管理',
};

Future<void> openAndroidAccount(
  BuildContext context,
  Business b,
  String page, {
  bool resumeScan = false,
  bool resumeMarket = false,
}) async {
  if (!_titles.containsKey(page) || !b.supports(page)) {
    throw PlatformException(code: 'unavailable');
  }
  if (page == 'login') {
    final owner = b.scope;
    await b.cancel();
    if (!context.mounted || owner != b.scope || b.signedIn) return;
  }
  await pushProfilePage<void>(
    context,
    page,
    (_) => _AccountPage(b, page, resumeScan, resumeMarket),
  );
}

class _AccountPage extends StatefulWidget {
  const _AccountPage(
    this.business,
    this.page,
    this.resumeScan,
    this.resumeMarket,
  );
  final bool resumeScan, resumeMarket;
  final Business business;
  final String page;

  @override
  State<_AccountPage> createState() => _AccountPageState();
}

class _AccountPageState extends State<_AccountPage> {
  Business get b => widget.business;
  late final String owner;
  Map<String, dynamic>? data;
  String? message;
  bool initialRead = true;
  bool busy = false;
  bool failed = false;
  bool conflict = false;
  bool get current => mounted && owner == b.scope;
  final email = TextEditingController();
  final password = TextEditingController();
  final code = TextEditingController();
  final name = TextEditingController();
  final bio = TextEditingController();
  bool reveal = false;
  String mode = 'password';
  bool removePhoto = false;
  String? selection;
  Uint8List? preview;

  @override
  void initState() {
    super.initState();
    owner = b.scope;
    load();
  }

  @override
  void dispose() {
    for (final field in [email, password, name, bio, code]) {
      field.dispose();
    }
    super.dispose();
  }

  Future<Map<String, dynamic>> call(
    String action, [
    Map<String, Object?> fields = const {},
  ]) {
    if (!current) throw PlatformException(code: 'account_changed');
    return b.androidCall('hostAccount', {
      'page': widget.page,
      'action': action,
      ...fields,
    });
  }

  Future<void> run(
    Future<void> Function() job, {
    bool redeeming = false,
  }) async {
    if (!current || busy) return;
    setState(() {
      busy = true;
      failed = false;
      message = null;
    });
    try {
      await job();
    } catch (error) {
      if (!current) return;
      final reason = error is PlatformException ? error.code : '';
      if (reason == 'cancelled') return;
      failed = true;
      if (reason == 'profile_conflict') conflict = true;
      message = switch (reason) {
        'auth_rejected' when mode == 'signup' => '注册未完成，请检查邮箱和密码，或联系管理员。',
        'auth_rejected' when mode == 'recover' => '无法发送重置邮件，请稍后再试。',
        'auth_rejected' => '无法登录，请检查邮箱和密码并确认已验证邮箱。',
        'rate_limited' => '请求过于频繁，请稍后再试。',
        'google_unavailable' => '请检查 Google Play 服务，或使用邮箱登录。',
        'invalid_image' => '无法读取照片，请重新选择。',
        'profile_conflict' => '资料已在其他设备上修改，请重新加载后再编辑。',
        'invalid_code' => '兑换码无效或已使用。',
        _ when redeeming => '暂时无法确认兑换结果，请刷新余额后再试。',
        _ => businessError(error),
      };
    } finally {
      if (current) setState(() => busy = false);
    }
  }

  void useData(Map<String, dynamic> result) {
    data = result;
    if (widget.page == 'profile.profile') {
      name.text = result['name'] as String? ?? '';
      bio.text = result['bio'] as String? ?? '';
      preview = result['preview'] as Uint8List?;
      conflict = false;
      selection = null;
      removePhoto = false;
    }
  }

  Future<void> load() => run(() async {
    if (data == null &&
        b.supports('profileCache') &&
        const {'profile.profile', 'profile.redeem'}.contains(widget.page)) {
      try {
        final cached = await call('cached');
        if (!current) return;
        if (cached.isNotEmpty) {
          setState(() => useData({...cached, 'stale': true}));
        }
      } on PlatformException {
        // A missing or damaged snapshot should not block the live read.
        if (!current) return;
      }
    }
    final result = await call('read');
    if (!current) return;
    // Keep a draft and its original revision together for conflict detection.
    if (initialRead &&
        data != null &&
        widget.page == 'profile.profile' &&
        profileChanged) {
      return;
    }
    useData(result);
  }).whenComplete(() => initialRead = false);

  Future<void> open(String page) async {
    if (!current || busy) return;
    await openAndroidAccount(context, b, page);
    if (current && page == 'login') {
      await b.refresh();
      if (current) await load();
    }
  }

  Future<void> logout() async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(context.tr('退出当前账号？')),
        content: Text(context.tr('当前回复将停止，聊天记录、下载内容和蓝牙设备保留在此设备的原账号中。')),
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
    if (!current || !b.signedIn || confirmed != true) return;
    await run(() async {
      await b.account('logout');
      if (mounted && current) Navigator.pop(context);
    });
  }

  List<Widget> account() {
    final signedIn = data!['signedIn'] == true && b.signedIn;
    final configured = data!['configured'] == true;
    return [
      ListTile(
        leading: CircleAvatar(
          child: Text(
            signedIn && b.name.isNotEmpty ? b.name.characters.first : 'P',
          ),
        ),
        title: Text(signedIn ? b.name : context.tr('访客')),
        subtitle: Text(signedIn ? data!['email'] as String : context.tr('未登录')),
      ),
      if (!configured) Text(context.tr('当前安装包未配置账号服务，可继续使用访客功能。')),
      if (!signedIn && configured && b.supports('login'))
        FilledButton(
          onPressed: busy ? null : () => open('login'),
          child: Text(context.tr('登录')),
        ),
      if (signedIn) ...[
        for (final page in [
          'profile.profile',
          'profile.redeem',
          'profile.auth',
        ])
          if (b.supports(page))
            ListTile(
              leading: Icon(switch (page) {
                'profile.profile' => CupertinoIcons.person,
                'profile.auth' => CupertinoIcons.lock_shield,
                _ => CupertinoIcons.gift,
              }),
              title: Text(context.tr(_titles[page]!)),
              trailing: const Icon(CupertinoIcons.chevron_forward),
              onTap: busy ? null : () => open(page),
            ),
        const SizedBox(height: 16),
        OutlinedButton(
          style: OutlinedButton.styleFrom(
            foregroundColor: Theme.of(context).colorScheme.error,
          ),
          onPressed: busy ? null : logout,
          child: Text(context.tr('退出登录')),
        ),
      ],
    ];
  }

  String permissionLabel(String name) => context.tr(switch (name) {
    'auth_base' => '仅此应用可用的账号标识',
    'auth_user' => '头像和昵称',
    'auth_phone' => '已验证的手机号（每次确认）',
    'auth_email' => '邮箱地址',
    'auth_union' => '同一开发者旗下已批准应用的统一账号标识',
    _ => '未知权限',
  });

  Future<void> revoke(Map row, String permission) async {
    if (!current || busy || !b.signedIn) return;
    final all = permission == 'auth_base';
    final approved = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(
          all
              ? context.tr('撤销“{0}”的全部授权？', [row['name']])
              : context.tr('不再向“{0}”分享{1}？', [
                  row['name'],
                  permissionLabel(permission),
                ]),
        ),
        content: Text(context.tr('应用需要重新授权才能继续获取这些信息。已分享的数据由开发者管理。')),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: Text(context.tr('取消')),
          ),
          FilledButton(
            style: FilledButton.styleFrom(
              backgroundColor: Theme.of(context).colorScheme.error,
            ),
            onPressed: () => Navigator.pop(context, true),
            child: Text(context.tr('撤销授权')),
          ),
        ],
      ),
    );
    if (!current || !b.signedIn || approved != true) return;
    await run(() async {
      final updated = await call('revoke', {
        'appId': row['appId'],
        'permission': permission,
      });
      if (current) useData(updated);
    });
  }

  List<Widget> grants() {
    final rows = (data!['grants'] as List).cast<Map>();
    return [
      Row(
        children: [
          Expanded(child: Text(context.tr('管理可访问你 PHub 账号信息的应用和网站。'))),
          IconButton(
            tooltip: context.tr('刷新授权'),
            onPressed: busy ? null : load,
            icon: const Icon(CupertinoIcons.arrow_clockwise),
          ),
        ],
      ),
      if (b.signedIn && b.supports('webMarket'))
        ListTile(
          contentPadding: EdgeInsets.zero,
          leading: const Icon(CupertinoIcons.bag),
          title: Text(context.tr('内嵌应用市场')),
          subtitle: Text(
            context.tr(
              data!['marketLogin'] == false
                  ? '已关闭自动登录，市场将以访客身份打开。'
                  : '打开市场时使用当前账号登录，关闭市场时清除登录会话。',
            ),
          ),
          trailing: data!['marketLogin'] is bool
              ? Switch(
                  value: data!['marketLogin'],
                  onChanged: busy
                      ? null
                      : (enabled) => run(() async {
                          final response = await call('marketLogin', {
                            'enabled': enabled,
                          });
                          if (current) {
                            data!['marketLogin'] = response['marketLogin'];
                          }
                        }),
                )
              : null,
        ),
      if (rows.isEmpty && !b.supports('webMarket'))
        Padding(
          padding: const EdgeInsets.symmetric(vertical: 20),
          child: Text(context.tr('暂无已授权的应用。')),
        ),
      for (final row in rows) ...[
        const Divider(height: 32),
        Text(
          row['name'] as String,
          style: Theme.of(context).textTheme.titleMedium,
        ),
        Text(
          row['appId'] as String,
          style: Theme.of(context).textTheme.bodySmall,
        ),
        for (final permission in (row['granted'] as List).cast<String>())
          ListTile(
            contentPadding: EdgeInsets.zero,
            title: Text(permissionLabel(permission)),
            trailing: permission == 'auth_base'
                ? null
                : Icon(
                    CupertinoIcons.minus_circle,
                    semanticLabel: context.tr('撤销授权'),
                    color: Theme.of(context).colorScheme.error,
                  ),
            onTap: busy || permission == 'auth_base'
                ? null
                : () => revoke(row, permission),
          ),
        OutlinedButton(
          style: OutlinedButton.styleFrom(
            foregroundColor: Theme.of(context).colorScheme.error,
          ),
          onPressed: busy ? null : () => revoke(row, 'auth_base'),
          child: Text(context.tr('撤销全部')),
        ),
      ],
    ];
  }

  void switchMode(String value) {
    setState(() {
      mode = value;
      reveal = false;
      password.clear();
      message = null;
    });
  }

  Future<void> submit({bool google = false}) async {
    if (busy || !current) return;
    final address = email.text.trim();
    if (!google) {
      final validation = !validEmail(address)
          ? context.tr('请输入有效邮箱。')
          : mode != 'recover' && password.text.isEmpty
          ? context.tr('请输入密码。')
          : null;
      if (validation != null) {
        setState(() {
          failed = true;
          message = validation;
        });
        return;
      }
    }
    FocusScope.of(context).unfocus();
    await run(() async {
      final fields = <String, Object?>{
        if (widget.resumeScan && (google || mode == 'password'))
          'resumeScan': true,
        if (widget.resumeMarket && (google || mode == 'password'))
          'resumeMarket': true,
        if (!google) 'email': address,
        if (!google && mode != 'recover') 'password': password.text,
      };
      password.clear();
      reveal = false;
      await call(google ? 'google' : mode, fields);
      if (!mounted || !current) return;
      if (google || mode == 'password') {
        Navigator.pop(context);
        return;
      }
      message = mode == 'recover'
          ? '如果邮箱已注册，请查看重置邮件并按指引修改密码。'
          : '注册请求已提交。如收到验证邮件，请先验证邮箱，再登录。';
      mode = 'password';
    });
  }

  List<Widget> login() => [
    if (widget.resumeScan) Text(context.tr('请使用与二维码匹配的工作台账号登录，验证后将继续打开小程序。')),
    TextField(
      controller: email,
      enabled: !busy,
      autocorrect: false,
      keyboardType: TextInputType.emailAddress,
      textInputAction: mode == 'recover'
          ? TextInputAction.done
          : TextInputAction.next,
      decoration: InputDecoration(
        labelText: context.tr('邮箱'),
        hintText: 'name@example.com',
        prefixIcon: Icon(CupertinoIcons.envelope),
      ),
      onSubmitted: mode == 'recover' ? (_) => submit() : null,
    ),
    if (mode != 'recover') const SizedBox(height: 12),
    if (mode != 'recover')
      // Clearing and disabling the password in one frame can send startEditing
      // to a disabled Cocoa accessibility node. Keep the layout, but expose the
      // field again only when it can actually accept another password.
      ExcludeSemantics(
        excluding: busy,
        child: TextField(
          controller: password,
          enabled: !busy,
          obscureText: !reveal,
          autocorrect: false,
          enableSuggestions: false,
          keyboardType: TextInputType.visiblePassword,
          decoration: InputDecoration(
            labelText: context.tr('密码'),
            prefixIcon: const Icon(CupertinoIcons.lock),
            suffixIcon: IconButton(
              tooltip: reveal ? context.tr('隐藏密码') : context.tr('显示密码'),
              onPressed: busy ? null : () => setState(() => reveal = !reveal),
              icon: Icon(
                reveal ? CupertinoIcons.eye_slash : CupertinoIcons.eye,
              ),
            ),
          ),
          onSubmitted: (_) => submit(),
        ),
      ),
    const SizedBox(height: 18),
    FilledButton(
      onPressed: busy ? null : () => submit(),
      child: Text(switch (mode) {
        'signup' => context.tr('注册'),
        'recover' => context.tr('发送重置邮件'),
        _ => context.tr('登录'),
      }),
    ),
    if (mode == 'password' && data!['google'] == true)
      const SizedBox(height: 12),
    if (mode == 'password' && data!['google'] == true)
      OutlinedButton(
        onPressed: busy ? null : () => submit(google: true),
        child: Text(context.tr('使用 Google 登录')),
      ),
    Wrap(
      alignment: WrapAlignment.spaceBetween,
      children: [
        if (mode == 'password') ...[
          TextButton(
            onPressed: busy ? null : () => switchMode('signup'),
            child: Text(context.tr('注册账号')),
          ),
          TextButton(
            onPressed: busy ? null : () => switchMode('recover'),
            child: Text(context.tr('忘记密码？')),
          ),
        ] else
          TextButton(
            onPressed: busy ? null : () => switchMode('password'),
            child: Text(context.tr('返回登录')),
          ),
      ],
    ),
  ];

  Future<void> pickPhoto() => run(() async {
    final result = await call('pick');
    if (!current) return;
    preview = result['preview'] as Uint8List;
    selection = result['selection'] as String;
    removePhoto = false;
  });

  Future<void> save() => run(() async {
    final result = await call('save', {
      'name': name.text.trim(),
      'bio': bio.text.trim(),
      'version': data!['version'],
      if (selection != null) 'selection': selection,
      if (removePhoto) 'remove': true,
    });
    if (!current) return;
    useData(result);
    message = '资料已保存。';
  });

  bool get profileChanged =>
      removePhoto ||
      selection != null ||
      name.text.trim() != data!['name'] ||
      bio.text.trim() != data!['bio'];
  List<Widget> profile() {
    final editable = !busy && !conflict;
    return [
      Center(
        child: CircleAvatar(
          radius: 44,
          backgroundImage: preview == null ? null : MemoryImage(preview!),
          child: preview == null
              ? Text(
                  name.text.trim().isEmpty
                      ? 'P'
                      : name.text.trim().characters.first,
                )
              : null,
        ),
      ),
      Wrap(
        alignment: WrapAlignment.center,
        children: [
          if (data!['canPickPhoto'] != false)
            TextButton(
              onPressed: editable ? pickPhoto : null,
              child: Text(context.tr('更换照片')),
            ),
          if ((data!['hasPhoto'] == true || selection != null) && !removePhoto)
            TextButton(
              onPressed: editable
                  ? () => setState(() {
                      selection = null;
                      removePhoto = data!['hasPhoto'] == true;
                      preview = null;
                      message = null;
                    })
                  : null,
              child: Text(context.tr('移除照片')),
            ),
        ],
      ),
      if (removePhoto) Text(context.tr('保存后将移除照片。')),
      TextField(
        controller: name,
        enabled: editable || initialRead,
        maxLength: 40,
        decoration: InputDecoration(labelText: context.tr('昵称')),
        onChanged: (_) => setState(() => message = null),
      ),
      TextField(
        controller: bio,
        enabled: editable || initialRead,
        minLines: 2,
        maxLines: 5,
        maxLength: 200,
        decoration: InputDecoration(labelText: context.tr('个人简介')),
        onChanged: (_) => setState(() => message = null),
      ),
      FilledButton(
        onPressed: profileChanged && editable ? save : null,
        child: Text(context.tr('保存资料')),
      ),
    ];
  }

  Future<void> redeem() => run(() async {
    final result = await call('redeem', {'code': code.text.trim()});
    if (!current) return;
    if (result['redeemed'] != true) {
      throw PlatformException(code: 'invalid_code');
    }
    useData(result);
    code.clear();
    message = '兑换成功。';
  }, redeeming: true);

  List<Widget> credits() => [
    ListTile(
      contentPadding: EdgeInsets.zero,
      title: Text(
        data!['balance'] == null
            ? context.tr('余额暂不可用')
            : context.tr('积分余额  {0}', [data!['balance']]),
      ),
      subtitle: data!['stale'] == true
          ? Text(context.tr('上次保存的余额，请刷新确认。'))
          : null,
      trailing: IconButton(
        tooltip: context.tr('刷新余额'),
        onPressed: busy ? null : load,
        icon: const Icon(CupertinoIcons.arrow_clockwise),
      ),
    ),
    const SizedBox(height: 12),
    TextField(
      controller: code,
      enabled: !busy || initialRead,
      maxLength: 128,
      enableSuggestions: false,
      autocorrect: false,
      decoration: InputDecoration(labelText: context.tr('兑换码')),
      onChanged: (_) => setState(() => message = null),
    ),
    FilledButton(
      onPressed: busy || code.text.trim().isEmpty ? null : redeem,
      child: Text(context.tr('兑换')),
    ),
  ];

  @override
  Widget build(BuildContext context) {
    final title = mode == 'signup'
        ? context.tr('注册账号')
        : mode == 'recover'
        ? context.tr('找回密码')
        : context.tr(_titles[widget.page]!);
    return PopScope(
      canPop: !busy || data == null || initialRead,
      child: Scaffold(
        appBar: HostAppBar(title: Text(title)),
        body: ProfileList(
          children: [
            HostPanel(
              padding: const EdgeInsets.all(20),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  if (data != null)
                    ...switch (widget.page) {
                      'login' => login(),
                      'profile.profile' => profile(),
                      'profile.redeem' => credits(),
                      'profile.auth' => grants(),
                      _ => account(),
                    },
                  if (busy && (data == null || !initialRead))
                    const LinearProgressIndicator(),
                  if (message != null)
                    Padding(
                      padding: const EdgeInsets.only(top: 12),
                      child: Semantics(
                        liveRegion: true,
                        child: Text(
                          context.tr(message!),
                          style: TextStyle(
                            color: failed
                                ? Theme.of(context).colorScheme.error
                                : Theme.of(context).colorScheme.primary,
                          ),
                        ),
                      ),
                    ),
                  if (!busy && (data == null || conflict))
                    TextButton(
                      onPressed: load,
                      child: Text(context.tr('重新加载')),
                    ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }
}
