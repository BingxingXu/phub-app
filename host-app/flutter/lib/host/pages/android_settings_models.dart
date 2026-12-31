part of 'android_settings.dart';

extension _ModelSettings on _SettingsState {
  List<Widget> models() {
    final working = data['working'] == true;
    final speed = data['speed'] as Map?;
    final measuring = data['operation'] == 'benchmark';
    final host = b.supports('hostPreferences') && data['modelCatalog'] != true;
    final refreshing = data['operation'] == 'refresh';
    final target = rows('models')
        .where((m) => m['name'] == data['workingOn'])
        .firstOrNull;
    return [
      group(context.tr('本地模型'), [
        if (working && (!host || measuring)) ...[
          ListTile(
            title: Text(
              refreshing
                  ? context.tr('正在检查模型更新')
                  : measuring
                  ? context.tr('正在测速')
                  : context.tr('正在安装 {0}%', [data["progress"]]),
            ),
            subtitle: Text(
              host ? 'Qwen3.5 0.8B Q4_K_M' : target?['title'] ?? '',
            ),
            trailing: TextButton(
              onPressed: () => run('cancel'),
              child: Text(context.tr('停止')),
            ),
          ),
          LinearProgressIndicator(
            value: measuring || refreshing
                ? null
                : (data['progress'] as num) / 100,
          ),
        ],
        if (!host && data['failed'] == true)
          note(context.tr('操作失败，请检查文件、网络和设备存储空间后重试。')),
        if (speed != null)
          ListTile(
            title: Text(
              '${host ? "Qwen3.5 0.8B Q4_K_M" : target?["title"]} · ${(speed["rate"] as num).toStringAsFixed(1)} tokens/s',
            ),
            subtitle: Text(
              context.tr('首 token {0} ms · 生成 {1} 个 token', [
                speed["firstMs"],
                speed["count"],
              ]),
            ),
          ),
        if (data['benchmarkFailed'] == true)
          note(context.tr('测速失败，请检查模型文件后重试。')),
        if (host) ...[
          if (data['benchmarkWeight'] == 'qwen' && !working)
            ListTile(
              title: Text(context.tr('本地模型测速')),
              subtitle: const Text('Qwen3.5 0.8B Q4_K_M'),
              trailing: const Icon(CupertinoIcons.speedometer),
              onTap: () => run('benchmark', args: {'id': 'qwen'}),
            ),
          if (!measuring &&
              const {'qwen', 'vision'}.contains(data['downloadWeight']))
            weightDownload(working),
          if (rows('localChoices').isNotEmpty)
            for (final item in rows('localChoices'))
              choice(
                item['label'],
                (data['engine'] ?? b.engine) == 'local' &&
                    data['local'] == item['id'],
                working ? null : () => run('select', args: {'id': item['id']}),
              )
          else if (b.localReady)
            choice(
              context.tr('使用本地模型'),
              b.engine == 'local',
              working ? null : () => run('useLocal'),
            ),
          if (b.supports('qwenInstall') ||
              (!b.localReady && b.supports('modelInstall')))
            button(
              context.tr('安装本地模型'),
              working ? null : () => run('installModel'),
            ),
          if (b.supports('visionInstall'))
            button(
              context.tr('安装视觉投影文件'),
              working ? null : () => run('installVision'),
            ),
          if (!b.localReady &&
              !b.supports('modelInstall') &&
              !b.supports('qwenInstall'))
            note(context.tr('此设备暂无可用本地模型。')),
        ] else if (data['supported'] != true)
          note(context.tr('此设备不支持本地推理。'))
        else ...[
          for (final item in rows('localChoices'))
            choice(
              item['label'],
              (data['engine'] ?? b.engine) == 'local' &&
                  data['local'] == item['id'],
              working ? null : () => run('select', args: {'id': item['id']}),
            ),
          for (final m in rows('models')) modelRow(m, working),
          TextButton.icon(
            onPressed: working ? null : () => run('refresh'),
            icon: const Icon(CupertinoIcons.arrow_clockwise),
            label: Text(context.tr('检查模型更新')),
          ),
        ],
      ]),
      cloudGroup(voice: false, working: working),
      group(context.tr('更多选项'), [
        for (final key in ['profile.api', 'profile.lexicon'])
          if (key != widget.origin &&
              (!b.supports('hostPreferences') || b.supports(key)))
            ListTile(
              title: Text(context.tr(_titles[key]!)),
              trailing: const Icon(CupertinoIcons.chevron_forward),
              onTap: working
                  ? null
                  : () async {
                      await openAndroidSettings(context, b, key);
                      if (mounted) await run('read');
                    },
            ),
      ]),
    ];
  }

  Widget cloudGroup({required bool voice, bool working = false}) {
    final selected = voice
        ? b.speech.active(SpeechKind.tts) == null && data['mode'] == 'PHUB'
        : data['engine'] == 'cloud';
    final items = rows('cloudModels');
    final recommended = voice ? null : RoleTransport.defaultLabel(items);
    final background = data.containsKey('cloudRefresh');
    return group(context.tr('PHub 云端'), [
      if (data['cloud'] != true)
        note(context.tr('请先登录并配置 PHub 云端服务。'))
      else ...[
        note(
          voice
              ? context.tr('试听和自动朗读会将朗读文本发送至 PHub，并消耗积分。')
              : context.tr('选择云端模型后，将对话上下文发往 PHub。'),
        ),
        if (!voice)
          choice(
            recommended == null
                ? context.tr('自动选择')
                : context.tr('跟随推荐（{0}）', [recommended]),
            selected && data['selected'] == null,
            working ? null : () => run('cloud', args: {'id': ''}),
          ),
        if (selected &&
            data['selected'] != null &&
            !items.any((m) => m['id'] == data['selected']))
          note(context.tr('当前模型：{0}', [data['selected']])),
        for (final item in items)
          choice(
            item['label'],
            selected && data['selected'] == item['id'],
            working ? null : () => run('cloud', args: {'id': item['id']}),
          ),
        if (cloudFailed)
          note(context.tr('云端模型列表更新失败，请稍后重试。'))
        else if (voice && !checkingCloud && items.isEmpty)
          note(context.tr('暂无可用的云端语音模型。')),
        TextButton(
          onPressed: checkingCloud || working
              ? null
              : background
              ? refreshCloud
              : () => run('cloudList'),
          child: Text(
            checkingCloud
                ? context.tr('正在更新云端模型…')
                : items.isEmpty
                ? context.tr('加载云端模型列表')
                : context.tr('刷新云端模型列表'),
          ),
        ),
      ],
    ]);
  }

  Widget weightDownload(bool working) {
    final id = data['downloadWeight'] as String;
    final title = id == 'vision' ? context.tr('视觉投影文件') : 'Qwen3.5 0.8B Q4_K_M';
    final size = data['weightMiB'];
    if (working) {
      final progress = data['progress'] as int;
      return Column(
        children: [
          ListTile(
            title: Text(title),
            subtitle: Text(context.tr('下载与校验中 · {0}%', [progress])),
            trailing: TextButton(
              onPressed: () => run('cancel'),
              child: Text(context.tr('停止')),
            ),
          ),
          LinearProgressIndicator(value: progress / 100),
        ],
      );
    }
    return ListTile(
      title: Text(context.tr('下载{0}', [title])),
      subtitle: Text(
        data['failed'] == true
            ? context.tr('下载或校验失败，点击重试')
            : context.tr('约 {0} MiB', [size]),
      ),
      trailing: const Icon(CupertinoIcons.arrow_down_to_line),
      onTap: () => confirm(
        context.tr('下载{0}', [title]),
        context.tr('将从 Hugging Face 下载约 {0} MiB。文件校验通过后保存在此设备，建议使用无线网络。', [
          size,
        ]),
        'download',
        {'id': id},
      ),
    );
  }

  Widget modelRow(Map m, bool working) {
    final installed = m['ready'] == true;
    final selected =
        installed &&
        m['name'] == data['local'] &&
        (data['engine'] ?? 'local') == 'local';
    final args = {'id': m['name']};
    void download({bool vision = false}) {
      final request = {...args, if (vision) 'vision': true};
      if (data['modelCatalog'] == true) {
        final pair = !vision && m['vision'] == false;
        final bytes = vision
            ? m['visionBytes'] as int
            : (m['bytes'] as int) + (pair ? m['visionBytes'] as int : 0);
        final size = _size(bytes);
        confirm(
          vision
              ? context.tr('下载视觉组件')
              : pair
              ? context.tr('下载模型和视觉组件')
              : context.tr('下载模型'),
          context.tr('将从 Hugging Face 下载 {0}。文件校验通过后保存在此设备，建议使用无线网络。', [size]),
          'download',
          request,
        );
      } else {
        run('download', args: request);
      }
    }

    final status = selected
        ? context.tr('使用中')
        : installed
        ? context.tr('已安装')
        : _size(m['bytes']);
    Future<void> manage() async {
      final action = await showModalBottomSheet<VoidCallback>(
        context: context,
        showDragHandle: true,
        useSafeArea: true,
        builder: (sheet) {
          VoidCallback closeThen(VoidCallback fn) =>
              () => Navigator.pop(sheet, fn);
          return SafeArea(
            child: ListView(
              shrinkWrap: true,
              children: [
                ListTile(
                  title: Text(
                    m['title'],
                    style: Theme.of(context).textTheme.titleMedium,
                  ),
                ),
                if (installed) ...[
                  ListTile(
                    title: Text(context.tr('本地测速')),
                    onTap: working
                        ? null
                        : closeThen(() => run('benchmark', args: args)),
                  ),
                  if (m['vision'] == false) ...[
                    ListTile(
                      title: Text(context.tr('下载视觉组件')),
                      onTap: working
                          ? null
                          : closeThen(() => download(vision: true)),
                    ),
                    ListTile(
                      title: Text(context.tr('导入视觉组件')),
                      onTap: working
                          ? null
                          : closeThen(
                              () => run(
                                'import',
                                args: {...args, 'vision': true},
                              ),
                            ),
                    ),
                  ] else if (m['vision'] == true)
                    ListTile(title: Text(context.tr('已安装视觉组件'))),
                  if (!selected && m['removable'] != false)
                    ListTile(
                      title: Text(context.tr('删除模型')),
                      onTap: working
                          ? null
                          : closeThen(
                              () => confirm(
                                context.tr('删除模型'),
                                context.tr('将移除 {0} 及其视觉组件。', [m["title"]]),
                                'delete',
                                args,
                              ),
                            ),
                    ),
                ] else ...[
                  ListTile(
                    title: Text(context.tr('下载模型')),
                    onTap: working ? null : closeThen(() => download()),
                  ),
                  ListTile(
                    title: Text(context.tr('导入 GGUF 文件')),
                    onTap: working
                        ? null
                        : closeThen(() => run('import', args: args)),
                  ),
                ],
              ],
            ),
          );
        },
      );
      if (mounted && scope == b.scope) action?.call();
    }

    return ListTile(
      key: ValueKey(m['name']),
      selected: selected,
      leading: Icon(
        !installed
            ? CupertinoIcons.arrow_down_to_line
            : selected
            ? CupertinoIcons.checkmark_circle_fill
            : CupertinoIcons.circle,
      ),
      title: Text(m['title']),
      subtitle: Text('${m["description"]} · $status'),
      onTap: working
          ? null
          : !installed
          ? manage
          : selected
          ? null
          : () => run('select', args: args),
      trailing: IconButton(
        tooltip: context.tr('管理 {0}', [m["title"]]),
        icon: const Icon(CupertinoIcons.ellipsis),
        onPressed: working ? null : manage,
      ),
    );
  }

  List<Widget> voices() {
    final entries = rows('voices');
    final selected = entries.where((v) => v['id'] == data['mode']).firstOrNull;
    final samples = rows('samples');
    final chosen = samples.where((v) => v['id'] == data['sample']).firstOrNull;
    final custom = b.speech.active(SpeechKind.tts);
    final cloud = custom == null && data['mode'] == 'PHUB';
    final label = cloud
        ? "${data['label'] ?? data['selected']}-${context.tr('默认音色')}"
        : selected == null || selected['id'] == 'CLOUD'
        ? data['label'] ?? ''
        : voiceName(context, selected, chosen?['name']);
    final canPreview = data['mode'] != 'CLOUD' || data['online'] == true;
    return [
      group(context.tr('当前声音'), [
        ListTile(
          title: Text(custom?.label ?? label),
          trailing: custom != null
              ? TextButton(
                  onPressed: () => previewCustom(custom),
                  child: Text(context.tr(playingCustom ? '停止试听' : '试听')),
                )
              : TextButton(
                  onPressed: canPreview
                      ? () => run(data['playing'] == true ? 'stop' : 'preview')
                      : null,
                  child: Text(
                    data['playing'] == true
                        ? context.tr('停止试听')
                        : context.tr('试听'),
                  ),
                ),
        ),
      ]),
      if (widget.cloudVoice)
        cloudGroup(voice: true)
      else ...[
        customSpeech(SpeechKind.tts),
        if (data.containsKey('cloud'))
          ProfileGroup([
            ListTile(
              leading: const Icon(CupertinoIcons.cloud),
              title: Text(context.tr('PHub 云端')),
              subtitle: cloud ? Text(label) : null,
              trailing: const Icon(CupertinoIcons.chevron_forward),
              onTap: () async {
                poll?.cancel();
                if (playingCustom) b.playback.stop();
                if (data['playing'] == true) await run('stop');
                if (!mounted || scope != b.scope) return;
                await pushProfilePage<void>(
                  context,
                  'profile.voice.cloud',
                  (_) => _SettingsPage(b, page, cloudVoice: true),
                );
                if (mounted) await run('read');
              },
            ),
          ]),
        group(context.tr('本地语音'), [
          for (final v in entries.where((v) => v['id'] != 'CLOUD'))
            if (v['installed'] == true) ...[
              choice(
                voiceName(context, v),
                custom == null &&
                    v['id'] == data['mode'] &&
                    data['sample'] == null,
                () => run('select', args: {'id': v['id']}),
              ),
              if (v['sample'] == true)
                for (final item in samples)
                  ListTile(
                    title: Text(voiceName(context, v, item['name'])),
                    selected:
                        custom == null &&
                        v['id'] == data['mode'] &&
                        item['id'] == data['sample'],
                    onTap: () => run(
                      'select',
                      args: {'id': v['id'], 'sample': item['id']},
                    ),
                    trailing: IconButton(
                      tooltip: context.tr('删除音色'),
                      icon: const Icon(CupertinoIcons.trash),
                      onPressed: () => confirm(
                        context.tr('删除音色'),
                        context.tr('仅删除本机音色「{0}」。', [item['name']]),
                        'delete',
                        {'id': item['id']},
                      ),
                    ),
                  ),
            ] else if (entries.firstWhere(
                  (item) => item['title'] == v['title'],
                ) ==
                v)
              ListTile(
                title: Text(v['title']),
                subtitle: Text(
                  v['id'] == 'NEUTTS'
                      ? "Neuphonic · PHub · NeuTTS Open License 1.1\n${v['status']}"
                      : v['status'],
                ),
                trailing: TextButton(
                  onPressed: () => run(
                    v['downloading'] == true ? 'cancel' : 'download',
                    args: {'id': v['id']},
                  ),
                  child: Text(
                    v['downloading'] == true
                        ? context.tr('取消')
                        : context.tr('下载'),
                  ),
                ),
              ),
          if (selected?['sample'] == true)
            ExpansionTile(
              trailing: const HostExpansionArrow(),
              title: Text(context.tr('导入声音')),
              children: [
                note(context.tr('请选择获准使用的清晰单人录音。导入后会用作默认音色。')),
                field(sampleName, context.tr('音色名称'), limit: 24),
                field(
                  transcript,
                  context.tr('逐字填写录音内容'),
                  limit: 300,
                  multiline: true,
                ),
                button(context.tr('选择 WAV / MP3 并导入'), () {
                  final name = sampleName.text.trim();
                  if (name.isEmpty ||
                      samples.any((s) => s['name'] == name) ||
                      name == context.tr('女声')) {
                    changePlan(() => message = context.tr('请输入不重复的音色名称'));
                    return;
                  }
                  run(
                    'import',
                    args: {
                      'name': sampleName.text.trim(),
                      'transcript': transcript.text.trim(),
                    },
                  );
                }),
              ],
            ),
        ]),
        if (data['systemOnly'] != true)
          group(context.tr('系统在线语音'), [
            if (data['online'] == true)
              choice(
                context.tr('使用在线语音'),
                custom == null && data['mode'] == 'CLOUD',
                () => run('select', args: {'id': 'CLOUD'}),
                subtitle: context.tr('朗读文本将发送给系统语音服务。'),
              )
            else
              note(
                data['online'] == null
                    ? context.tr('正在检查系统语音服务…')
                    : context.tr('此语言没有可用的在线声音。'),
              ),
          ]),
      ],
    ];
  }
}
