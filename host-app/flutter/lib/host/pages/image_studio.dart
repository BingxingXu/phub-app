import 'dart:async';
import 'dart:ui' as ui;

import 'package:flutter/services.dart';
import 'package:image_picker/image_picker.dart';
import 'package:material_ui/material_ui.dart';

import '../services/rig_image.dart';

String studioError(Object e) {
  final code = e is PlatformException ? e.code : null;
  if (e is TimeoutException ||
      const ['timeout', 'http_504', 'http_408'].contains(code)) {
    return '等待模型返回超时，服务端可能仍在处理。未自动重试，请先核对用量。';
  }
  return switch (code) {
    'unauthorized' => '请登录 PHub 后重试。',
    'http_401' || 'http_403' => '模型服务拒绝了访问，请核对账号和模型权限。',
    'http_429' => '模型服务已限流，请检查额度或稍后再试。',
    'http_400' || 'http_404' || 'http_422' => '模型未接受请求，请核对模型名称和图片接口支持情况。',
    _ => '未能取得有效结果，请检查模型设置、网络和额度。未自动重试，请先核对用量。',
  };
}

// Model output stays inert, including links and HTML. Only emphasize paired markers.
TextSpan studioReport(String text) {
  final spans = <TextSpan>[];
  var cursor = 0;
  for (final match in RegExp(r'\*\*([^*\n]+)\*\*').allMatches(text)) {
    spans.add(TextSpan(text: text.substring(cursor, match.start)));
    spans.add(
      TextSpan(
        text: match[1],
        style: const TextStyle(fontWeight: FontWeight.bold),
      ),
    );
    cursor = match.end;
  }
  spans.add(TextSpan(text: text.substring(cursor)));
  return TextSpan(children: spans, style: const TextStyle(height: 1.65));
}

Future<Uint8List> photoForModel(Uint8List bytes, {bool output = false}) async {
  final buf = await ui.ImmutableBuffer.fromUint8List(bytes);
  try {
    final desc = await ui.ImageDescriptor.encoded(buf);
    try {
      if (desc.width * desc.height > 50000000) throw const FormatException();
      if (output) return bytes;
      final longest = desc.width > desc.height ? desc.width : desc.height;
      final scale = longest > 1024 ? 1024 / longest : 1.0;
      final codec = await desc.instantiateCodec(
        targetWidth: (desc.width * scale).round(),
        targetHeight: (desc.height * scale).round(),
      );
      try {
        final frame = await codec.getNextFrame();
        try {
          final data = await frame.image.toByteData(
            format: ui.ImageByteFormat.png,
          );
          if (data == null || data.lengthInBytes > 5 << 20) {
            throw const FormatException();
          }
          return Uint8List.sublistView(data);
        } finally {
          frame.image.dispose();
        }
      } finally {
        codec.dispose();
      }
    } finally {
      desc.dispose();
    }
  } finally {
    buf.dispose();
  }
}

class ImageStudio extends StatefulWidget {
  const ImageStudio({
    super.key,
    required this.request,
    required this.source,
    this.cloud = false,
    this.onClose,
  });
  final StudioRequest request;
  final String source;
  final bool cloud;
  final void Function(bool)? onClose;
  @override
  State<ImageStudio> createState() => _ImageStudioState();
}

class _ImageStudioState extends State<ImageStudio> {
  late final analysis = TextEditingController(text: widget.request.analysis);
  late final edit = TextEditingController(text: widget.request.edit);
  final base = TextEditingController(), key = TextEditingController();
  final vision = TextEditingController(text: 'gpt-6-luna'),
      image = TextEditingController(text: 'gpt-image-2');
  final transport = StudioTransport();
  Uint8List? photo, result;
  String? report, error, progress;
  bool get textOnly =>
      widget.request.skill != null && widget.request.edit == '';
  bool get idle => progress == null;
  final scroll = ScrollController();
  @override
  void dispose() {
    transport.close();
    scroll.dispose();
    for (final c in [analysis, edit, base, key, vision, image]) {
      c.dispose();
    }
    super.dispose();
  }

  Future<void> pick() async {
    if (!idle) return;
    setState(() {
      progress = '正在打开相册';
      error = null;
    });
    try {
      final file = await ImagePicker().pickImage(
        source: ImageSource.gallery,
        requestFullMetadata: false,
        maxWidth: 1600,
        maxHeight: 1600,
      );
      if (file == null || !mounted) return;
      if (await file.length() > 24 << 20) throw const FormatException();
      final bytes = await photoForModel(await file.readAsBytes());
      if (mounted) {
        setState(() {
          photo = bytes;
          report = null;
          result = null;
        });
      }
    } catch (_) {
      if (mounted) setState(() => error = '无法读取这张照片，请选择 24 MB 以内的清晰单人照或其他图片。');
    } finally {
      if (mounted) setState(() => progress = null);
    }
  }

  Future<void> submit(ImageAction action) async {
    if (!idle || !textOnly && photo == null) return;
    final generate = action == ImageAction.edit;
    final prompt = (generate ? edit : analysis).text.trim();
    final model = (generate ? image : vision).text.trim();
    final host = widget.cloud
        ? 'PHub 云端'
        : Uri.tryParse(base.text.trim())?.host ?? '';
    if (prompt.isEmpty ||
        model.isEmpty ||
        host.isEmpty ||
        !widget.cloud && key.text.trim().isEmpty) {
      setState(() => error = '请填写模型地址、密钥、模型和要求。');
      return;
    }
    final confirmed = widget.request.skill != null
        ? true
        : await showDialog<bool>(
            context: context,
            builder: (ctx) => AlertDialog(
              title: Text(generate ? '用这张照片生成效果图？' : '分析这张照片？'),
              content: SingleChildScrollView(
                child: Text(
                  '将所选图片和以下要求发送到 $host 的 $model，可能扣除模型额度。请确认你有权使用这张图片。\n\n$prompt',
                ),
              ),
              actions: [
                TextButton(
                  onPressed: () => Navigator.pop(ctx, false),
                  child: const Text('取消'),
                ),
                FilledButton(
                  onPressed: () => Navigator.pop(ctx, true),
                  child: const Text('确认发送'),
                ),
              ],
            ),
          );
    if (confirmed != true || !mounted || !idle) return;
    setState(() {
      progress = generate
          ? '正在生成，最长等待 ${action.timeout.inMinutes} 分钟。请保持此页打开。'
          : textOnly
          ? '正在运行 Skill…'
          : '正在观察照片…';
      error = null;
    });
    try {
      final answer = await transport
          .run(
            action,
            prompt,
            photo ?? Uint8List(0),
            skill: widget.request.skill,
            model: model,
            base: widget.cloud ? null : base.text,
            key: widget.cloud ? null : key.text,
          )
          .timeout(action.timeout);
      final picture = answer.image == null
          ? null
          : await photoForModel(answer.image!, output: true);
      if (!mounted) return;
      setState(() {
        if (generate) {
          result = picture;
        } else {
          report = answer.text;
        }
      });
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (scroll.hasClients) {
          scroll.animateTo(
            scroll.position.maxScrollExtent,
            duration: const Duration(milliseconds: 300),
            curve: Curves.easeOut,
          );
        }
      });
    } catch (e) {
      if (mounted) {
        setState(() => error = studioError(e));
      }
    } finally {
      if (mounted) setState(() => progress = null);
    }
  }

  Widget field(
    String label,
    TextEditingController c, {
    bool secret = false,
    bool long = false,
  }) => Padding(
    padding: const EdgeInsets.only(top: 12),
    child: TextField(
      controller: c,
      enabled: idle,
      obscureText: secret,
      autocorrect: false,
      enableSuggestions: !secret,
      maxLength: long ? 2000 : null,
      minLines: long ? 2 : 1,
      maxLines: long ? 4 : 1,
      decoration: InputDecoration(
        labelText: label,
        counterText: '',
        border: const OutlineInputBorder(),
      ),
    ),
  );
  Widget preview(Uint8List data) => ClipRRect(
    borderRadius: BorderRadius.circular(16),
    child: Image.memory(data, fit: BoxFit.contain, height: 260),
  );
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Scaffold(
      appBar: AppBar(
        title: Text(textOnly ? 'AI 助手' : '图片工作室'),
        leading: widget.onClose == null
            ? null
            : IconButton(
                icon: const Icon(Icons.close),
                onPressed: () =>
                    widget.onClose!(report != null || result != null),
              ),
      ),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 620),
            child: ListView(
              controller: scroll,
              padding: const EdgeInsets.fromLTRB(20, 12, 20, 40),
              children: [
                Text(widget.source, style: theme.textTheme.titleLarge),
                const SizedBox(height: 6),
                if (widget.request.skill != null)
                  Text('Skill · ${widget.request.skill!.id}'),
                Text(
                  textOnly
                      ? '运行后将把任务和规则发给模型，结果只在此页展示。'
                      : '图片和分析结果仅在宿主内展示，关闭后不会回传给小程序。',
                ),
                const SizedBox(height: 16),
                if (photo != null) preview(photo!),
                const SizedBox(height: 8),
                if (!textOnly)
                  OutlinedButton.icon(
                    onPressed: idle ? pick : null,
                    icon: const Icon(Icons.photo_library_outlined),
                    label: Text(photo == null ? '从相册选择' : '换一张照片'),
                  ),
                if (!widget.cloud) ...[
                  field('兼容接口地址（https://…/v1）', base),
                  field('API 密钥，仅本次使用', key, secret: true),
                  Row(
                    children: [
                      Expanded(
                        child: field(textOnly ? '对话模型' : '视觉模型', vision),
                      ),
                      const SizedBox(width: 8),
                      if (!textOnly) Expanded(child: field('图片编辑模型', image)),
                    ],
                  ),
                ],
                field(textOnly ? '任务' : '看图要求', analysis, long: true),
                if (!textOnly) field('参考图生成要求', edit, long: true),
                const SizedBox(height: 14),
                Row(
                  children: [
                    Expanded(
                      child: FilledButton.tonal(
                        onPressed: idle && (textOnly || photo != null)
                            ? () => submit(ImageAction.analyze)
                            : null,
                        child: Text(textOnly ? '运行' : '分析照片'),
                      ),
                    ),
                    const SizedBox(width: 10),
                    if (!textOnly)
                      Expanded(
                        child: FilledButton(
                          onPressed: idle && photo != null
                              ? () => submit(ImageAction.edit)
                              : null,
                          child: const Text('生成效果图'),
                        ),
                      ),
                  ],
                ),
                const SizedBox(height: 12),
                if (!idle) ...[
                  const LinearProgressIndicator(),
                  Text(progress!),
                ],
                if (error != null)
                  Text(
                    error!,
                    style: TextStyle(color: theme.colorScheme.error),
                  ),
                if (report != null) ...[
                  Text(
                    textOnly ? '运行结果' : '照片分析',
                    style: theme.textTheme.titleMedium,
                  ),
                  SelectableText.rich(studioReport(report!)),
                ],
                if (result != null) ...[
                  const SizedBox(height: 14),
                  Text('AI 效果示意 · 双指缩放', style: theme.textTheme.titleMedium),
                  AspectRatio(
                    aspectRatio: 1,
                    child: InteractiveViewer(
                      maxScale: 4,
                      child: Image.memory(result!),
                    ),
                  ),
                ],
              ],
            ),
          ),
        ),
      ),
    );
  }
}

// Desktop helpers send a bounded request to the owning Flutter window.
// iOS retains that window while a native page is on top.
final studioNavigator = GlobalKey<NavigatorState>();
void installStudioHandler() {
  bool showing = false;
  StudioTransport.channel.setMethodCallHandler((call) async {
    final nav = studioNavigator.currentState;
    if (call.method != 'open' || showing || nav == null) return false;
    final raw = call.arguments;
    if (raw is! String || raw.length > 65537 || raw.isEmpty) return false;
    showing = true;
    try {
      final request = StudioRequest.parse(raw.substring(1));
      if (raw[0] != (request.skill == null ? '1' : '2')) return false;
      return await nav.push<bool>(
            MaterialPageRoute(
              builder: (context) => ImageStudio(
                request: request,
                source: '小程序请求',
                onClose: (done) => Navigator.pop(context, done),
              ),
            ),
          ) ??
          false;
    } on FormatException {
      return false;
    } finally {
      showing = false;
    }
  });
}
