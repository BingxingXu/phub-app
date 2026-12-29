part of 'android_settings.dart';

extension _VideoSettings on _SettingsState {
  String _summary(Map v) => [
    context.tr(v['state']),
    if ((v['downloading'] ?? v['active']) == true && v['percent'] >= 0)
      '${v["percent"]}%',
    if (v['bytes'] > 0) _size(v['bytes']),
    if (v['prep'] case final Map prep)
      if (prep['stage'] != null)
        context.tr('备课中 · {0}', [prep["stage"]])
      else if (prep['error'] != null)
        prep['error'] == '备课已停止' ? context.tr('已停止备课') : context.tr('备课失败')
      else if (prep['ready'] == true)
        context.tr('已备课')
      else if (v['local'] == true && data['prepSupported'] == true)
        context.tr('可备课'),
    if (v['afterDownload'] == true)
      v['local'] != true
          ? context.tr('下载后自动分析')
          : v['waitingPower'] == true
          ? context.tr('等待接电后分析')
          : context.tr('等待分析'),
    if (v['pendingAnalysis'] != null) context.tr('有未完成的分析'),
    if (v['tracks'] > 0) context.tr('{0} 条曲线', [v["tracks"]]),
  ].join(' · ');

  Future<void> _download(String candidate) async {
    final hooks = rows('hooks');
    final ready = data['audioModel']?['installed'] == true;
    final selected = <String>{};
    final networkConstraint = data['networkConstraint'] == true;
    var wifi = true;
    var charge = false;
    var sound = false;
    final args = await showDialog<_Data>(
      context: context,
      builder: (c) => StatefulBuilder(
        builder: (context, update) {
          final needsAudio = hooks.any(
            (h) => h['audio'] == true && selected.contains(h['id']),
          );
          return AlertDialog(
            title: Text(context.tr('下载当前视频')),
            scrollable: true,
            content: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  context.tr('将保存当前小程序已授权的视频。请保持应用在前台并保留原任务，关闭任务或撤权将丢弃未完成的下载。'),
                ),
                if (data['prepTracks'] == true)
                  Text(context.tr('同时保存简介、热门评论，并分段读取和保存完整字幕、弹幕，供后续备课使用。'))
                else if (data['metaTool'] == true)
                  Text(context.tr('同时保存简介、热门评论和近期弹幕、字幕，供后续备课使用。')),
                if (networkConstraint)
                  CheckboxListTile(
                    title: Text(context.tr('仅在非计费网络下载')),
                    value: wifi,
                    onChanged: (v) => update(() => wifi = v == true),
                  ),
                if (ready || hooks.isNotEmpty) ...[
                  const SizedBox(height: 12),
                  Text(context.tr('下载后在本机自动分析（可选）。退出应用或切换账号后清除排队计划。')),
                  if (data['onPower'] is bool)
                    CheckboxListTile(
                      title: Text(context.tr('仅在接电时启动分析')),
                      value: charge,
                      onChanged: (v) => update(() => charge = v == true),
                    ),
                  if (ready)
                    CheckboxListTile(
                      title: Text(context.tr('声音分析')),
                      value: sound || needsAudio,
                      onChanged: needsAudio
                          ? null
                          : (v) => update(() => sound = v == true),
                    ),
                  for (final hook in hooks)
                    CheckboxListTile(
                      title: Text(hook['name']),
                      subtitle: Text(
                        hook['audio'] == true && !ready
                            ? context.tr('需要声音分析模型')
                            : context.tr('读取{0} · 不联网', [hook["grant"]]),
                      ),
                      value: selected.contains(hook['id']),
                      onChanged: hook['audio'] == true && !ready
                          ? null
                          : (v) => update(() {
                              if (v == true) {
                                selected.add(hook['id'] as String);
                              } else {
                                selected.remove(hook['id']);
                              }
                            }),
                    ),
                ],
              ],
            ),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(c),
                child: Text(context.tr('取消')),
              ),
              FilledButton(
                onPressed: () => Navigator.pop(c, <String, dynamic>{
                  'id': candidate,
                  if (networkConstraint) 'wifi': wifi,
                  if (sound || selected.isNotEmpty)
                    'afterDownload': {
                      'charge': charge,
                      'sound': sound || needsAudio,
                      'plugins': selected.toList(),
                    },
                }),
                child: Text(context.tr('确认')),
              ),
            ],
          );
        },
      ),
    );
    if (args != null && mounted) await run('download', args: args);
  }

  String _pageText(Object? text, int limit) => text is String
      ? text
            .replaceAll(
              RegExp(r'[\x00-\x1f\x7f\u202a-\u202e\u2066-\u2069]'),
              ' ',
            )
            .trim()
            .characters
            .take(limit)
            .toString()
      : '';

  String time(int ms) =>
      '${ms ~/ 60000}:${(ms ~/ 1000 % 60).toString().padLeft(2, '0')}';

  Future<void> _showPlaybackInfo(String query) async {
    for (var attempt = 0; attempt < 16; attempt++) {
      await Future<void>.delayed(const Duration(milliseconds: 250));
      if (!mounted ||
          b.scope != scope ||
          ModalRoute.of(context)?.isCurrent != true) {
        return;
      }
      final reply = await b.androidCall('hostSettings', {
        'page': page,
        'action': 'inspection',
        'id': query,
      });
      if (!mounted ||
          b.scope != scope ||
          ModalRoute.of(context)?.isCurrent != true) {
        return;
      }
      if (reply['pending'] == true) continue;
      final raw = reply['answer'];
      if (raw is! String || raw.length > 4096) break;
      final info = jsonDecode(raw);
      if (info is! Map ||
          info['video'] is! Map ||
          info['status'] is! Map ||
          info['status']['video'] != 'ready') {
        break;
      }
      final video = info['video'] as Map;
      final lines = <String>[
        _pageText(video['title'], 120),
        _pageText(video['part'], 60),
        _pageText(video['author'], 50),
        if (info['positionSec'] case final num seconds)
          if (seconds.isFinite && seconds >= 0 && seconds <= 86400)
            context.tr('播放到 {0}', [time((seconds * 1000).round())]),
        _pageText(video['description'], 220),
      ]..removeWhere((line) => line.isEmpty);
      for (final (field, label, limit) in [
        ('subtitles', context.tr('近期字幕'), 3),
        ('danmaku', context.tr('近期弹幕'), 5),
        ('comments', context.tr('热门评论'), 3),
      ]) {
        final rows = info[field];
        final texts = rows is List
            ? rows
                  .whereType<Map>()
                  .take(limit)
                  .map((row) => _pageText(row['text'], 100))
                  .where((s) => s.isNotEmpty)
            : const <String>[];
        lines.add('\n$label');
        if (texts.isNotEmpty) {
          lines.addAll(texts);
        } else {
          lines.add(switch (info['status'][field]) {
            'loading' => context.tr('加载中'),
            'login_required' => context.tr('请先在视频小程序中登录'),
            'error' => context.tr('读取失败'),
            _ => context.tr('暂无内容'),
          });
        }
      }
      await showDialog<void>(
        context: context,
        builder: (c) => AlertDialog(
          title: Text(context.tr('当前视频信息')),
          scrollable: true,
          content: Text(lines.join('\n')),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(c),
              child: Text(context.tr('关闭')),
            ),
          ],
        ),
      );
      return;
    }
    throw PlatformException(code: 'unavailable');
  }

  List<Widget> videos() {
    final items = rows('videos');
    final pageDownloads = data['pageDownloads'] == true;
    final id = widget.videoId;
    if (id != null) {
      final v = items.where((r) => r['id'] == id).firstOrNull;
      return v == null ? [note(context.tr('此视频已移除'))] : _detail(v);
    }
    final total = items.fold<int>(
      0,
      (size, row) => size + (row['bytes'] as int),
    );
    return [
      if (pageDownloads)
        group(context.tr('从播放器下载'), [
          if (data['queueFull'] == true)
            note(context.tr('下载队列已满，请等待任务完成或移除暂停的任务。'))
          else if (data['candidate'] case final String candidate) ...[
            if (_pageText(data['mediaTitle'], 160).isNotEmpty)
              note(_pageText(data['mediaTitle'], 160)),
            if (data['metaTool'] == true)
              button(
                context.tr('查看播放信息'),
                () => confirm(
                  context.tr('读取本次播放信息'),
                  context.tr(
                    '允许宿主从当前小程序读取当前视频、播放位置、热门评论和近 15 秒的弹幕与字幕？仅在本机展示，不发送给模型。',
                  ),
                  'inspect',
                  {'id': candidate},
                ),
              ),
            button(
              data['split'] == true
                  ? context.tr('下载当前视频和音轨')
                  : context.tr('下载当前视频'),
              () => _download(candidate),
            ),
          ] else
            note(context.tr('请在视频小程序中打开视频，加载成功后返回这里。下载期间请保留原任务。')),
        ]),
      group(context.tr('视频 · {0} 个 · {1}', [items.length, _size(total)]), [
        if (items.isEmpty)
          ListTile(
            title: Text(context.tr('暂无下载任务')),
            subtitle: pageDownloads
                ? null
                : Text(context.tr('点击播放器右上角的下载按钮，即可在这里查看进度。')),
          ),
        for (final v in items)
          ListTile(
            title: Text(v['title']),
            subtitle: Text(_summary(v)),
            trailing: const Icon(CupertinoIcons.chevron_forward),
            onTap: () async {
              poll?.cancel();
              await pushProfilePage<void>(
                context,
                'profile.videoDetail',
                (_) => _SettingsPage(b, page, videoId: v['id']),
              );
              if (mounted) await run('read');
            },
          ),
      ]),
      if (!pageDownloads || rows('hooks').isNotEmpty)
        group(context.tr('分析扩展'), [
          if (!pageDownloads)
            ListTile(
              title: Text(context.tr('声音分析')),
              subtitle: Text(context.tr('首次从 Hugging Face 下载约 27 MB，之后在本机分析')),
              trailing: Text(context.tr('内置')),
            ),
          for (final hook in rows('hooks'))
            ListTile(
              title: Text(hook['name']),
              subtitle: Text(
                context.tr('v{0} · 读取{1} · 不联网', [
                  hook["version"],
                  hook["grant"],
                ]),
              ),
              trailing: hook['bundled'] == true
                  ? Text(context.tr('内置'))
                  : IconButton(
                      tooltip: context.tr('移除扩展'),
                      onPressed: () => confirm(
                        context.tr('移除扩展'),
                        context.tr('保留视频和已有曲线，尚未完成的任务将无法再使用「{0}」。', [
                          hook["name"],
                        ]),
                        'uninstall',
                        {'id': hook['id']},
                      ),
                      icon: const Icon(CupertinoIcons.trash),
                    ),
            ),
          if (data['extensions'] == true)
            button(context.tr('导入 MiniService 扩展'), () => run('import')),
        ]),
    ];
  }

  Widget _preparation(Map v, Map prep, bool active, bool local) {
    final args = {'id': v['id']};
    final stage = prep['stage'];
    final ready = prep['ready'] == true;
    final rigWatch = data['rigWatch'] == true;
    final error = prep['error'];
    final destination = data['destination'];
    final asr = b.speech.active(SpeechKind.asr);
    final language = b.speech.language;
    final recognition = asr == null
        ? '本机 TinyASR · ${language == 'en' ? 'English' : '中文'}'
        : '将视频音轨分段发送给 ${asr.base}（${asr.model}）识别';
    final blocked = !local || active || prep['occupied'] == true;
    final supported = data['prepSupported'] == true;
    final label = ready
        ? context.tr('重新备课')
        : error != null
        ? context.tr('重试备课')
        : context.tr('开始备课');

    Future<void> configure() async {
      await openAndroidSettings(context, b, 'profile.api');
      if (mounted) await run('read');
    }

    return group(context.tr('陪看备课'), [
      if (stage != null) ...[
        ListTile(
          leading: const Icon(CupertinoIcons.sparkles),
          title: Text(stage),
          subtitle: Text(
            ready
                ? context.tr('成功后替换原解说。请保持应用在前台。')
                : context.tr('可以返回下载列表。请保持应用在前台。'),
          ),
        ),
        const LinearProgressIndicator(),
        TextButton(
          onPressed: () => run('cancelPrep', args: args),
          child: Text(context.tr('停止备课')),
        ),
      ] else ...[
        if (error != null)
          note(ready ? context.tr('{0}，原备课仍可使用。', [error]) : error),
        if (ready) ...[
          ListTile(
            leading: const Icon(CupertinoIcons.captions_bubble),
            title: Text(
              context.tr('{0} 条解说 · {1} 条对白', [
                prep["lines"],
                prep["dialogue"],
              ]),
            ),
            subtitle: Text(
              rigWatch
                  ? context.tr('角色会参考当前对白和画面解说，适时回应。普通播放不调用模型。')
                  : context.tr('可预览备课内容，离线播放不调用模型。'),
            ),
          ),
          if (prep['seconds'] != null)
            note(
              [
                context.tr('耗时 {0} 秒', [prep["seconds"]]),
                if (prep['tokens'] != null) '${prep["tokens"]} tokens',
              ].join(' · '),
            ),
          if (!rigWatch || !supported)
            note(context.tr('当前版本未启用 AI 陪看，仍可离线播放视频。'))
          else if (destination == null)
            button(context.tr('配置陪看模型'), configure)
          else
            button(
              context.tr('开启 AI 陪看'),
              () => confirm(
                context.tr('开启 AI 陪看'),
                context.tr(
                  '陪看时会把可用的片名、当前播放位置、近期对白和画面解说、内置角色小皮的设定与近期回应发送给 {0}，可能产生 API 费用。若已开启外部搜索，还会用片名向 SearXNG 查询背景。退出播放器后停止。',
                  [destination],
                ),
                'playPrepared',
                {...args, 'destination': destination},
              ),
            ),
          ExpansionTile(
            trailing: const HostExpansionArrow(),
            title: Text(context.tr('解说预览')),
            children: [
              for (final line in prep['preview'] as List)
                ListTile(
                  leading: Text(time(line['ms'])),
                  title: Text(line['text']),
                ),
            ],
          ),
        ],
        if (!supported)
          note(context.tr('当前版本或设备不支持生成解说。'))
        else if (blocked)
          note(
            !local
                ? context.tr('视频下载完成后即可生成解说。')
                : active
                ? context.tr('当前任务结束后即可备课。')
                : context.tr('另一个视频正在备课，请稍后再试。'),
          )
        else ...[
          if (!ready)
            ListTile(
              leading: const Icon(CupertinoIcons.sparkles),
              title: Text(context.tr('生成跟随画面的解说')),
              subtitle: Text(
                destination == null
                    ? context.tr('先配置支持图片和工具调用的自定义 API。')
                    : context.tr('识别对白 → 分析关键画面 → 生成解说和字幕\n{0}', [destination]),
              ),
            ),
          if (destination == null)
            button(context.tr('配置备课模型'), configure)
          else ...[
            note(recognition),
            TextButton.icon(
              icon: Icon(
                ready
                    ? CupertinoIcons.arrow_clockwise
                    : CupertinoIcons.sparkles,
              ),
              label: Text(label),
              onPressed: () => confirm(
                label,
                '$recognition。\n\n'
                    '${context.tr('识别后，将对白、关键帧、摘要以及可用的片名、简介、评论、弹幕和字幕发送给 {0}，可能产生 API 费用。', [destination])}'
                    '${context.tr('若已开启外部搜索，还会用片名向 SearXNG 查询背景。')}'
                    '${context.tr('\n\n请保持应用在前台。{0}', [ready ? context.tr('成功后会替换旧解说。') : ""])}',
                'prepare',
                {
                  ...args,
                  'destination': destination,
                  'asrConfig': asr,
                  'language': language,
                },
              ),
            ),
          ],
        ],
        if (ready)
          TextButton(
            onPressed: () => confirm(
              context.tr('删除备课'),
              context.tr('仅删除解说和字幕，保留视频和分析曲线。'),
              'deletePrep',
              args,
            ),
            child: Text(context.tr('删除备课')),
          ),
      ],
    ]);
  }

  Widget _curve(String label, List values) => Padding(
    padding: const EdgeInsets.fromLTRB(16, 8, 16, 12),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(label),
        const SizedBox(height: 8),
        SizedBox(
          height: 54,
          width: double.infinity,
          child: CustomPaint(
            painter: _VideoCurve(
              values.cast<num>(),
              Theme.of(context).colorScheme.primary,
              darkThreshold: false,
            ),
          ),
        ),
      ],
    ),
  );

  List<Widget> _detail(Map v) {
    final args = {'id': v['id']};
    final active = (v['downloading'] ?? v['active']) == true;
    final preparing = v['prep']?['stage'] != null;
    final analyzed = v['analysis'] == true;
    final analyzing = v['analyzing'] == true;
    final pageDownloads = data['pageDownloads'] == true;
    final local = v['local'] == true;
    final hooks = rows('hooks');
    final pending = v['pendingAnalysis'] as Map?;
    final saved = (pending?['plugins'] as List?)?.cast<String>().toSet();
    final available = hooks.map((h) => h['id'] as String).toSet();
    final selected = (plugins ?? saved ?? Set<String>.from(v['plugins']))
        .intersection(available);
    final needsAudio = hooks.any(
      (h) => h['audio'] == true && selected.contains(h['id']),
    );
    final model = data['audioModel'] as Map?;
    final audioReady = !pageDownloads || model?['installed'] == true;
    final includeSound =
        needsAudio ||
        (audioReady &&
            (sound ?? pending?['sound'] as bool? ?? v['sound'] as bool));
    final samePlan =
        saved != null &&
        saved.length == selected.length &&
        saved.containsAll(selected) &&
        pending?['sound'] == includeSound;
    final runnable =
        (!needsAudio || audioReady) && (includeSound || selected.isNotEmpty);
    final plan = {...args, 'sound': includeSound, 'plugins': selected.toList()};
    final extra = (v['extensionCurves'] as List?)?.cast<Map>() ?? const <Map>[];
    final resume = switch (v['state']) {
      '已暂停' => context.tr('继续原任务'),
      _ when !local => context.tr('重新下载'),
      String value when value.startsWith('部分失败') || value == '分析失败' =>
        context.tr('重试原任务'),
      _ => null,
    };
    return [
      group(context.tr('任务信息'), [
        ListTile(title: Text(v['title']), subtitle: Text(_summary(v))),
        if (active && v['percent'] >= 0)
          LinearProgressIndicator(value: (v['percent'] as num) / 100),
        if (v['afterDownload'] == true)
          TextButton(
            onPressed: () => run('dropPlan', args: args),
            child: Text(context.tr('取消自动分析')),
          ),
        if (local && !analyzing)
          button(context.tr('离线播放'), () => run('play', args: args)),
        if (analyzing)
          TextButton(
            onPressed: () => run('cancelAnalysis', args: args),
            child: Text(context.tr('停止分析')),
          )
        else if (active)
          TextButton(
            onPressed: () => run('pause', args: args),
            child: Text(context.tr('暂停')),
          )
        else if (!preparing && resume != null)
          TextButton(
            onPressed: () => run('resume', args: args),
            child: Text(resume),
          ),
      ]),
      if (v['prep'] case final Map prep) _preparation(v, prep, active, local),
      if (v['brightness'] case final Map trace)
        group(context.tr('画面亮度曲线'), [
          Padding(
            padding: const EdgeInsets.all(16),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  context.tr('共 {0} 帧 · 暗场 {1} 帧', [
                    trace["samples"],
                    trace["dark"],
                  ]),
                ),
                const SizedBox(height: 12),
                SizedBox(
                  height: 84,
                  width: double.infinity,
                  child: CustomPaint(
                    painter: _VideoCurve(
                      (trace['values'] as List).cast<num>(),
                      Theme.of(context).colorScheme.primary,
                    ),
                  ),
                ),
                const SizedBox(height: 6),
                Row(
                  mainAxisAlignment: MainAxisAlignment.spaceBetween,
                  children: [
                    const Text('0:00'),
                    Text(
                      Duration(
                        milliseconds: trace['duration'] as int,
                      ).toString().split('.').first,
                    ),
                  ],
                ),
              ],
            ),
          ),
        ]),
      if (extra.isNotEmpty)
        group(context.tr('扩展曲线'), [
          for (final curve in extra)
            _curve(curve['name'] as String, curve['values'] as List),
        ]),
      if (v['audioCurves'] case [List activity, List speech, List whisper])
        group(context.tr('声音曲线'), [
          for (final (label, values) in [
            (context.tr('声音活跃度'), activity),
            (context.tr('人声事件'), speech),
            (context.tr('呢喃'), whisper),
          ])
            _curve(label, values),
        ]),
      if (!preparing &&
          (pageDownloads
              ? local && (hooks.isNotEmpty || model != null)
              : active || local))
        group(active ? context.tr('本次分析') : context.tr('选择分析项'), [
          if (model != null && !audioReady)
            ListTile(
              title: Text(context.tr('声音分析模型')),
              subtitle: Text(
                model['downloading'] == true
                    ? context.tr('下载与校验中 · {0}%', [model["percent"]])
                    : model['failed'] == true
                    ? context.tr('下载或校验失败，可重新下载')
                    : context.tr('约 27 MB · 在本机分析'),
              ),
              trailing: TextButton(
                onPressed: active
                    ? null
                    : model['downloading'] == true
                    ? () => run('audioCancel')
                    : () => confirm(
                        context.tr('下载声音模型'),
                        context.tr('将从 Hugging Face 下载约 27 MB 模型，视频和音频只在本机处理。'),
                        'audioInstall',
                      ),
                child: Text(
                  model['downloading'] == true
                      ? context.tr('取消下载')
                      : context.tr('下载'),
                ),
              ),
            ),
          if (audioReady)
            SwitchListTile(
              title: Text(context.tr('声音分析')),
              subtitle: Text(
                needsAudio
                    ? context.tr('所选扩展需要声音曲线')
                    : pageDownloads
                    ? context.tr('使用已下载的模型在本机分析')
                    : context.tr('首次从 Hugging Face 下载约 27 MB，之后在本机分析'),
              ),
              value: includeSound,
              onChanged: active || needsAudio
                  ? null
                  : (value) => changePlan(() => sound = value),
            ),
          for (final hook in hooks)
            SwitchListTile(
              title: Text(hook['name']),
              subtitle: Text(
                hook['audio'] == true && !audioReady
                    ? model == null
                          ? context.tr('当前版本未启用声音分析')
                          : context.tr('请先下载声音分析模型')
                    : context.tr('读取{0} · 不联网', [hook["grant"]]),
              ),
              value: selected.contains(hook['id']),
              onChanged:
                  active ||
                      (hook['audio'] == true &&
                          !audioReady &&
                          !selected.contains(hook['id']))
                  ? null
                  : (value) => changePlan(() {
                      plugins = value
                          ? {...selected, hook['id'] as String}
                          : ({...selected}..remove(hook['id']));
                    }),
            ),
          if (!active && pending != null) ...[
            note(
              samePlan
                  ? context.tr('继续时会复用已保存的采样和声音分数。')
                  : context.tr('分析项已变化或不可用。恢复原选择和模型后可继续。'),
            ),
            button(
              context.tr('继续分析'),
              samePlan && runnable
                  ? () => run('redo', args: {...plan, 'continueAnalysis': true})
                  : null,
            ),
          ],
          if (!active)
            button(
              pending != null
                  ? context.tr('从头分析')
                  : analyzed
                  ? context.tr('重新分析')
                  : context.tr('开始分析'),
              !runnable
                  ? null
                  : () => pending != null
                        ? confirm(
                            context.tr('从头分析'),
                            context.tr('将清除未完成的进度。成功后替换已有曲线。'),
                            'redo',
                            plan,
                          )
                        : analyzed
                        ? confirm(
                            context.tr('重新分析'),
                            context.tr('将用所选分析项替换原有分析结果，视频会保留。'),
                            'redo',
                            plan,
                          )
                        : run('redo', args: plan),
            ),
        ]),
      if (!active && !preparing)
        group(context.tr('存储管理'), [
          if (analyzed || pending != null)
            ListTile(
              title: Text(context.tr('仅删除分析')),
              onTap: () => confirm(
                context.tr('仅删除分析'),
                context.tr('删除曲线和分析缓存，保留视频。'),
                'analysis',
                args,
              ),
            ),
          ListTile(
            title: Text(context.tr('全部删除')),
            onTap: () => confirm(
              context.tr('全部删除'),
              data['pageDownloads'] == true
                  ? context.tr('将移除本条任务和已下载内容，无法撤销。')
                  : context.tr('删除本条任务、视频、备课和分析结果，无法撤销。'),
              data['pageDownloads'] == true && !local ? 'discard' : 'delete',
              args,
            ),
          ),
        ]),
    ];
  }
}

class _VideoCurve extends CustomPainter {
  const _VideoCurve(this.values, this.color, {this.darkThreshold = true});
  final bool darkThreshold;
  final List<num> values;
  final Color color;
  @override
  void paint(Canvas canvas, Size size) {
    if (values.isEmpty) return;
    final step = size.width / values.length;
    final bars = Paint()..color = color;
    final threshold = Paint()
      ..color = color.withValues(alpha: .4)
      ..strokeWidth = 1;
    final baseline = size.height * .8;
    if (darkThreshold) {
      canvas.drawLine(
        Offset(0, baseline),
        Offset(size.width, baseline),
        threshold,
      );
    }
    for (var i = 0; i < values.length; i++) {
      final height = values[i].clamp(0, 1) * size.height;
      canvas.drawRect(
        Rect.fromLTWH(i * step, size.height - height, step * .9, height),
        bars,
      );
    }
  }

  @override
  bool shouldRepaint(_VideoCurve oldDelegate) =>
      oldDelegate.values != values ||
      oldDelegate.color != color ||
      oldDelegate.darkThreshold != darkThreshold;
}
