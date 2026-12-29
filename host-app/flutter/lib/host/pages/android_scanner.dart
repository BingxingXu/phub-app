import '../strings.dart';
import '../widgets/host_glass.dart';
import 'dart:async';
import 'dart:io';

import 'package:cupertino_ui/cupertino_ui.dart' show CupertinoIcons;
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';

import '../services/business.dart';
import '../services/channel.dart';
import 'android_account.dart';
import 'profile_route.dart';

Future<void> openAndroidScanner(
  BuildContext context,
  Business b, {
  HostChannel host = const HostChannel(),
  bool resume = false,
}) async {
  if (!b.supports('apps.scan')) throw PlatformException(code: 'unavailable');
  await pushProfilePage<void>(
    context,
    'apps.scan',
    (_) => _ScannerPage(b, host, resume),
  );
}

class _ScannerPage extends StatefulWidget {
  const _ScannerPage(this.business, this.host, this.resume);
  final bool resume;
  final HostChannel host;
  final Business business;

  @override
  State<_ScannerPage> createState() => _ScannerPageState();
}

class _ScannerPageState extends State<_ScannerPage>
    with WidgetsBindingObserver {
  Uint8List? preview;
  bool get frames => widget.business.supports('scanFrames');

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (camera &&
        frames &&
        (state == AppLifecycleState.paused ||
            state == AppLifecycleState.hidden ||
            state == AppLifecycleState.detached)) {
      setState(() {
        camera = false;
        preview = null;
      });
      unawaited(stop());
    }
  }

  late final String owner;
  int? view;
  int serial = 0;
  bool camera = false;
  bool picking = false;
  String? message;

  bool active(int attempt) =>
      mounted && serial == attempt && owner == widget.business.scope;

  Future<void> stop() async {
    serial++;
    if (widget.business.scope != owner) return;
    try {
      await widget.business.androidCall('hostScanner', {'action': 'stop'});
    } on PlatformException {
      // Engine disposal also releases the camera and any pending picker.
    }
  }

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    owner = widget.business.scope;
    if (widget.resume) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) unawaited(scan(album: false, resume: true));
      });
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    unawaited(stop());
    super.dispose();
  }

  Future<void> scan({required bool album, bool resume = false}) async {
    if (picking || owner != widget.business.scope) return;
    if (camera && album && frames) {
      setState(() {
        camera = false;
        preview = null;
        picking = true;
      });
      await stop();
      if (!mounted || owner != widget.business.scope) return;
    }
    if (camera && !album) {
      setState(() {
        camera = false;
        preview = null;
      });
      await stop();
      return;
    }
    final attempt = ++serial;
    setState(() {
      message = null;
      preview = null;
      camera = !album && !resume;
      picking = album || resume;
    });
    try {
      var result = await widget.business.androidCall('hostScanner', {
        'action': resume
            ? 'resume'
            : album
            ? 'album'
            : 'camera',
        if (!album && !frames) 'view': view,
      });
      while (frames && !album && result['state'] == 'preview') {
        if (!active(attempt)) return;
        setState(() => preview = result['bytes'] as Uint8List);
        result = await widget.business.androidCall('hostScanner', {
          'action': 'frame',
        });
      }
      if (!mounted || !active(attempt)) return;
      if (frames && result['state'] == 'verified') {
        final id = result['id'] as String;
        if (!await widget.business.verifyLaunch(id)) {
          throw PlatformException(code: 'unsupported_package');
        }
        if (!mounted || !active(attempt)) return;
        setState(() {
          camera = false;
          picking = true;
          preview = null;
        });
        await widget.host.open(
          id,
          'scan-${DateTime.now().microsecondsSinceEpoch}',
        );
        if (!mounted || !active(attempt)) return;
        Navigator.pop(context);
      } else if (result['state'] == 'opened') {
        Navigator.pop(context);
      } else if (result['state'] == 'login') {
        if (frames && !widget.business.supports('login')) {
          throw PlatformException(code: 'login_required');
        }
        await openAndroidAccount(
          context,
          widget.business,
          'login',
          resumeScan: true,
        );
        if (active(attempt)) {
          setState(() {
            camera = false;
            picking = false;
          });
          await stop();
        }
      } else {
        throw PlatformException(code: 'invalid_qr');
      }
    } catch (error) {
      if (!active(attempt)) return;
      message = switch (error is PlatformException ? error.code : '') {
        'cancelled' => null,
        'unsupported_package' => '此应用或版本与本机已验证的运行包不匹配。',
        'scan_failed' => '无法获取应用清单，请检查网络和二维码是否有效。',
        'login_required' => '该二维码需要登录，请使用已配置工作台账号的版本。',
        'wrong_origin' => '这个二维码来自其他工作台，请检查来源。',
        'invalid_qr' => '请扫描 PHub 的小程序发布码或开发预览码。',
        'qr_missing' => '图片中没有找到二维码，请选择更清晰的图片。',
        'camera_denied' => '未获得相机权限，可从相册选择二维码，或在系统设置中允许相机访问。',
        'camera_unavailable' => '相机暂不可用，请关闭其他相机应用或从相册选择图片。',
        'session_expired' => '登录已过期，请重新登录后扫码。',
        'foreground_required' => '请切回 PHub 后重试。',
        _ => businessError(error),
      };
    } finally {
      if (active(attempt)) {
        setState(() {
          camera = false;
          preview = null;
          picking = false;
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Scaffold(
      appBar: HostAppBar(title: Text(context.tr('扫一扫'))),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: BoxConstraints(
              maxWidth: (MediaQuery.sizeOf(context).height - 238)
                  .clamp(280.0, 520.0)
                  .toDouble(),
            ),
            child: SingleChildScrollView(
              padding: const EdgeInsets.fromLTRB(24, 12, 24, 32),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  AspectRatio(
                    aspectRatio: 1,
                    child: ClipRRect(
                      borderRadius: BorderRadius.circular(24),
                      child: Stack(
                        fit: StackFit.expand,
                        children: [
                          if (frames && preview != null)
                            Image.memory(
                              preview!,
                              gaplessPlayback: true,
                              fit: BoxFit.contain,
                            ),
                          if (Platform.isAndroid && !frames)
                            AndroidView(
                              viewType: 'phub/qr-preview',
                              onPlatformViewCreated: (id) {
                                if (mounted) setState(() => view = id);
                              },
                            ),
                          if (!camera)
                            const ColoredBox(
                              color: Color(0xff16203d),
                              child: Icon(
                                CupertinoIcons.qrcode_viewfinder,
                                size: 96,
                                color: Colors.white70,
                              ),
                            ),
                        ],
                      ),
                    ),
                  ),
                  const SizedBox(height: 20),
                  Semantics(
                    liveRegion: true,
                    child: Text(
                      message != null
                          ? context.tr(message!)
                          : (picking
                                ? context.tr('正在核验二维码…')
                                : camera
                                ? context.tr('请将二维码对准扫描框')
                                : context.tr('扫描 PHub 小程序发布码或开发预览码')),
                      textAlign: TextAlign.center,
                      style: theme.textTheme.bodyLarge?.copyWith(
                        color: message == null ? null : theme.colorScheme.error,
                      ),
                    ),
                  ),
                  const SizedBox(height: 20),
                  FilledButton.icon(
                    onPressed: picking || (!frames && view == null)
                        ? null
                        : () => scan(album: false),
                    icon: Icon(
                      camera
                          ? CupertinoIcons.stop_circle
                          : CupertinoIcons.camera,
                    ),
                    label: Text(
                      camera ? context.tr('停止扫描') : context.tr('开启相机'),
                    ),
                  ),
                  OutlinedButton.icon(
                    onPressed: picking ? null : () => scan(album: true),
                    icon: const Icon(CupertinoIcons.photo_on_rectangle),
                    label: Text(
                      frames ? context.tr('选择二维码图片') : context.tr('从相册选择'),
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
