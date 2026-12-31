part of 'android_roles.dart';

class _Editor extends StatefulWidget {
  const _Editor(this.bridge, this.id, {this.imported});
  final _Data? imported;
  final _RoleBridge bridge;
  final String? id;
  @override
  State<_Editor> createState() => _EditorState();
}

class _EditorState extends State<_Editor> {
  _RoleBridge get api => widget.bridge;
  final name = TextEditingController();
  final prompt = TextEditingController();
  final scenario = TextEditingController();
  final greeting = TextEditingController();
  _Data? data;
  String? error;
  String photoChange = 'keep';
  bool get canModel => api.basic && avatarAvailable;
  bool modelReady = false;
  String? modelChange;
  Future<void> discard(_RoleBridge bridge, String? token) async {
    if (token == null || !bridge.current) return;
    try {
      await bridge.b.avatar('discard', {'token': token});
    } on PlatformException {
      /* The native owner may already be closed. */
    }
  }

  bool busy = false, saved = false;

  @override
  void initState() {
    super.initState();
    begin();
  }

  @override
  void dispose() {
    if (!api.basic && !saved && data != null) {
      unawaited(api.release('close', data!['draft']));
    }
    if (canModel && !saved) unawaited(discard(api, data?['token']));
    name.dispose();
    prompt.dispose();
    scenario.dispose();
    greeting.dispose();
    super.dispose();
  }

  Future<void> begin() async {
    if (busy) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      final initial = await api.call('begin', {
        if (widget.id != null) 'id': widget.id,
      });
      if (!mounted) {
        if (!api.basic) await api.release('close', initial['draft']);
        return;
      }
      if (api.basic && api.b.supports('roleVoice')) {
        final settings = await api.b.androidCall('hostSettings', {
          'page': 'profile.voice',
          'action': 'read',
        });
        if (!mounted || !api.current) return;
        final choices = <Map<String, dynamic>>[];
        for (final model in _rows(settings['voices'])) {
          final id = model['id'] as String;
          if (model['installed'] != true || model['role'] != true) {
            continue;
          }
          choices.add({'key': id, 'label': voiceName(context, model)});
          if (model['sample'] == true) {
            for (final ref in _rows(settings['samples'] ?? const [])) {
              choices.add({
                'key': '$id:${ref["id"]}',
                'label': voiceName(context, model, ref['name']),
              });
            }
          }
        }
        initial['voices'] = choices;
        initial['defaultVoice'] = settings['label'];
        if (!choices.any((choice) => choice['key'] == initial['voice'])) {
          initial['voice'] = '';
        }
      }
      if (canModel && widget.id != null) {
        try {
          final avatar = await api.b.avatar('read', {'id': widget.id});
          if (!mounted || !api.current) return;
          if (avatar['zip'] != null) {
            modelChange = 'keep';
            initial.addAll(avatar);
            initial['model'] = context.tr('已保存的动态形象');
          }
        } on PlatformException {
          if (!mounted || !api.current) return;
          // Keep the previous selection on unrelated profile edits.
        }
      }
      if (widget.imported case final fields?) {
        // Imported scenes belong to chat only. Never persist them as part
        // of the persona shared with games.
        initial.addAll(fields);
      }
      data = initial;
      name.text = initial['name'];
      prompt.text = initial['prompt'];
      scenario.text = initial['scenario'] ?? '';
      greeting.text = initial['greeting'] ?? '';
    } catch (e) {
      error = businessError(e);
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> change(String action) async {
    final value = data;
    if (busy || value == null) return;
    final fields = action != 'save'
        ? const {}
        : normalizeRoleEdit(
            name: name.text,
            prompt: prompt.text,
            scenario: scenario.text,
            greeting: greeting.text,
            original: value['original'] ?? '',
            originalScenario: value['originalScenario'] ?? '',
          );
    if (fields['error'] case final String key) {
      setState(
        () => error = key == 'name'
            ? context.tr('请输入 1 至 64 个字符的角色名称。')
            : context.tr('提示词和场景各限 2,000 个字符，开场白上限为 8,000 个字符。'),
      );
      return;
    }
    setState(() {
      busy = true;
      error = null;
    });
    try {
      if (canModel && action == 'pickModel') {
        final bridge = api;
        final chosen = await bridge.b.avatar('pick', {'id': ?widget.id});
        if (!mounted || !bridge.current) {
          await discard(bridge, chosen['token']);
          return;
        }
        modelReady = false;
        modelChange = 'replace';
        value.addAll(chosen);
        value['live'] = true;
        value['model'] = context.tr('新导入的动态形象');
        value['scale'] ??= .78;
        value['motion'] ??= 1.0;
        return;
      }
      if (canModel && action == 'removeModel') {
        unawaited(discard(api, value.remove('token')));
        value.remove('model');
        value.remove('zip');
        modelChange = 'remove';
        return;
      }
      if (action == 'save' && modelChange == 'replace' && !modelReady) {
        throw PlatformException(code: 'avatar_pending');
      }
      final updated = await api.call(action, {
        if (api.basic) ...{
          'id': ?widget.id,
          'revision': ?value['revision'],
        } else
          'draft': value['draft'],
        if (action == 'save') ...{
          'name': fields['name'],
          'prompt': fields[api.basic ? 'prompt' : 'promptEdit'],
          'scenario': fields['scenarioEdit'],
          'greeting': fields['greeting'],
          if (api.b.supports('seatRoles'))
            if (value['seatApps'] case final List tables)
              'seatSelections': {
                for (final table in tables.cast<Map>())
                  table['entryId'] as String: table['seatId'] ?? '',
              }
            else
              'seatId': value['seatId'] ?? '',
          if (!api.basic || api.b.supports('rolePhotoEdit'))
            'photo': photoChange,
          if (api.basic && photoChange == 'set')
            'selection': value['selection'],
          if (!api.basic || api.b.supports('roleVoice'))
            'voice': value['voice'],
          if (canModel && modelChange != null) ...{
            'avatar': modelChange,
            'token': ?value['token'],
          },
          if (!api.basic || (canModel && value['model'] != null)) ...{
            'live': value['live'],
            'scale': value['scale'],
            'motion': value['motion'],
          },
        },
      });
      if (!mounted) return;
      if (action == 'save') {
        saved = true;
        if (widget.id != null && photoChange != 'keep') {
          ProviderScope.containerOf(
            context,
            listen: false,
          ).invalidate(_photos((widget.id!, false)));
        }
        Navigator.of(context).pop();
      } else {
        if (updated.containsKey('photo')) photoChange = 'set';
        if (updated['model'] != null) value['live'] = true;
        value.addAll(updated);
      }
    } catch (e) {
      if (e is PlatformException && e.code == 'cancelled') return;
      error = switch (action) {
        'pickPhoto' => context.tr('无法读取此图片，请重新选择。'),
        'pickModel' => context.tr('无法载入模型，请检查 ZIP 文件和模型资源。'),
        _ =>
          e is PlatformException && e.code == 'avatar_pending'
              ? context.tr('请等待模型显示后再保存。若模型无法显示，请移除或重新导入。')
              : businessError(e),
      };
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> memories() async {
    await Navigator.push<void>(
      context,
      MaterialPageRoute(
        builder: (_) => _Memories(api, api.basic ? widget.id! : data!['draft']),
      ),
    );
  }

  Widget model(_Data value) {
    Widget slider(String key, String title, double start, double end) {
      final number = (value[key] as num).toDouble().clamp(start, end);
      return Row(
        children: [
          SizedBox(width: 80, child: Text(title)),
          Expanded(
            child: Slider(
              value: number,
              min: start,
              max: end,
              onChanged: (v) => setState(() => value[key] = v),
              onChangeEnd: !api.basic && key == 'motion'
                  ? (v) async {
                      try {
                        await api.call('motion', {
                          'draft': value['draft'],
                          'motion': v,
                        });
                      } catch (e) {
                        if (mounted) setState(() => error = businessError(e));
                      }
                    }
                  : null,
            ),
          ),
          SizedBox(
            width: 52,
            child: Text('${(number * 100).round()}%', textAlign: TextAlign.end),
          ),
        ],
      );
    }

    return HostPanel(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          ListTile(
            title: Text(context.tr('动态模型')),
            subtitle: Text(
              value['model'] ?? context.tr('导入包含 model3.json 的 Live2D ZIP 文件'),
            ),
            trailing: IconButton(
              tooltip: context.tr('导入模型'),
              onPressed: () => change('pickModel'),
              icon: const Icon(CupertinoIcons.arrow_up_doc),
            ),
          ),
          if (value['model'] != null) ...[
            SizedBox(
              height: 288,
              child: Center(
                child: Transform.scale(
                  scale: (value['scale'] as num).toDouble(),
                  child: SizedBox(
                    width: 116,
                    height: 174,
                    child: canModel
                        ? AvatarView(
                            zip: value['zip'],
                            motion: (value['motion'] as num).toDouble(),
                            preview: true,
                            onReady: (ready) => modelReady = ready,
                          )
                        : AndroidView(
                            key: ValueKey(value['revision']),
                            viewType: 'phub/role-preview',
                            creationParamsCodec: const StandardMessageCodec(),
                            creationParams: {
                              'draft': value['draft'],
                              'revision': value['revision'],
                            },
                          ),
                  ),
                ),
              ),
            ),
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16),
              child: Column(
                children: [
                  slider('scale', context.tr('缩放'), .55, 1.65),
                  slider('motion', context.tr('动作幅度'), .25, 1),
                ],
              ),
            ),
            SwitchListTile(
              title: Text(context.tr('显示动态形象')),
              value: value['live'],
              onChanged: (v) => setState(() => value['live'] = v),
            ),
            TextButton.icon(
              onPressed: () => change('removeModel'),
              icon: const Icon(CupertinoIcons.trash),
              label: Text(context.tr('移除模型')),
            ),
          ],
        ],
      ),
    );
  }

  Widget seatSelector(Map table) {
    final seats = (table['seatIds'] as List? ?? const [])
        .whereType<String>()
        .where((id) => id.trim().isNotEmpty)
        .toSet();
    final labels = table['seatLabels'] as Map? ?? const {};
    final title = table['seatTitle'] as String? ?? '';
    return HostPanel(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: DropdownButtonFormField<String>(
          icon: const Icon(CupertinoIcons.chevron_down, size: 18),
          key: ValueKey("table:${table['entryId']}"),
          isExpanded: true,
          initialValue: seats.contains(table['seatId']) ? table['seatId'] : '',
          decoration: InputDecoration(
            labelText: context.tr('{0}对局席位', [title.isEmpty ? '' : '$title ']),
            helperText: context.tr('开局确认后，本机模型使用角色设定。更换角色或设定后，原绑定存档无法继续。'),
            helperMaxLines: 3,
          ),
          items: [
            DropdownMenuItem(value: '', child: Text(context.tr('不参与'))),
            for (final id in seats)
              DropdownMenuItem(
                value: id,
                child: Text(labels[id] is String ? '$id · ${labels[id]}' : id),
              ),
          ],
          onChanged: busy ? null : (seat) => table['seatId'] = seat,
        ),
      ),
    );
  }

  Widget fields(_Data value) {
    final voices = _rows(value['voices'] ?? const []);
    final current = voices.where((v) => v['key'] == value['voice']).firstOrNull;
    final playArgs = {
      if (!api.basic) 'draft': value['draft'],
      'voice': value['voice'],
    };
    final photo = value['photo'] as Uint8List?;
    return SingleChildScrollView(
      padding: profileInsets,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          HostPanel(
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Column(
                children: [
                  if (!api.basic || api.b.supports('rolePhotoEdit'))
                    Row(
                      children: [
                        CircleAvatar(
                          radius: 30,
                          backgroundImage: photo != null
                              ? MemoryImage(photo)
                              : null,
                          child: photo == null
                              ? const Icon(CupertinoIcons.person, size: 30)
                              : null,
                        ),
                        const SizedBox(width: 12),
                        Expanded(child: Text(context.tr('角色头像'))),
                        IconButton(
                          tooltip: context.tr('更换照片'),
                          onPressed: () => change('pickPhoto'),
                          icon: const Icon(CupertinoIcons.photo),
                        ),
                        IconButton(
                          tooltip: context.tr('恢复头像'),
                          onPressed: () => setState(() {
                            photoChange = 'reset';
                            value['photo'] = null;
                          }),
                          icon: const Icon(
                            CupertinoIcons.arrow_counterclockwise,
                          ),
                        ),
                      ],
                    ),
                  const SizedBox(height: 14),
                  TextField(
                    controller: name,
                    maxLength: api.basic ? 64 : null,
                    decoration: InputDecoration(labelText: context.tr('角色名称')),
                    textInputAction: TextInputAction.next,
                    onChanged: (_) {
                      if (error != null) setState(() => error = null);
                    },
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(height: 14),
          HostPanel(
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Column(
                children: [
                  TextField(
                    controller: prompt,
                    minLines: 3,
                    maxLines: 9,
                    maxLength: 2000,
                    decoration: InputDecoration(
                      labelText: context.tr('系统提示词'),
                      hintText: context.tr('描述角色的身份、语气和回复方式'),
                      suffixIcon: (value['original'] as String? ?? '').isEmpty
                          ? null
                          : IconButton(
                              tooltip: context.tr('恢复默认提示词'),
                              onPressed: () => prompt.text = value['original'],
                              icon: const Icon(
                                CupertinoIcons.arrow_counterclockwise,
                              ),
                            ),
                    ),
                  ),
                  const SizedBox(height: 10),
                  TextField(
                    controller: scenario,
                    key: const ValueKey('role-scenario'),
                    minLines: 2,
                    maxLines: 6,
                    maxLength: 2000,
                    decoration: InputDecoration(
                      labelText: context.tr('场景'),
                      hintText: context.tr('对话发生的地点、时间或既定情境（可选）'),
                      helperText:
                          (value['originalScenario'] as String? ?? '').isEmpty
                          ? null
                          : context.tr('留空时使用角色原场景'),
                      suffixIcon:
                          (value['originalScenario'] as String? ?? '').isEmpty
                          ? null
                          : IconButton(
                              tooltip: context.tr('恢复原场景'),
                              onPressed: () =>
                                  scenario.text = value['originalScenario'],
                              icon: const Icon(
                                CupertinoIcons.arrow_counterclockwise,
                              ),
                            ),
                    ),
                  ),
                  const SizedBox(height: 10),
                  TextField(
                    controller: greeting,
                    minLines: 1,
                    maxLines: 6,
                    decoration: InputDecoration(labelText: context.tr('开场白')),
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(height: 14),
          if (!api.basic || api.b.supports('roleVoice'))
            HostPanel(
              child: Padding(
                padding: const EdgeInsets.all(16),
                child: Column(
                  children: [
                    DropdownButtonFormField<String>(
                      icon: const Icon(CupertinoIcons.chevron_down, size: 18),
                      initialValue: value['voice'],
                      isExpanded: true,
                      decoration: InputDecoration(
                        labelText: context.tr('声音和模式'),
                      ),
                      items: [
                        DropdownMenuItem(
                          value: '',
                          child: Text(
                            context.tr('默认 · {0}', [value['defaultVoice']]),
                          ),
                        ),
                        for (final v in voices)
                          DropdownMenuItem<String>(
                            value: v['key'],
                            child: Text(v['label']),
                          ),
                      ],
                      onChanged: (voice) {
                        if (voice == null) return;
                        unawaited(api.release('stop'));
                        setState(() => value['voice'] = voice);
                      },
                    ),
                    const SizedBox(height: 12),
                    Wrap(
                      spacing: 8,
                      runSpacing: 8,
                      alignment: WrapAlignment.center,
                      children: [
                        _Listen(api, playArgs, 'speak', context.tr('试听')),
                        if (!api.basic &&
                            (value['recording'] == true ||
                                current?['sample'] == true))
                          _Listen(api, playArgs, 'sample', context.tr('试听原声')),
                      ],
                    ),
                    const SizedBox(height: 8),
                    Text(context.tr('可在「我的」中的语音模型页面下载模型或导入声音。')),
                  ],
                ),
              ),
            ),
          if (api.basic && value['recording'] == true && widget.id != null)
            _Listen(api, {'id': widget.id}, 'sample', context.tr('试听原声')),
          if (!api.basic || canModel) ...[
            const SizedBox(height: 14),
            model(value),
          ],
          if (api.b.supports('seatRoles')) const SizedBox(height: 14),
          if (api.b.supports('seatRoles'))
            for (final table
                in (value['seatApps'] as List?)?.cast<Map>() ?? [value])
              seatSelector(table),
          if ((!api.basic || api.b.supports('seatRoles')) && widget.id != null)
            Padding(
              padding: const EdgeInsets.only(top: 14),
              child: HostPanel(
                child: ListTile(
                  title: Text(context.tr('角色经历')),
                  subtitle: Text(context.tr('管理对话中可引用的游戏经历')),
                  trailing: const Icon(CupertinoIcons.chevron_forward),
                  onTap: memories,
                ),
              ),
            ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final value = data;
    return Scaffold(
      appBar: HostAppBar(
        title: Text(
          widget.id == null ? context.tr('创建角色') : context.tr('编辑角色'),
        ),
        actions: [
          TextButton(
            onPressed: busy || value == null ? null : () => change('save'),
            child: Text(context.tr('保存')),
          ),
        ],
      ),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: profileWidth,
            child: Column(
              children: [
                if (busy) const LinearProgressIndicator(),
                if (error != null)
                  ListTile(
                    title: Text(
                      context.tr(error!),
                      style: TextStyle(
                        color: Theme.of(context).colorScheme.error,
                      ),
                    ),
                    trailing: value == null
                        ? TextButton(
                            onPressed: begin,
                            child: Text(context.tr('重试')),
                          )
                        : null,
                  ),
                if (value != null)
                  Expanded(
                    child: AbsorbPointer(absorbing: busy, child: fields(value)),
                  ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class _Memories extends StatefulWidget {
  const _Memories(this.api, this.draft);
  final _RoleBridge api;
  final String draft;
  @override
  State<_Memories> createState() => _MemoriesState();
}

class _MemoriesState extends State<_Memories> {
  List<_Data> rows = [];
  String? error;
  bool busy = false;

  @override
  void initState() {
    super.initState();
    update('memories');
  }

  Future<void> update(String action, {Map? before, String? text}) async {
    if (busy) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      final change = before == null
          ? const {}
          : await chatData({
              'op': 'roleMemory',
              'action': action,
              'before': before,
              'text': text,
            }) as Map;
      if (!mounted) return;
      if (change['error'] != null) {
        error = context.tr('请输入 1 至 120 个字符。');
        return;
      }
      final result = await widget.api.call(
        before == null ? 'memories' : 'writeMemory',
        {
          if (widget.api.basic) 'id': widget.draft else 'draft': widget.draft,
          ...Map<String, Object?>.from(change),
        },
      );
      rows = _rows(result['rows']);
    } catch (e) {
      error = businessError(e);
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> edit(_Data row) async {
    var text = row['text'] as String;
    final action = await showDialog<String>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text(context.tr('角色经历')),
        content: SingleChildScrollView(
          child: TextFormField(
            initialValue: text,
            minLines: 2,
            maxLines: 5,
            maxLength: 120,
            onChanged: (v) => text = v.trim(),
            decoration: InputDecoration(
              helperText: context.tr('仅用于你与此角色的对话。使用远端模型时会发送给所选服务。'),
              helperMaxLines: 3,
            ),
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, 'deleteMemory'),
            child: Text(context.tr('删除经历')),
          ),
          if (row['approved'] == true)
            TextButton(
              onPressed: () => Navigator.pop(ctx, 'revokeMemory'),
              child: Text(context.tr('撤销引用')),
            ),
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: Text(context.tr('取消')),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, 'approveMemory'),
            child: Text(context.tr('确认并允许引用')),
          ),
        ],
      ),
    );
    if (action == null || !mounted) return;
    await update(action, before: row, text: text);
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: HostAppBar(title: Text(context.tr('角色经历'))),
    body: SafeArea(
      child: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          if (busy) const LinearProgressIndicator(),
          if (error != null)
            ListTile(
              title: Text(context.tr(error!)),
              trailing: TextButton(
                onPressed: () => update('memories'),
                child: Text(context.tr('重试')),
              ),
            ),
          if (rows.isEmpty && error == null && !busy)
            Center(child: Text(context.tr('暂无保存的经历'))),
          for (final row in rows)
            Card(
              child: ListTile(
                title: Text(row['text']),
                subtitle: Text(
                  row['approved'] == true
                      ? context.tr('已允许引用')
                      : context.tr('已撤销'),
                ),
                onTap: busy ? null : () => edit(row),
              ),
            ),
        ],
      ),
    ),
  );
}
