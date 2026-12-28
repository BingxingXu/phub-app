import 'package:flutter/material.dart';
import '../services/business.dart';
import '../services/speech_api.dart';
import '../strings.dart';
import '../widgets/host_glass.dart';

class SpeechApiPage extends StatefulWidget {
  const SpeechApiPage(this.business, this.kind, {super.key});
  final Business business;
  final SpeechKind kind;
  @override
  State<SpeechApiPage> createState() => _SpeechApiPageState();
}

class _SpeechApiPageState extends State<SpeechApiPage> {
  Business get b => widget.business;
  late final String owner;
  late final SpeechConfig? saved;
  late final address = TextEditingController(text: saved?.base);
  late final model = TextEditingController(text: saved?.model);
  late final voice = TextEditingController(text: saved?.voice);
  final secret = TextEditingController();
  String? error;
  bool busy = false;
  bool get tts => widget.kind == SpeechKind.tts;
  @override
  void initState() {
    super.initState();
    owner = b.scope;
    saved = b.speech[widget.kind];
  }

  @override
  void dispose() {
    for (final c in [address, model, voice, secret]) {
      c.dispose();
    }
    super.dispose();
  }

  Future<void> save({bool remove = false, bool disable = false}) async {
    if (busy || owner != b.scope) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      final next = remove
          ? null
          : disable
          ? saved
          : SpeechConfig.edit(
              widget.kind,
              address: address.text,
              model: model.text,
              key: secret.text,
              voice: voice.text,
              previous: saved,
            );
      await b.saveSpeech(widget.kind, next, enabled: !disable);
      if (mounted && owner == b.scope) Navigator.pop(context);
    } catch (e) {
      if (mounted) {
        setState(() {
          busy = false;
          error = businessError(e);
        });
      }
    }
  }

  Widget input(
    TextEditingController c,
    String title,
    String hint, {
    bool hidden = false,
  }) => Padding(
    padding: const EdgeInsets.symmetric(vertical: 8),
    child: TextField(
      controller: c,
      enabled: !busy,
      obscureText: hidden,
      enableSuggestions: false,
      autocorrect: false,
      maxLength: hidden ? 2048 : 512,
      decoration: InputDecoration(
        labelText: title,
        hintText: hint,
        counterText: '',
        border: const OutlineInputBorder(),
      ),
    ),
  );
  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: HostAppBar(
      title: Text(context.tr(tts ? '自定义语音合成 API' : '自定义语音识别 API')),
    ),
    body: SafeArea(
      child: Align(
        alignment: Alignment.topCenter,
        child: ConstrainedBox(
          constraints: profileWidth,
          child: ListView(
            padding: profileInsets,
            children: [
              Text(
                context.tr(
                  tts
                      ? '启用后，试听和聊天朗读的文本将发送至此服务，可能产生费用。'
                      : '在聊天输入栏选择音频并确认后，文件将发送至此服务，可能产生费用。识别结果会填入草稿。',
                ),
              ),
              const SizedBox(height: 12),
              input(address, context.tr('服务地址'), 'https://example.com/v1'),
              input(model, context.tr('模型 ID'), tts ? 'tts-1' : 'whisper-1'),
              if (tts) input(voice, context.tr('音色 ID'), 'alloy'),
              input(
                secret,
                saved == null ? 'API Key' : context.tr('API Key（地址不变可留空）'),
                '',
                hidden: true,
              ),
              Text(
                'POST · ${tts ? '/audio/speech' : '/audio/transcriptions'}',
                style: Theme.of(context).textTheme.bodySmall,
              ),
              if (error != null)
                Text(
                  context.tr(error!),
                  style: TextStyle(color: Theme.of(context).colorScheme.error),
                ),
              const SizedBox(height: 16),
              FilledButton(
                onPressed: busy ? null : () => save(),
                child: Text(context.tr('保存并启用')),
              ),
              if (saved?.enabled == true)
                TextButton(
                  onPressed: busy ? null : () => save(disable: true),
                  child: Text(context.tr('停用自定义 API')),
                ),
              if (saved != null)
                TextButton(
                  onPressed: busy
                      ? null
                      : () async {
                          final ok = await showDialog<bool>(
                            context: context,
                            builder: (c) => AlertDialog(
                              title: Text(c.tr('删除此服务的配置和密钥？')),
                              actions: [
                                TextButton(
                                  onPressed: () => Navigator.pop(c, false),
                                  child: Text(c.tr('取消')),
                                ),
                                FilledButton(
                                  onPressed: () => Navigator.pop(c, true),
                                  child: Text(c.tr('删除')),
                                ),
                              ],
                            ),
                          );
                          if (mounted && ok == true) await save(remove: true);
                        },
                  child: Text(context.tr('删除配置')),
                ),
            ],
          ),
        ),
      ),
    ),
  );
}
