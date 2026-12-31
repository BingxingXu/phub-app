part of 'android_settings.dart';

extension _VideoSettings on _SettingsState {
  PhubMediaController get _media => b.videos.media;

  Future<_Data> _videoAction(
    String action,
    _Data args, {
    required bool silent,
  }) async {
    final id = args['id'] as String?;
    final player = _media.player;
    if (args['sessionId'] != null && args['sessionId'] != player.session?.id) {
      throw PlatformException(code: 'stale_session');
    }
    switch (action) {
      case 'read':
        return silent ? _media.poll() : _media.read();
      case 'download':
        return _media.download(id!, wifi: args['wifi']);
      case 'import':
        return _media.installExtension();
      case 'uninstall':
        return _media.uninstallExtension(args['extension']);
      case 'analyze':
        return b.videos.analyze(
          id!,
          args['plan'],
          restart: args['restart'] != false,
          speech: b.speech,
          destination: args['destination'],
          config: args['asrConfig'],
          language: args['language'],
        );
      case 'cancel':
        try {
          return await _media.cancel(
            id!,
            jobId: args['jobId'],
            preparing: args['preparing'] == true,
            legacyPause: data['pageDownloads'] != true,
          );
        } on StateError {
          throw PlatformException(code: 'stale_job');
        }
      case 'removeTrack':
        return _media.removeOutput(id!, args['producer']);
      case 'connect':
        final source = args['source'] as MediaSource;
        if (_media.authorizedSource != source) {
          throw PlatformException(code: 'stale_session');
        }
        await _media.open(source);
        return data;
      case 'play':
      case 'playPrepared':
        final grant = action == 'playPrepared'
            ? WatchGrant(
                roleId: args['roleId'],
                destination: args['destination'],
              )
            : null;
        if (grant != null && player.downloadId == id) {
          await player.watch(grant);
          return data;
        }
        final result = await _media.open(
          MediaSource.download(id!),
          grant: grant,
        );
        return result.containsKey('videos') ? result : data;
      case 'stopWatch':
        await player.watch(null);
        return data;
      case 'command':
        await player.command(args['command']);
        return data;
      case 'close':
        await player.close();
        return data;
      case 'inspect':
        return b.androidCall('hostSettings', {
          'page': page,
          'action': action,
          ...args,
        });
      default:
        return _media.updateLibrary(action, id: id);
    }
  }

  String _extensionName(AnalysisExtension ext) =>
      ext.bundled ? context.tr(ext.name) : _pageText(ext.name, 64);

  String _extensionDescription(AnalysisExtension ext, {bool required = false}) {
    if (!ext.enabled) return context.tr('此设备暂不支持这项功能。');
    if (ext.id == preparationId) {
      if (required) return context.tr('所选扩展需要备课轨道');
      if (widget.videoId == null) return context.tr('ASR + 大模型 · 对白、画面解说和分段摘要');
      return data['destination'] == null
          ? context.tr('先配置支持图片和工具调用的自定义 API。')
          : context.tr('ASR + 大模型 · {0}', [data['destination']]);
    }
    if (ext.id == audioId) {
      if (required) return context.tr('所选扩展需要声音曲线');
      return _audioInstalled
          ? context.tr('使用已下载的模型在本机分析')
          : context.tr('首次从 Hugging Face 下载约 27 MB，之后在本机分析');
    }
    return context.tr('v{0} · 读取{1} · 不联网', [
      ext.version,
      [ext.grant, ...ext.inputs].join(' · '),
    ]);
  }

  bool get _audioInstalled =>
      data['audioModel']?['installed'] == true || data['audioCached'] == true;

  bool _requiresAudioDownload(AnalysisPlan plan) =>
      plan.selected.contains(audioId) &&
      data['pageDownloads'] != true &&
      !_audioInstalled &&
      _media.supportsSessions;

  Future<void> _startPlan(
    _Data args,
    bool ready, {
    bool pending = false,
    bool replace = false,
  }) {
    final plan = args['plan'] as AnalysisPlan;
    if (plan.prepare) return _startPreparation(args, ready);
    final audio = _requiresAudioDownload(plan);
    if (audio || pending || replace) {
      return confirm(
        context.tr(
          pending
              ? '从头分析'
              : replace
              ? '重新分析'
              : '下载声音模型',
        ),
        [
          if (pending)
            context.tr('将清除未完成的进度。成功后替换已有曲线。')
          else if (replace)
            context.tr('仅更新选中的轨道，视频和其他轨道会保留。'),
          if (audio) context.tr('将从 Hugging Face 下载约 27 MB 模型，视频和音频只在本机处理。'),
          if (_media.supportsSessions) _selectedNames(plan),
        ].join('\n\n'),
        'analyze',
        args,
      );
    }
    return run('analyze', args: args);
  }

  String get _reuseAudioHint => context.tr('将使用此视频已有的声音结果，无需重新运行声音模型。');

  String _selectedNames(AnalysisPlan plan) => [
    plan.selected.map((id) => _extensionName(_media.registry[id]!)).join(' · '),
    if (plan.reuseAudio) _reuseAudioHint,
  ].join('\n\n');

  Widget _playback([Map? video]) {
    final player = _media.player;
    return StreamBuilder<PlayerEvent>(
      stream: player.events,
      builder: (c, snapshot) {
        final online = video == null;
        final source = _media.authorizedSource;
        if (online && source == null) {
          return snapshot.hasError
              ? note(context.tr('应用状态已断开，请刷新'))
              : const SizedBox.shrink();
        }
        final state = player.state;
        final connected = online
            ? player.authorizedSourceId == source!.id
            : player.downloadId == video['id'];
        if (!connected || state == null) {
          return Column(
            children: [
              if (snapshot.hasError) note(context.tr('应用状态已断开，请刷新')),
              if (online)
                button(context.tr('连接当前播放器'), () async {
                  final args = {'source': source};
                  if (player.downloadId != null) {
                    return confirm(
                      context.tr('连接当前播放器'),
                      context.tr('将关闭离线播放器，连接当前视频。'),
                      'connect',
                      {...args, 'sessionId': player.session!.id},
                    );
                  }
                  return run('connect', args: args);
                })
              else
                button(
                  context.tr('离线播放'),
                  () => run('play', args: {'id': video['id']}),
                ),
            ],
          );
        }
        final session = {'sessionId': state.sessionId};
        void command(MediaCommand cmd) =>
            run('command', args: {...session, 'command': cmd});
        final role = rows('watchRoles')
            .where((r) => r['id'] == state.roleId)
            .firstOrNull;
        return Column(
          children: [
            if (state.error != null) note(context.tr('播放失败')),
            if (online) Text(context.tr('当前播放器')),
            if (!online && role != null)
              Text(context.tr('正在陪看 · {0}', [role['name']])),
            if (state.durationMs > 0)
              _PlaybackSlider(
                key: ValueKey(state.sessionId),
                state: state,
                seek: (position) => command(MediaCommand.seek(position)),
              ),
            Text('${time(state.positionMs)} / ${time(state.durationMs)}'),
            Wrap(
              alignment: WrapAlignment.center,
              children: [
                IconButton(
                  tooltip: context.tr(state.playing ? '暂停' : '播放'),
                  icon: Icon(
                    state.playing
                        ? CupertinoIcons.pause_fill
                        : CupertinoIcons.play_fill,
                  ),
                  onPressed: () => command(
                    state.playing
                        ? const MediaCommand.pause()
                        : const MediaCommand.play(),
                  ),
                ),
                PopupMenuButton<double>(
                  tooltip: context.tr('倍速'),
                  icon: const Icon(CupertinoIcons.speedometer),
                  itemBuilder: (_) => [
                    for (final speed in [0.5, 1.0, 1.5, 2.0])
                      PopupMenuItem(value: speed, child: Text('$speed×')),
                  ],
                  onSelected: (speed) => command(MediaCommand.speed(speed)),
                ),
                PopupMenuButton<double>(
                  tooltip: context.tr('音量'),
                  icon: const Icon(CupertinoIcons.speaker_2_fill),
                  itemBuilder: (_) => [
                    for (final level in [0, 25, 50, 75, 100])
                      PopupMenuItem(value: level / 100, child: Text('$level%')),
                  ],
                  onSelected: (level) => command(MediaCommand.volume(level)),
                ),
                if (!online && state.roleId != null)
                  TextButton(
                    onPressed: () => run('stopWatch', args: session),
                    child: Text(context.tr('停止陪看')),
                  ),
                TextButton(
                  onPressed: () => run('close', args: session),
                  child: Text(context.tr(online ? '断开控制' : '关闭播放器')),
                ),
              ],
            ),
          ],
        );
      },
    );
  }

  Future<void> _showTracks(String id) async {
    final media = _media;
    final request = media.listTracks(id);
    final track = await showDialog<MediaTrack>(
      context: context,
      builder: (c) => SimpleDialog(
        title: Text(c.tr('分析结果')),
        children: [
          FutureBuilder<TrackList>(
            future: request,
            builder: (c, snapshot) {
              if (snapshot.hasError) return note(c.tr('读取失败'));
              if (!snapshot.hasData) return const LinearProgressIndicator();
              final tracks = snapshot.requireData.tracks;
              if (tracks.isEmpty) return note(c.tr('暂无内容'));
              return Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  for (final track in tracks)
                    ListTile(
                      title: Text(track.name),
                      subtitle: Text(
                        '${track.producer} · ${track.kind.name} · ${track.count}',
                      ),
                      trailing: const Icon(CupertinoIcons.chevron_forward),
                      onTap: () => Navigator.pop(c, track),
                    ),
                ],
              );
            },
          ),
          TextButton(
            onPressed: () => Navigator.pop(c),
            child: Text(c.tr('关闭')),
          ),
        ],
      ),
    );
    if (track == null || !mounted || b.scope != scope) return;
    var start = 0, offset = 0;
    const step = 60000;
    // Only keep cursors for this minute, never the entries of preceding pages.
    final previous = <int>[];
    int end() => (start + step).clamp(1, track.durationMs + 1);
    Future<TrackPreviewPage> load() => media.previewPage(
      track,
      startMs: start,
      endMs: end(),
      limit: 64,
      offset: offset,
    );
    var requestPage = load();
    await showDialog<void>(
      context: context,
      builder: (c) => StatefulBuilder(
        builder: (c, update) {
          final current = requestPage;
          void move(int minute, [int cursor = 0]) {
            // The user can tap twice before the disabled button is rebuilt.
            if (!mounted || b.scope != scope || current != requestPage) return;
            update(() {
              if (minute != start) {
                previous.clear();
              } else if (cursor > offset) {
                previous.add(offset);
              } else if (cursor < offset) {
                previous.removeLast();
              }
              start = minute;
              offset = cursor;
              requestPage = load();
            });
          }

          return FutureBuilder<TrackPreviewPage>(
            // A new request starts with no retained rows or scroll position.
            key: ObjectKey(current),
            future: current,
            builder: (c, snapshot) {
              final list = snapshot.data?.entries;
              final next = snapshot.data?.nextOffset;
              final back = previous.lastOrNull;
              final paged = next != null || back != null;
              return AlertDialog(
                scrollable: true,
                title: Text(track.name),
                content: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Row(
                      mainAxisAlignment: MainAxisAlignment.spaceBetween,
                      children: [
                        IconButton(
                          tooltip: c.tr('上一段'),
                          icon: const Icon(CupertinoIcons.chevron_back),
                          onPressed: start == 0
                              ? null
                              : () => move(start - step),
                        ),
                        Flexible(
                          child: Text(
                            start == track.durationMs
                                ? time(start)
                                : '${time(start)} – ${time(end())}',
                          ),
                        ),
                        IconButton(
                          tooltip: c.tr('下一段'),
                          icon: const Icon(CupertinoIcons.chevron_forward),
                          onPressed: end() > track.durationMs
                              ? null
                              : () => move(end()),
                        ),
                      ],
                    ),
                    if (snapshot.hasError)
                      note(c.tr('读取失败'))
                    else if (list == null)
                      const LinearProgressIndicator()
                    else if (list.isEmpty)
                      note(c.tr('暂无内容'))
                    else ...[
                      if (paged)
                        Text(
                          c.tr('第 {0}–{1} 条', [
                            offset + 1,
                            offset + list.length,
                          ]),
                        ),
                      if (track.kind == TrackKind.curve)
                        _curve(
                          list.length == 1
                              ? '${time(list.first.startMs)} · ${(list.first.value! * 100).round()}%'
                              : '${time(list.first.startMs)} – ${time(list.last.startMs)}',
                          [for (final row in list) row.value!],
                        ),
                      for (final row in list)
                        if (row.text?.isNotEmpty == true)
                          ListTile(
                            leading: Text(time(row.startMs)),
                            title: Text(_pageText(row.text, 320)),
                          ),
                    ],
                  ],
                ),
                actions: [
                  if (snapshot.hasError)
                    TextButton(
                      onPressed: () => move(start, offset),
                      child: Text(c.tr('重试')),
                    ),
                  if (paged) ...[
                    TextButton(
                      onPressed:
                          back == null ||
                              snapshot.connectionState != ConnectionState.done
                          ? null
                          : () => move(start, back),
                      child: Text(c.tr('上一页')),
                    ),
                    TextButton(
                      onPressed: next == null ? null : () => move(start, next),
                      child: Text(c.tr('下一页')),
                    ),
                  ],
                  TextButton(
                    onPressed: () => Navigator.pop(c),
                    child: Text(c.tr('关闭')),
                  ),
                ],
              );
            },
          );
        },
      ),
    );
  }

  String _summary(Map v) => [
    context.tr(v['state']),
    if (v['prep']?['stage'] == null &&
        (v['analyzing'] == true || (v['downloading'] ?? v['active']) == true) &&
        v['percent'] >= 0)
      '${v["percent"]}%',
    if (v['bytes'] > 0) _size(v['bytes']),
    if (v['prep'] case final Map prep)
      if (prep['stage'] != null)
        context.tr(_media.supportsSessions ? '分析中 · {0}' : '备课中 · {0}', [
          prep["stage"],
        ])
      else if (prep['error'] != null)
        if (_media.supportsSessions)
          context.tr(
            prep['error'] == '分析已停止' || prep['error'] == '备课已停止'
                ? '分析已停止'
                : '分析失败',
          )
        else
          prep['error'] == '备课已停止' ? context.tr('已停止备课') : context.tr('备课失败')
      else if (prep['ready'] == true)
        context.tr('已备课')
      else if (v['local'] == true && data['prepSupported'] == true)
        context.tr('可备课'),
    if (v['pendingAnalysis'] != null || v['interruptedAnalysis'] == true)
      context.tr('有未完成的分析'),
    if (v['tracks'] > 0) context.tr('{0} 条轨道', [v["tracks"]]),
  ].join(' · ');

  Future<void> _download(String candidate) async {
    final networkConstraint = data['networkConstraint'] == true;
    var wifi = true;
    final args = await showDialog<_Data>(
      context: context,
      builder: (c) => StatefulBuilder(
        builder: (context, update) {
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
      if (_media.authorizedSource != null) _playback(),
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
              if (_videoDetailOpen) return;
              _videoDetailOpen = true;
              poll?.cancel();
              try {
                await pushProfilePage<void>(
                  context,
                  'profile.videoDetail',
                  (_) => _SettingsPage(b, page, videoId: v['id']),
                );
                await _videoRefresh?.future;
              } finally {
                _videoDetailOpen = false;
              }
              if (mounted) await run('read');
            },
          ),
      ]),
      if (_media.listExtensions().isNotEmpty || data['extensions'] == true)
        group(context.tr('分析扩展'), [
          for (final extension in _media.listExtensions())
            ListTile(
              title: Text(_extensionName(extension)),
              subtitle: Text(_extensionDescription(extension)),
              trailing: extension.bundled
                  ? Text(context.tr('内置'))
                  : IconButton(
                      tooltip: context.tr('移除扩展'),
                      onPressed: () => confirm(
                        context.tr('移除扩展'),
                        context.tr('保留视频和已有曲线，尚未完成的任务将无法再使用「{0}」。', [
                          extension.name,
                        ]),
                        'uninstall',
                        {'extension': extension},
                      ),
                      icon: const Icon(CupertinoIcons.trash),
                    ),
            ),
          if (data['extensions'] == true)
            button(context.tr('导入 MiniService 扩展'), () => run('import')),
        ]),
    ];
  }

  Widget _preparation(Map v, Map prep) {
    final args = {'id': v['id']};
    final stage = prep['stage'];
    final ready = prep['ready'] == true;
    final rigWatch = data['rigWatch'] == true;
    final error = prep['error'];
    final destination = data['destination'];
    final roles = rows('watchRoles');
    final switching =
        _media.player.downloadId == v['id'] &&
        _media.player.state?.roleId != null;
    final watchAction = context.tr(switching ? '切换陪看角色' : '开启 AI 陪看');
    final role = watchRoleId == null
        ? roles.firstOrNull
        : roles.where((r) => r['id'] == watchRoleId).firstOrNull;
    final supported = data['prepSupported'] == true;
    Future<void> configure() async {
      await openAndroidSettings(context, b, 'profile.api');
      if (mounted) await run('read');
    }

    return group(
      context.tr(_media.supportsSessions && stage != null ? '本次分析' : '陪看备课'),
      [
        if (stage != null) ...[
          ListTile(
            leading: const Icon(CupertinoIcons.sparkles),
            title: Text(stage),
            subtitle: Text(
              ready && !_media.supportsSessions
                  ? context.tr('成功后替换原解说。请保持应用在前台。')
                  : context.tr('可以返回下载列表。请保持应用在前台。'),
            ),
          ),
          const LinearProgressIndicator(),
          TextButton(
            onPressed: () => run(
              'cancel',
              args: {...args, 'preparing': true, 'jobId': v['jobId']},
            ),
            child: Text(context.tr(_media.supportsSessions ? '停止分析' : '停止备课')),
          ),
        ] else ...[
          if (error != null && !_media.supportsSessions)
            note(ready ? context.tr('{0}，原备课仍可使用。', [error]) : error),
          if (ready || v['watchReady'] == true) ...[
            if (!ready)
              note(context.tr('角色会参考当前播放位置已出现的轨道内容。普通播放不调用模型。'))
            else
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
            if (rigWatch && roles.isNotEmpty)
              ListTile(
                title: Text(context.tr('陪看角色')),
                subtitle: Text(role?['name'] ?? context.tr('请选择已安装的角色')),
                trailing: const Icon(CupertinoIcons.chevron_right),
                onTap: () async {
                  final id = await showDialog<String>(
                    context: context,
                    builder: (c) => SimpleDialog(
                      title: Text(context.tr('陪看角色')),
                      children: [
                        for (final card in roles)
                          SimpleDialogOption(
                            onPressed: () => Navigator.pop(c, card['id']),
                            child: Text(card['name']),
                          ),
                      ],
                    ),
                  );
                  if (mounted && id != null) changePlan(() => watchRoleId = id);
                },
              ),
            if (!rigWatch || !supported)
              note(context.tr('当前版本未启用 AI 陪看，仍可离线播放视频。'))
            else if (role == null)
              note(context.tr('请选择已安装的角色'))
            else if (destination == null)
              button(context.tr('配置陪看模型'), configure)
            else
              button(
                watchAction,
                () => confirm(
                  watchAction,
                  context.tr(
                        '陪看时会把可用的片名、当前播放位置、近期对白、画面解说、分析轨道、{1}的设定与近期回应发送给 {0}，可能产生 API 费用。若已开启外部搜索，还会用片名向 SearXNG 查询背景。退出播放器后停止。',
                        [destination, role['name']],
                      ) +
                      (switching
                          ? context.tr('播放中切换角色会清除上一位角色的对话记录，播放位置保持不变。')
                          : ''),
                  'playPrepared',
                  {...args, 'destination': destination, 'roleId': role['id']},
                ),
              ),
            if (!_media.supportsSessions && prep['preview'] is List)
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
          if (ready && !_media.supportsSessions)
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
      ],
    );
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

  Future<void> _startPreparation(_Data plan, bool ready) {
    final destination = data['destination'];
    final asr = b.speech.active(SpeechKind.asr);
    final language = b.speech.language;
    final selected = plan['plan'] as AnalysisPlan;
    final audio = _requiresAudioDownload(selected);
    final recognition = asr == null
        ? context.tr('本机 TinyASR · {0}', [language == 'en' ? 'English' : '中文'])
        : context.tr('将视频音轨分段发送给 {0}（{1}）识别', [asr.base, asr.model]);
    return confirm(
      context.tr('AI 备课'),
      '${_selectedNames(selected)}\n\n$recognition。\n\n'
          "${audio ? context.tr('首次从 Hugging Face 下载约 27 MB，之后在本机分析') : ''}"
          '${context.tr('识别后，将对白、关键帧、摘要以及可用的片名、简介、评论、弹幕和字幕发送给 {0}，可能产生 API 费用。', [destination])}'
          '${context.tr('若已开启外部搜索，还会用片名向 SearXNG 查询背景。')}'
          '${context.tr('\n\n请保持应用在前台。{0}', [ready ? context.tr('成功后会替换旧解说。') : ""])}',
      'analyze',
      {
        ...plan,
        'destination': destination,
        'asrConfig': asr,
        'language': language,
      },
    );
  }

  List<Widget> _detail(Map v) {
    final args = {'id': v['id']};
    final active =
        v['active'] == true ||
        v['downloading'] == true ||
        v['analyzing'] == true;
    final preparing = v['prep']?['stage'] != null;
    final analyzed = v['analysis'] == true;
    final error = _pageText(
      v['error'] ?? (_media.supportsSessions ? (v['prep']?['error']) : null),
      200,
    );
    final failed = error.isNotEmpty || (v['state'] as String).contains('失败');
    final analyzing =
        v['analyzing'] == true || (active && v['local'] == true && !preparing);
    final pageDownloads = data['pageDownloads'] == true;
    final local = v['local'] == true;
    final registry = _media.registry;
    final extensions = registry.extensions;
    final pending = v['pendingAnalysis'] as Map?;
    final interrupted = pending != null || v['interruptedAnalysis'] == true;
    final saved = pending == null
        ? null
        : <String>{
            for (final id
                in (pending['selected'] ?? pending['plugins'] ?? const [])
                    as List)
              registry.canonical(id),
            if (pending['sound'] == true) audioId,
          };
    final requested = (plugins ?? saved ?? <String>{})
        .where((id) => registry[id] != null)
        .toSet();
    final hasPrep = v['prep']?['ready'] == true;
    final canReuse =
        local && _media.supportsSessions && v['audioReusable'] == true;
    AnalysisPlan configure(Iterable<String> ids) =>
        registry.configure(ids, prepared: hasPrep, audioReady: canReuse);
    final selection = configure(requested);
    final selected = selection.selected;
    final model = data['audioModel'] as Map?;
    final canRunAudioModel = !pageDownloads || model?['installed'] == true;
    final canPrepare =
        data['prepSupported'] == true &&
        data['destination'] != null &&
        v['prep']?['occupied'] != true;
    bool canRun(AnalysisPlan plan) =>
        plan.runnable &&
        (!plan.selected.contains(audioId) || canRunAudioModel) &&
        (!plan.reuseAudio || canReuse) &&
        (!plan.prepare || canPrepare) &&
        data['analysisBusy'] != true;
    final runnable = canRun(selection);
    final samePlan =
        saved != null &&
        saved.length == selected.length &&
        saved.containsAll(selected) &&
        (!_media.supportsSessions ||
            (pending?['reuseAudio'] == true) == selection.reuseAudio &&
                _media.canResume(v['id'], selection));
    final plan = {...args, 'plan': selection};
    final producers = (v['producers'] as List? ?? const []).cast<Map>();
    Widget output(Map producer) {
      final id = producer['id'] as String;
      final single = configure([id]);
      final name = _pageText(producer['name'], 64);
      return ListTile(
        title: Text(context.tr('分析结果 · {0}', [name])),
        trailing: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            if (registry[id] != null)
              IconButton(
                tooltip: context.tr('重新分析此项'),
                icon: const Icon(CupertinoIcons.refresh),
                onPressed: !canRun(single)
                    ? null
                    : () => _startPlan(
                        {...args, 'plan': single},
                        hasPrep,
                        pending: interrupted,
                        replace: true,
                      ),
              ),
            IconButton(
              tooltip: context.tr('删除轨道'),
              icon: const Icon(CupertinoIcons.trash),
              onPressed: () => confirm(
                context.tr('删除轨道'),
                context.tr('仅删除「{0}」生成的轨道。', [name]),
                'removeTrack',
                {...args, 'producer': id},
              ),
            ),
          ],
        ),
      );
    }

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
        if (error.isNotEmpty && error != v['state']) note(context.tr(error)),
        if (_media.supportsSessions && failed && local && !active && !preparing)
          note(context.tr('请重新选择需要分析的项目。已完成的其他轨道会保留。')),
        if (active && !preparing && v['percent'] >= 0)
          LinearProgressIndicator(value: (v['percent'] as num) / 100),
        if (!local && v['prep'] != null) note(context.tr('视频下载完成后即可生成解说。')),
        if (local && !analyzing) _playback(v),
        if (analyzing && !preparing)
          TextButton(
            onPressed: () =>
                run('cancel', args: {...args, 'jobId': v['jobId']}),
            child: Text(context.tr('停止分析')),
          )
        else if (active && !preparing)
          TextButton(
            onPressed: () => run('pause', args: args),
            child: Text(context.tr('暂停')),
          )
        else if (!preparing &&
            resume != null &&
            (!local || !_media.supportsSessions))
          TextButton(
            onPressed: () => run('resume', args: args),
            child: Text(resume),
          ),
      ]),
      if (hasPrep ||
          preparing ||
          (!_media.supportsSessions && v['prep']?['error'] != null) ||
          v['watchReady'] == true)
        _preparation(v, v['prep'] ?? const {}),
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
                      Duration(milliseconds: trace['duration'] as int)
                          .toString()
                          .split('.')
                          .first,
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
      if (local &&
          _media.supportsSessions &&
          (hasPrep || analyzed || v['tracks'] > 0))
        group(context.tr('分析结果'), [
          button(context.tr('查看轨道'), () => _showTracks(v['id'])),
        ]),
      if (!preparing && local && extensions.isNotEmpty)
        group(active ? context.tr('本次分析') : context.tr('选择分析项'), [
          for (final ext in extensions)
            SwitchListTile(
              title: Text(_extensionName(ext)),
              subtitle: Text(
                _extensionDescription(
                  ext,
                  required:
                      selected.contains(ext.id) && !requested.contains(ext.id),
                ),
              ),
              value: selected.contains(ext.id),
              onChanged:
                  active ||
                      analyzing ||
                      !ext.enabled ||
                      (selected.contains(ext.id) &&
                          !requested.contains(ext.id)) ||
                      (ext.id == preparationId && !canPrepare) ||
                      (!canRunAudioModel &&
                          !requested.contains(ext.id) &&
                          (ext.id == audioId ||
                              !canReuse && ext.requires.contains(audioId)))
                  ? null
                  : (value) => changePlan(() {
                      plugins = value
                          ? {...requested, ext.id}
                          : ({...requested}..remove(ext.id));
                    }),
            ),
          if (canReuse && selection.reuseAudio) note(_reuseAudioHint),
          if (data['prepSupported'] == true &&
              data['destination'] == null &&
              registry[preparationId] != null)
            button(context.tr('配置备课模型'), () async {
              await openAndroidSettings(context, b, 'profile.api');
              if (mounted) await run('read');
            }),
          if (model != null && !canRunAudioModel)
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
          if (selection.unavailable.isNotEmpty)
            note(context.tr('分析项已变化或不可用。恢复原选择和模型后可继续。')),
          if (!active && interrupted) ...[
            note(
              samePlan
                  ? context.tr('继续时会复用已保存的采样和声音分数。')
                  : context.tr('分析项已变化或不可用。恢复原选择和模型后可继续。'),
            ),
            button(
              context.tr('继续分析'),
              samePlan && runnable
                  ? () => _startPlan({...plan, 'restart': false}, hasPrep)
                  : null,
            ),
          ],
          if (!active)
            button(
              interrupted
                  ? context.tr('从头分析')
                  : failed && _media.supportsSessions
                  ? context.tr('重试分析')
                  : analyzed
                  ? context.tr('重新分析')
                  : context.tr('开始分析'),
              !runnable
                  ? null
                  : () => _startPlan(
                      plan,
                      hasPrep,
                      pending: interrupted,
                      replace: analyzed,
                    ),
            ),
        ]),
      if (!active && !preparing && !analyzing)
        group(context.tr('存储管理'), [
          for (final producer in [
            ...producers,
            if (_media.supportsSessions &&
                hasPrep &&
                !producers.any((p) => p['id'] == preparationId))
              {'id': preparationId, 'name': context.tr('AI 备课')},
          ])
            output(producer),
          if (!_media.supportsSessions && (analyzed || pending != null))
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

/// The native clock continues while dragging. Commit only the final point.
class _PlaybackSlider extends StatefulWidget {
  const _PlaybackSlider({super.key, required this.state, required this.seek});
  final PlayerEvent state;
  final ValueChanged<int> seek;
  @override
  State<_PlaybackSlider> createState() => _PlaybackSliderState();
}

class _PlaybackSliderState extends State<_PlaybackSlider> {
  double? pending;
  @override
  Widget build(BuildContext context) {
    final state = widget.state;
    final position = (pending ?? state.positionMs).clamp(0, state.durationMs);
    return Slider(
      max: state.durationMs.toDouble(),
      value: position.toDouble(),
      onChanged: (value) => setState(() => pending = value),
      onChangeEnd: (value) {
        setState(() => pending = null);
        widget.seek(value.round());
      },
    );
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
