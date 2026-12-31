import 'dart:async';

import 'chat_recorder.dart';
import 'market_browser.dart';

import 'dart:convert';
import 'dart:io';
import 'dart:typed_data' show BytesBuilder;

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:path_provider/path_provider.dart';

import 'account_policy.dart';
import 'avatar_runtime.dart';
import 'chat_state.dart';
import 'chat_ffi.dart' show counterDecision;
import 'chat_store.dart';
import 'role_transport.dart';
import 'refresh_state.dart';
import 'ble_manager.dart';
import 'model_tasks.dart';
import 'channel.dart' show RecentGame;
import 'lexicon.dart';
import 'local_apps.dart';
import 'role_chat.dart';
import 'rig_skill.dart' show RigFailure;
import 'role_directory.dart';
import 'speech_api.dart';
import 'tiny_asr.dart';
import 'service_catalog.dart';
import 'service_inventory.dart';
import 'distribution.dart';
import 'service_worker.dart';
import 'video_queue.dart';

export 'chat_state.dart' show ChatKey;
export 'role_chat.dart' show ChatStep, StepPhase;

class ChatRole {
  const ChatRole(
    this.id,
    this.name,
    this.description, {
    this.editable = false,
    this.lexiconTone = '',
    this.avatarRevision = '',
  });
  final String lexiconTone, avatarRevision;
  final bool editable;
  final String id, name, description;
}

class ArchivedChat {
  const ArchivedChat._(
    this._owner,
    this._shared,
    this._version,
    this.name,
    this.preview,
    this.updatedAt,
    this.key,
  );
  final String _owner, name, preview;
  final ChatKey _shared;
  final int _version;
  final int updatedAt;
  final ChatKey? key;
}

class Conversation {
  const Conversation(this.role, this.text, this.updatedAt, {this.thread});
  final String? thread;
  ChatKey get key => (role: role.id, thread: thread);
  final ChatRole role;
  final String text;
  final int updatedAt;
}

class ChatLine {
  const ChatLine(
    this.role,
    this.text, {
    this.temporary = false,
    this.steps = const [],
    this.image,
    this.preview,
    this.recording,
    this.durationMs = 0,
  });
  final String? image, recording;
  final int durationMs;
  final Uint8List? preview;
  final bool temporary;
  final List<ChatStep> steps;
  final String role, text;
}

class StoreItem {
  StoreItem(Map row, {this.copy})
    : package = row['packageUrl'] is String
          ? PublicPackage(
              row['packageUrl'],
              row['packageRelease'],
              row['packageBuild'],
            )
          : null,
      ownerOnly = row['private'] == true,
      iconUrl = row['iconUrl'] as String?,
      kind = row['kind'] as String?,
      id = row['id'] as String,
      target = row['target'] as String? ?? row['id'] as String,
      inventoryKey =
          (row['inventoryKey'] ?? row['target'] ?? row['id']) as String,
      remote = row['remote'] == true,
      title = row['title'] as String,
      description = row['description'] as String? ?? '',
      available = row['available'] == true || row['packageUrl'] is String,
      installed =
          row['private'] != true && (copy != null || row['installed'] == true),
      verifiedAt = row['verifiedAt'] as int? ?? 0,
      bytes = row['bytes'] as int? ?? 0,
      reason = row['packageUrl'] is String ? null : row['reason'] as String?;
  final LocalEntry? copy;
  final PublicPackage? package;
  final String? iconUrl, kind;
  final String id, target, title, description, inventoryKey;
  final bool available, installed, remote, ownerOnly;
  final int bytes, verifiedAt;
  final String? reason;
}

String businessError(Object e) => switch (e is PlatformException
    ? e.code
    : e is RigFailure
    ? e.code
    : '') {
  'payment_required' => '当前模型额度不足，请检查账户或切换模型。',
  'rate_limited' => '模型请求过于频繁，请稍后重试。',
  'provider_unavailable' => '模型服务暂不可用，请切换模型或稍后重试。',
  'custom_http' => '模型服务拒绝了请求，请检查模型设置。',
  'model' || 'reply_limit' => '模型服务暂不可用，请切换模型或稍后重试。',
  'timeout' => '模型响应超时，请稍后重试或切换模型。',
  'empty_reply' => '模型没有返回可显示的内容，请重试或切换模型。',
  'invalid_endpoint' => '模型地址或凭据无效，请检查模型设置。',
  'incomplete_reply' => '模型未返回完整回复，请稍后重试。',
  'seat_taken' => '该席位已分配给其他角色，请先解除原绑定。',
  'local_context' => '本地模型上下文过长，请缩短消息或角色提示词。',
  'local_inference' => '本地模型生成失败，请检查模型后重试。',
  'vision_missing' => '当前本地模型缺少视觉组件，请安装组件或切换模型。',
  'microphone' => '请允许使用麦克风后再按住说话。',
  'record_short' => '说话时间太短，请重试。',
  'model_missing' => '请先在「我的」中安装模型或切换到可用模型。',
  'unavailable' => '此设备暂不支持这项功能。',
  'foreground_required' => '请将 PHub 切回前台后重试。',
  'score_local_only' => '请切换到小皮并使用本地模型查询服务状态。',
  'score_grant_required' => '请在「设备」中打开「管理服务」，运行服务并点「允许小皮读取一次」，然后在 60 秒内重试。',
  'account_changed' => '账号已变更，请重新打开。',
  'unauthorized' => '请先登录或重新授权。',
  'speech_config' => '请填写 HTTPS 地址、模型和所需的音色 ID。',
  'speech_key' => '请填写 API 密钥，更换地址时必须重新输入。',
  'speech_storage' => '无法访问设备的安全存储。',
  'speech_auth' => '语音服务拒绝了密钥，请检查权限。',
  'speech_limit' => '语音服务额度不足或请求过于频繁。',
  'speech_file' => '请选择不超过 25 MB 的音频文件。',
  'speech_failed' => '语音服务请求或播放失败，请检查地址、模型和网络。',
  'invalid_role_file' => '请选择包含角色名称和提示词的 JSON 文件。',
  'invalid_service_file' => '请选择含有效服务 ID 的服务清单 JSON 文件。',
  'invalid_local_app' => '请选择有效的 Lynx 应用包（.bundle 或 .zip）。',
  'invalid' => '请检查输入或下载内容。',
  'offline' => '网络不可用，请检查连接后重试。',
  'busy' => '当前任务正在运行，请先停止。',
  'cancelled' => '已取消',
  _ => '操作未完成，请重试。',
};

/// Never reuse a previous owner’s
/// handles, in-memory messages or pending operations across an identity change.
class Business extends ChangeNotifier {
  Business({
    MethodChannel? channel,
    this.createChatTurn = RoleChatTurn.new,
    this.createTransport = RoleTransport.new,
    this.createStore,
    ChatRecorder? recorder,
  }) : _recorder = recorder ?? ChatRecorder(),
       _port = channel ?? const MethodChannel('phub/business/v1') {
    _port.setMethodCallHandler(_incoming);
  }
  final MethodChannel _port;
  final ChatRecorder _recorder;
  final RoleChatTurn Function() createChatTurn;
  final RoleTransport Function() createTransport;
  RoleChatTurn? _agent;
  final ChatStore Function(String owner, String directory)? createStore;
  ChatStore? _store;
  final _roleVoice = <String, bool>{};
  RoleTransport? _transportForTurn;
  int _chatVersion = 0;
  Map<String, String> get _names => {
    for (final role in roles) role.id: role.name,
  };
  final chatStatus = ValueNotifier<List<ChatStep>>(const []);

  void _step(ChatStep next) {
    final prior = chatStatus.value;
    final last = prior.lastOrNull;
    final replace =
        last != null &&
        last.phase == StepPhase.running &&
        last.name == next.name &&
        last.tool == next.tool;
    chatStatus.value = List.unmodifiable([
      ...prior.take(prior.length - (replace ? 1 : 0)),
      next,
    ]);
  }

  void _clearAgent() {
    _transportForTurn?.close();
    _transportForTurn = null;
    _agent?.cancel();
    _agent = null;
    chatStatus.value = const [];
  }

  String storageKey = '';
  String _localOwner = '';
  SpeechPreferences speech = SpeechPreferences('');
  final playback = SpeechPlayback();
  SpeechApi? _transcriber;
  bool get transcribing => _transcriber != null;
  Future<void> selectAsrLanguage(String language) async {
    final current = speech;
    await current.selectLanguage(language);
    if (current != speech || _closed) return;
    _transcriber?.close();
    _update();
  }

  Future<void> saveSpeech(
    SpeechKind kind,
    SpeechConfig? config, {
    bool enabled = true,
  }) async {
    final current = speech;
    await current.save(kind, config, enabled: enabled);
    if (current != speech || _closed) return;
    if (kind == SpeechKind.tts) {
      await stopVoice();
    } else {
      _transcriber?.close();
    }
    _update();
  }

  Future<bool> startRecording() async {
    if (busy || transcribing || !ready || pickingImage || loadingHistory) {
      return false;
    }
    final owner = scope;
    final key = selected;
    try {
      if (_replaying != null) await stopVoice();
      if (owner != scope || key != selected) return false;
      error = null;
      final started = await _recorder.start();
      if (started && (_closed || owner != scope || key != selected)) {
        await cancelRecording();
        return false;
      }
      return started;
    } catch (e) {
      if (owner == scope && key == selected) {
        error = businessError(e);
        _update();
      }
      return false;
    }
  }

  Future<int> recordingLevel() async => _recorder.peak;

  Future<void> cancelRecording() async {
    try {
      await _recorder.cancel();
    } on PlatformException {
      // The recording session is discarded even if hardware teardown fails.
    }
  }

  Future<String> recognizeRecording(
    Uint8List wav,
    SpeechApi api,
    SpeechConfig? config,
    String language,
  ) async {
    final dir = await (await getTemporaryDirectory()).createTemp('chat-mic-');
    try {
      final file = await File('${dir.path}/voice.wav').writeAsBytes(wav);
      if (config != null) return await api.transcribe(config, file);
      await TinyAsr.install(language);
      return await TinyAsr.recognize(file, language: language);
    } finally {
      await dir.delete(recursive: true);
    }
  }

  Future<void> finishRecording({
    required bool edit,
    required Future<bool> Function(String destination) confirm,
    required bool Function() active,
  }) async {
    final owner = scope;
    final target = selected;
    final source = engine;
    final language = speech.language;
    final config = speech.active(SpeechKind.asr);
    final api = _transcriber = SpeechApi();
    bool current() =>
        active() &&
        !_closed &&
        owner == scope &&
        target == selected &&
        source == engine &&
        language == speech.language &&
        config == speech.active(SpeechKind.asr) &&
        api == _transcriber;
    _update();
    try {
      final clip = await _recorder.finish();
      if (!current()) return;
      if (config != null && (!await confirm(config.base) || !current())) return;
      final wav = clip.wav;
      final text = (await recognizeRecording(
        wav,
        api,
        config,
        language,
      )).trim();
      if (!current()) return;
      if (text.isEmpty) throw PlatformException(code: 'speech_empty');
      if (edit) {
        draft = draft.isEmpty ? text : '$draft\n$text';
      } else {
        await send(
          text,
          recording: clip.token,
          wav: wav,
          durationMs: (wav.length - 44) ~/ 32,
        );
      }
    } catch (e) {
      if (current()) {
        error = e is PlatformException && e.code != 'speech_empty'
            ? businessError(e)
            : tinyMessage(e);
      }
    } finally {
      api.close();
      if (_transcriber == api) {
        _transcriber = null;
        await cancelRecording();
        _update();
      }
    }
  }

  String tinyMessage(Object e) {
    if (e is FormatException) return '请选择 5 分钟、32 MB 以内的 16 位 PCM WAV 文件。';
    if (e is PlatformException && e.code == 'speech_empty') return '没有识别到语音。';
    return '本地识别失败，请检查内置模型和音频格式。';
  }

  Future<String?> tryTinyAsr() async {
    if (_importing || transcribing) return null;
    final owner = scope;
    _importing = true;
    String path = '';
    try {
      path = await LocalApps.selectAudio();
      if (path.isEmpty || scope != owner || _closed) return null;
      await TinyAsr.install(speech.language);
      final result = await TinyAsr.recognize(
        File(path),
        language: speech.language,
      );
      if (scope != owner || _closed) return null;
      return result.isEmpty ? '没有识别到语音。' : result;
    } finally {
      _importing = false;
      if (path.isNotEmpty) await LocalApps.discardPickerCopy(path);
    }
  }

  bool _importing = false;

  Future<List<LocalEntry>> localEntries() async {
    if (_localOwner.isEmpty || _closed) return [];
    final identity = scope;
    try {
      final entries = await (await LocalApps.forOwner(_localOwner)).list();
      return !_closed && scope == identity ? entries : [];
    } on FileSystemException {
      // A missing local library must not hide the native download list.
      return [];
    } on MissingPluginException {
      return [];
    }
  }

  Future<Map<String, dynamic>?> pickManifest({required bool role}) async {
    if (_importing || !ready) return null;
    final owner = scope;
    String path = '';
    _importing = true;
    try {
      path = await LocalApps.select(json: true);
      if (path.isEmpty || owner != scope || _closed) return null;
      final file = File(path);
      if (await file.length() > 262144) throw const FormatException();
      final content = await file
          .openRead(0, 262145)
          .fold<BytesBuilder>(BytesBuilder(), (b, v) => b..add(v));
      if (content.length > 262144) throw const FormatException();
      final value = jsonDecode(utf8.decode(content.takeBytes()));
      if (owner != scope || _closed) return null;
      if (value is! Map<String, dynamic>) throw const FormatException();
      return value;
    } catch (e) {
      if (e is PlatformException && e.code != 'invalid') rethrow;
      throw PlatformException(
        code: role ? 'invalid_role_file' : 'invalid_service_file',
      );
    } finally {
      _importing = false;
      if (path.isNotEmpty) await LocalApps.discardPickerCopy(path);
    }
  }

  Future<LocalEntry?> installLocalApp() async {
    if (_importing) return null;
    final identity = scope;
    final owner = _localOwner;
    bool current() => !_closed && scope == identity && _localOwner == owner;
    if (!ready || !current() || owner.isEmpty) {
      throw PlatformException(code: 'unavailable');
    }
    _importing = true;
    String path = '';
    try {
      path = await LocalApps.select();
      if (path.isEmpty || !current()) return null;
      final library = await LocalApps.forOwner(owner);
      if (!current()) return null;
      return await library.install(File(path), current);
    } on PlatformException {
      rethrow;
    } catch (_) {
      throw PlatformException(code: 'invalid_local_app');
    } finally {
      _importing = false;
      if (path.isNotEmpty) {
        await LocalApps.discardPickerCopy(path);
      }
    }
  }

  Future<void> changeLocalApp(LocalEntry entry, {required bool remove}) async {
    final identity = scope;
    final library = await LocalApps.forOwner(entry.owner);
    void check() {
      if (_closed || identity != scope || entry.owner != _localOwner) {
        throw PlatformException(code: 'account_changed');
      }
    }

    check();
    if (remove) {
      await library.remove(entry);
      check();
      if (entry.project != null) _retireMarket();
      return;
    }
    final args = await library.launch(entry);
    check();
    if (!await _call<bool>('localApps.open', args)) {
      throw PlatformException(code: 'unavailable');
    }
  }

  String appVersion = '', appearance = 'auto', language = '';
  bool customReady = false;
  Future<void> Function(String page, String? roleId)? androidRouter;
  VoidCallback? showTasks;

  List _privateServices = const [];
  Map<String, dynamic>? score;
  bool scoreExpanded = false;

  void _applyScore(Map raw, {bool opening = false}) {
    final value = Map<String, dynamic>.from(raw);
    if (value['session'] is! String ||
        value['sequence'] is! int ||
        value['actions'] is! List) {
      return;
    }
    if (!opening &&
        (value['session'] != score?['session'] ||
            value['serviceId'] != score?['serviceId'] ||
            (value['sequence'] as int) <= (score?['sequence'] as int? ?? -1))) {
      return;
    }
    score = value['closed'] == true ? null : value;
    if (score == null || opening) scoreExpanded = score != null;
    _update();
  }

  void expandScore(bool expanded) {
    scoreExpanded = expanded;
    _update();
  }

  Future<void> scoreAction(String action, {String? serviceId}) async {
    if (!supports('services') || !supports('scoreSession')) {
      throw PlatformException(code: 'unavailable');
    }
    final current = score;
    if (serviceId != null &&
        !ServicePresentation.all.any((row) => row.fields['id'] == serviceId)) {
      throw PlatformException(code: 'unavailable');
    }
    if (serviceId != null &&
        current != null &&
        current['serviceId'] != serviceId) {
      throw PlatformException(code: 'busy');
    }
    if (action == 'open' && current != null) {
      expandScore(true);
      return;
    }
    if (action != 'open' && current == null) return;
    final value = await _call<Map>('hostManagement', {
      'page': 'services',
      'action': action,
      'serviceId': ?(serviceId ?? current?['serviceId']),
      if (current != null) ...{
        'session': current['session'],
        'sequence': current['sequence'],
      },
    });
    if (action == 'open' &&
        serviceId != null &&
        value['serviceId'] != serviceId) {
      throw PlatformException(code: 'invalid');
    }
    if (action == 'close') {
      if (score?['session'] == current?['session']) {
        score = null;
        _update();
      }
    } else {
      _applyScore(value, opening: action == 'open');
    }
  }

  bool _accountPage(Object? page) =>
      supports('accountPages') &&
      const {
        'profile.account',
        'profile.profile',
        'profile.redeem',
        'profile.auth',
        'login',
      }.contains(page) &&
      page is String &&
      supports(page);

  bool _preference(Object? page) =>
      supports('hostPreferences') &&
      (page == 'profile.appearance' ||
          page == 'profile.language' ||
          (page == 'profile.model' && supports('profile.model')) ||
          (page == 'profile.api' && supports('profile.api')) ||
          (page == 'profile.network' && supports('profile.network')) ||
          (page == 'profile.voice' && supports('profile.voice')) ||
          (page == 'profile.lexicon' && supports('profile.lexicon')) ||
          (page == 'profile.videos' && supports('profile.videos')) ||
          (page == 'profile.storage' && supports('profile.storage')));

  Future<Map<String, dynamic>> avatar(
    String action,
    Map<String, Object?> data,
  ) async {
    if ((!supports('localRoles') && !supports('nativeChatAvatar')) ||
        data.containsKey('scope') ||
        data.containsKey('action')) {
      throw PlatformException(code: 'unavailable');
    }
    final result = await _call<Map>('hostAvatar', {'action': action, ...data});
    return Map<String, dynamic>.from(result);
  }

  late final _catalog = ServiceCatalog(
    (args) => _call<Map>('serviceTransfer', args),
    dependency: ServiceDependency.parse(ServicePresentation.dependency),
  );

  Future<void> runServiceDemo({String? installedRelease}) async {
    if (!supports('serviceDemo')) {
      throw PlatformException(code: 'unavailable');
    }
    final owner = scope;
    if (installedRelease != null &&
        (!signedIn || !supports('serviceCatalog'))) {
      throw PlatformException(code: 'unauthorized');
    }
    final binding = installedRelease == null
        ? null
        : (await _catalog.call('example', installedRelease))['binding'];
    if (_closed || owner != scope) {
      throw PlatformException(code: 'account_changed');
    }
    await _call<bool>('serviceDemo', {'binding': ?binding});
  }

  Future<LocalServiceSession> openLocalService(String id) async {
    if (!signedIn || !supports('serviceCatalog')) {
      throw PlatformException(code: 'unauthorized');
    }
    return (await _catalog.call('open', id))['session'] as LocalServiceSession;
  }

  void closeLocalService() => _catalog.cancel();

  final _modelTasks = ModelTasks();
  Future<Map> _readModelStatus() => _call<Map>('hostSettings', {
    'page': 'profile.model',
    'action': 'read',
  });
  BleManager? _ble;
  BleManager get _radio {
    final owner = scope;
    return _ble ??= BleManager((args) {
      if (_closed || owner != scope) {
        throw PlatformException(code: 'account_changed');
      }
      return _call<Map>('hostManagement', args);
    }, android: supports('androidPlugins'));
  }

  Future<Map> setDeviceService(Map item, bool enable) async {
    final owner = scope;
    final result = await androidCall('hostManagement', {
      'page': 'services',
      'action': enable ? 'enable' : 'disable',
      'id': item['id'],
    });
    if (owner != scope) throw PlatformException(code: 'account_changed');
    final row = (result['items'] as List).cast<Map>().singleWhere(
      (r) => r['id'] == item['id'],
    );
    serviceRevision++;
    _update();
    return row;
  }

  final _deviceInstall = ServiceApproval();
  final _devicePages = ServicePages(
    const String.fromEnvironment('PHUB_RETIRED_DEVICE_ID'),
    scoped: true,
  );
  bool get usesServiceInventory =>
      supports('builtInServices') || supports('serviceCatalog');

  Future<Map<String, dynamic>> _servicePage(String action, String? id) async {
    final owner = scope;
    if (action != 'list' &&
        (!const {'uninstall', 'enable', 'disable'}.contains(action) ||
            !signedIn ||
            !supports('serviceCatalog'))) {
      throw PlatformException(code: 'invalid');
    }
    final result = signedIn && supports('serviceCatalog')
        ? await _catalog.call(action, id)
        : <String, dynamic>{'items': [], 'catalog': false};
    if (owner != scope) throw PlatformException(code: 'account_changed');
    final scoreRows = supports('scoreSession')
        ? await _call<List>('services')
        : const [];
    if (owner != scope) throw PlatformException(code: 'account_changed');
    result['items'] = [
      if (supports('builtInServices')) ...[
        {
          'id': avatarServiceId,
          'title': 'Live2D · 内置',
          'description': 'v1.0.0 · API 1',
          'version': '1.0.0',
          'apiVersion': 1,
          'builtIn': true,
          'connected': avatarAvailable,
        },
        {
          'id': 'phub.video',
          'title': '视频服务 · Video Service',
          'description': '陪看 → 备课 · 对白识别、镜头分析和解说轨道',
          'version': '1.0.0',
          'apiVersion': 1,
          'builtIn': true,
          'connected': supports('videoPreparation'),
        },
      ],
      for (final item in scoreRows.cast<Map>())
        {
          ...item,
          'builtIn': true,
          if (item['running'] is bool)
            'description':
                "v${item['version']} · API ${item['apiVersion']} · ${item['running'] ? '运行中' : '已停止'}",
        },
      ...result['items'] as List,
    ];
    return result;
  }

  // The committing adapter still verifies its on-disk revision. Prevent a
  // second editor or chat turn from using the same uncommitted snapshot.
  var _roleDirectory = RoleDirectory();
  final _roleWrites = <String>{};
  Future<Map<String, dynamic>> _writeRole(Map<String, Object?> args) async {
    final owner = scope;
    if (args['action'] == 'install' || args['action'] == 'update') {
      if (!signedIn) throw PlatformException(code: 'unauthorized');
      final id = args['id'];
      if (args['page'] != 'role.directory' ||
          id is! String ||
          id.trim().isEmpty ||
          id.startsWith('local:') ||
          roles.any((role) => role.id == id) != (args['action'] == 'update')) {
        throw PlatformException(code: 'invalid');
      }
    }
    if (busy || !_roleWrites.add(owner)) throw PlatformException(code: 'busy');
    try {
      return Map<String, dynamic>.from(await _call<Map>('hostRoles', args));
    } finally {
      _roleWrites.remove(owner);
    }
  }

  final _accountPolicy = AccountPolicy();
  int _replayRevision = 0;
  final _listedReplays = <String>{};
  final _memoryOffers = <(String, String, int, String)>{};

  Future<Map<String, dynamic>> _replay(Map<String, Object?> args) async {
    final owner = scope;
    final action = args['action'];
    final id = args['id'],
        step = args['step'],
        seat = args['seat'],
        text = args['text'];
    if (!const {'list', 'read', 'delete', 'saveMemory'}.contains(action) ||
        (action != 'list' && (id is! String || id.isEmpty)) ||
        ((action == 'read' || action == 'saveMemory') &&
            (step is! int || step < 0)) ||
        (action == 'saveMemory' &&
            (seat is! String ||
                text is! String ||
                text.trim().isEmpty ||
                text.runes.length > 120 ||
                !_memoryOffers.contains((owner, id, step, seat))))) {
      throw PlatformException(code: 'invalid');
    }
    if (action == 'delete' && !_listedReplays.contains(id)) {
      throw PlatformException(code: 'stale_entry');
    }
    if (action == 'list' || action == 'delete') _listedReplays.clear();
    final revision = ++_replayRevision;
    _memoryOffers.clear();
    final result = Map<String, dynamic>.from(
      await _call<Map>('hostManagement', args),
    );
    if (_closed || owner != scope) {
      throw PlatformException(code: 'account_changed');
    }
    if (revision != _replayRevision) throw PlatformException(code: 'cancelled');
    if (action == 'list' || action == 'delete') {
      final ids = <String>{};
      final items = <Map>[];
      for (final raw in (result['items'] as List? ?? const [])) {
        if (raw is! Map ||
            raw['id'] is! String ||
            (raw['id'] as String).isEmpty ||
            !ids.add(raw['id']) ||
            (raw['created'] != null && raw['created'] is! int)) {
          throw PlatformException(code: 'invalid');
        }
        final item = Map<String, dynamic>.from(raw);
        if (item.containsKey('label')) {
          final mode = switch (item['watch']) {
            true => '旁观',
            false => '参与',
            _ => '已结束',
          };
          item['description'] = "$mode · ${item['label']}";
        }
        items.add(item);
      }
      items.sort(
        (a, b) =>
            (b['created'] as int? ?? 0).compareTo(a['created'] as int? ?? 0),
      );
      _listedReplays.addAll(ids);
      result['items'] = items;
    }
    if (action == 'read' || action == 'saveMemory') {
      final actual = result['step'], count = result['count'];
      if (actual is! int || count is! int || actual < 0 || actual > count) {
        throw PlatformException(code: 'invalid');
      }
      for (final row
          in (result['offers'] as List? ?? const []).whereType<Map>()) {
        final key = row['seat'];
        if (key is String && key.isNotEmpty) {
          _memoryOffers.add((owner, id as String, actual, key));
        }
      }
    }
    return result;
  }

  final _browser = MarketBrowser();
  Future<Map<String, dynamic>> openMarket(String tab) {
    final owner = scope;
    return _browser.open(tab, signedIn, (next) async {
      if (owner != scope || !supports('webMarket')) {
        throw PlatformException(code: 'account_changed');
      }
      return Map<String, dynamic>.from(
        await _call<Map>('webMarket', {'tab': next}),
      );
    });
  }

  Future<void> cancelMarketLogin() async {
    await _call<Map>('webMarket', {'action': 'cancelLogin'});
  }

  Future<Map<String, dynamic>> androidCall(
    String method,
    Map<String, Object?> args,
  ) async {
    if (method == 'hostManagement' &&
        args['page'] == 'serviceCatalog' &&
        supports('androidPlugins')) {
      final action = args['action'];
      if (args.containsKey('scope') || args.containsKey('cursor')) {
        throw PlatformException(code: 'invalid');
      }
      if (action == 'cancel') {
        _deviceInstall.revoke();
        _devicePages.clear();
      } else if (!signedIn) {
        throw PlatformException(code: 'unauthorized');
      } else if (action == 'install') {
        if (!_deviceInstall.consume(args['id'])) {
          throw PlatformException(code: 'service_invalid');
        }
      } else {
        _deviceInstall.revoke();
      }
      final generation = _deviceInstall.generation;
      final cursor = action == 'catalog' || action == 'more'
          ? _devicePages.cursor(action as String)
          : null;
      final result = Map<String, dynamic>.from(
        await _call<Map>(
          method,
          cursor == null
              ? args
              : {
                  'page': 'serviceCatalog',
                  'action': 'catalog',
                  if (cursor.isNotEmpty) 'cursor': cursor,
                },
        ),
      );
      if (generation != _deviceInstall.generation) {
        throw PlatformException(code: 'cancelled');
      }
      if (cursor != null) return _devicePages.accept(cursor, result);
      if (action == 'resolve' || action == 'resolveMarket') {
        _deviceInstall.offer(result['ticket'] as String);
      }
      return result;
    }
    if (method == 'hostManagement' &&
        usesServiceInventory &&
        !args.containsKey('scope')) {
      final action = args['action'] as String?;
      final id = args['id'] as String?;
      if (args['page'] == 'services') return _servicePage(action ?? 'list', id);
      if (args['page'] == 'serviceCatalog' &&
          supports('serviceCatalog') &&
          signedIn &&
          const {
            'catalog',
            'more',
            'cancel',
            'resolve',
            'install',
          }.contains(action)) {
        return _catalog.call(action!, id);
      }
    }
    final allowed =
        supports('flutterPages') ||
        (method == 'hostScanner' &&
            supports('apps.scan') &&
            supports('scanFrames')) ||
        (method == 'hostSettings' && _preference(args['page'])) ||
        (method == 'hostRoles' && supports('localRoles')) ||
        (method == 'hostManagement' &&
            args['page'] == 'apps.replays' &&
            supports('apps.replays') &&
            supports('publicReplays')) ||
        (method == 'hostManagement' &&
            args['page'] == 'devices' &&
            supports('bleSession')) ||
        (method == 'hostAccount' && _accountPage(args['page']));
    if (!allowed || args.containsKey('scope')) {
      throw PlatformException(code: 'unavailable');
    }
    final page = args['page'];
    if (method == 'hostAccount') {
      final result = await _accountPolicy.invoke(
        scope,
        signedIn,
        args,
        (request) => _call<Map>(method, request),
      );
      if (args['action'] == 'save' || result['redeemed'] == true) {
        accountRevision++;
      }
      return result;
    }
    if (method == 'hostSettings' &&
        page is String &&
        preferenceChoices.containsKey(page)) {
      if (args['action'] != 'read' &&
          (args['action'] != 'set' ||
              !preferenceChoices[page]!.contains(args['value']))) {
        throw PlatformException(code: 'invalid');
      }
      final result = await _call<Map>(method, args);
      return {'value': hostPreference(page, result['value'])};
    }
    if (method == 'hostManagement' && args['page'] == 'apps.replays') {
      return _replay(args);
    }
    if (method == 'hostSettings' &&
        args['page'] == 'profile.lexicon' &&
        _sharedLexicon) {
      return _lexiconSettings(args);
    }
    if (method == 'hostRoles' && page == 'roles' && args['action'] == 'list') {
      final inventory = await _call<Map>(method, args);
      return {
        ...Map<String, dynamic>.from(inventory),
        'rows': [
          for (final row in (inventory['rows'] as List).cast<Map>())
            {
              ...Map<String, dynamic>.from(row),
              'local': true,
              'editable': row['editable'] != false && row['builtin'] != true,
            },
        ],
      };
    }
    if (method == 'hostRoles' &&
        args['page'] == 'role.directory' &&
        const {'list', 'like', 'favorite'}.contains(args['action'])) {
      return _roleDirectory.handle(
        args,
        signedIn,
        (request) => _call<Map>(method, request),
      );
    }
    if (method == 'hostRoles' &&
        const {
          'save',
          'remove',
          'install',
          'update',
          'writeMemory',
        }.contains(args['action'])) {
      return _writeRole(args);
    }
    if (method == 'hostRoles' &&
        args['action'] == 'speak' &&
        supports('localRoles') &&
        supports('roleVoice')) {
      await _call<bool>(method, args);
      return {};
    }
    if (method == 'hostManagement' &&
        args['page'] == 'devices' &&
        supports('sharedBle')) {
      final radio = _radio;
      final owner = scope;
      final result = supports('androidPlugins')
          ? await radio.call(args)
          : await _catalog.devices.handle(args, radio.call);
      if (_closed || owner != scope) {
        throw PlatformException(code: 'account_changed');
      }
      return Map<String, dynamic>.from(result);
    }
    if (method == 'hostSettings' && args['page'] == 'profile.model') {
      final action = (args['action'] ?? 'read') as String;
      if (busy && ModelTasks.mutations.contains(action)) {
        throw PlatformException(code: 'busy');
      }
      final result = await _modelTasks.run(
        action,
        () => _call<Map>(method, args),
        readStatus: _readModelStatus,
      );
      return Map<String, dynamic>.from(result);
    }
    if (method == 'hostSettings' && args['page'] == 'profile.videos') {
      return videos.call(args);
    }
    final result = Map<String, dynamic>.from(await _call<Map>(method, args));
    if (method == 'hostManagement' &&
        args['page'] == 'services' &&
        result['items'] is List) {
      result['items'] = serviceInventory((result['items'] as List).cast<Map>());
    }
    return result;
  }

  bool get _sharedLexicon =>
      supports('hostPreferences') &&
      supports('profile.lexicon') &&
      !supports('flutterPages');
  ChatLexicon? _library;
  Keywords _keywords = const {};
  bool? _lexiconEnabled;
  bool? _companionAllowed;
  String? _companionRole;
  List<Map<String, String>>? _companionApps;
  int _lexiconRevision = 0;

  Future<Map<String, dynamic>> _lexiconSettings(
    Map<String, Object?> args,
  ) async {
    final revision = ++_lexiconRevision;
    final owner = scope;
    void check() {
      if (owner != scope || _closed || revision != _lexiconRevision) {
        throw PlatformException(code: 'cancelled');
      }
    }

    Map<String, dynamic> summary([int? row]) => {
      'count': _keywords.length,
      'enabled': _lexiconEnabled == true,
      'badRow': row,
      if (supports('gameCompanion')) ...{
        'companionAllowed': ?_companionAllowed,
        'companionRole': _companionRole,
        'companionApps': ?_companionApps,
      },
    };
    if (args['action'] == 'setCompanionAllowed' && supports('gameCompanion')) {
      final allowed = args['allowed'];
      if (allowed is! bool || _companionAllowed == null) {
        throw PlatformException(code: 'invalid');
      }
      final result = await _call<Map>('hostSettings', args);
      check();
      if (result['companionAllowed'] != allowed) {
        throw PlatformException(code: 'unavailable');
      }
      _companionAllowed = allowed;
      return summary();
    }
    if (args['action'] == 'selectCompanion' && supports('gameCompanion')) {
      final selection = await _call<Map>('hostSettings', args);
      check();
      final role = selection['companionRole'] as String;
      final entry = args['entryId'] ?? selection['entryId'];
      if (entry == null || _companionApps?.length == 1) _companionRole = role;
      if (entry != null && _companionApps != null) {
        _companionApps = [
          for (final app in _companionApps!)
            if (app['entryId'] == entry) {...app, 'roleId': role} else app,
        ];
      }
      return summary();
    }
    if (!const {'read', 'import', 'set', 'remove'}.contains(args['action'])) {
      throw PlatformException(code: 'invalid');
    }
    var state = await _call<Map>('hostSettings', args);
    check();
    final csv = state['csv'] as Uint8List?;
    final parsed = csv == null ? null : await compute(parseLexicon, csv);
    check();
    if (args['action'] == 'import') {
      if (parsed == null) throw PlatformException(code: 'invalid');
      if (parsed.badRow != null) return summary(parsed.badRow);
      state = await _call<Map>('hostSettings', {
        'page': 'profile.lexicon',
        'action': 'install',
        'csv': csv,
      });
      check();
    }
    _companionAllowed = state['companionAllowed'] as bool?;
    _companionRole = state['companionRole'] as String?;
    _companionApps = (state['companionApps'] as List?)
        ?.map((app) => Map<String, String>.from(app as Map))
        .toList();
    _lexiconEnabled = state['enabled'] == true;
    _keywords = parsed?.keywords ?? const {};
    return summary();
  }

  Future<String> _lexiconHint(String text, List<ChatLine> history) async {
    final owner = scope;
    try {
      if (_lexiconEnabled == null) {
        await _lexiconSettings({'page': 'profile.lexicon', 'action': 'read'});
      }
      if (_lexiconEnabled != true || scope != owner) return '';
      final library = _library ??= ChatLexicon(
        await rootBundle.loadString(lexiconAsset),
      );
      if (_lexiconEnabled != true || scope != owner) return '';
      final persona = roles.firstWhere((r) => r.id == roleId).lexiconTone;
      final recent = [
        for (final line in history)
          if (line.role == 'assistant' && !line.temporary) line.text,
      ];
      return library.enhance(
        '',
        library.examples(text, persona, recent, _keywords),
      );
    } catch (_) {
      // A missing or unreadable optional dictionary must not block a turn.
      return '';
    }
  }

  Future<void> _page(String page, [String? roleId]) async {
    if (page == 'services' &&
        supports('scoreSession') &&
        !usesServiceInventory) {
      return scoreAction('open');
    }
    if (supports('flutterPages') ||
        _preference(page) ||
        _accountPage(page) ||
        (supports('localRoles') &&
            const {
              'roles',
              'role.create',
              'role.edit',
              'role.directory',
            }.contains(page)) ||
        (page == 'apps.scan' && supports('scanFrames')) ||
        (page == 'apps.replays' && supports('publicReplays')) ||
        (page == 'devices' && supports('bleSession')) ||
        (page == 'services' && usesServiceInventory) ||
        (page == 'apps.home' && supports('sessionRecents'))) {
      final router = androidRouter;
      if (router == null || !supports(page)) {
        throw PlatformException(code: 'unavailable');
      }
      await router(page, roleId);
      return;
    }
    await _call<bool>('nativePage', {'page': page, 'role': ?roleId});
  }

  String companionRole = '';
  Map<String, String> profileDetails = const {};
  int stateRevision = 0;
  int inboxRevision = 0;
  int appRevision = 0, serviceRevision = 0;
  int accountRevision = 0;
  String? _thread;
  String? get thread => _thread;
  ChatKey get selected => (role: roleId, thread: _thread);
  final drafts = ChatDrafts();
  final streaming = StreamingReply();
  String get partial => streaming.text;
  String draftFor(ChatKey key) => drafts.read(key);
  Iterable<ChatKey> get draftKeys => drafts.keys;
  Map<String, Object?> _target(ChatKey key) => {'role': key.role};
  String scope = '', name = '', model = '', engine = 'local', roleId = '';
  bool signedIn = false,
      localReady = false,
      cloudReady = false,
      voice = false,
      loadingHistory = false,
      hasMore = false;
  List<ChatRole> roles = const [];
  List<ChatLine> messages = const [];
  Set<String> _capabilities = {};
  ({String token, Uint8List bytes, ChatKey key, String engine})? _photo;
  bool pickingImage = false;
  Uint8List? get attachment =>
      _photo?.key == selected && !busy ? _photo?.bytes : null;

  Future<void> _discardPhoto(String token) async {
    try {
      await _call<bool>('discardChatImage', {'token': token});
    } on PlatformException {
      // Native drafts are bound to this account and engine.
    }
  }

  void removeAttachment() {
    final old = _photo;
    if (old == null) return;
    _photo = null;
    unawaited(_discardPhoto(old.token));
    _update();
  }

  Future<void> pickImage() async {
    if (busy || pickingImage || roleId.isEmpty || !supports('pickChatImage')) {
      return;
    }
    final owner = scope;
    final key = selected;
    final source = engine;
    pickingImage = true;
    _update();
    try {
      final result = await _call<Map>('pickChatImage', _target(key));
      if (result.isEmpty || owner != scope) return;
      final token = result['token'] as String;
      if (selected != key ||
          busy ||
          engine != source ||
          !supports('pickChatImage')) {
        await _discardPhoto(token);
        return;
      }
      _photo = (
        token: token,
        bytes: result['bytes'] as Uint8List,
        key: key,
        engine: source,
      );
      error = null;
    } catch (e) {
      if (scope == owner && key == selected) error = businessError(e);
    } finally {
      if (scope == owner) {
        pickingImage = false;
        _update();
      }
    }
  }

  Future<Uint8List?> loadImage(ChatLine line) async {
    if (line.role != 'user' || line.image == null || !messages.contains(line)) {
      return null;
    }
    final key = selected;
    final data = await _store!.media(key, line.image!, 'image');
    return selected == key && messages.contains(line) ? data : null;
  }

  String get draft => draftFor(selected);
  set draft(String value) => drafts.write(selected, value);

  bool supports(String cap) => _capabilities.contains(cap);
  bool get busy => _turn != null;
  ChatLine? _replaying;
  ChatLine? get replaying => _replaying;
  int _voiceRevision = 0;
  bool get ready => scope.isNotEmpty;
  String? error, _turn;
  int _selection = 0;
  int _revision = 0, _history = 0, _seq = 0, _limit = 50;
  bool _closed = false;
  void _update() {
    if (!_closed) notifyListeners();
  }

  Future<dynamic> _incoming(MethodCall call) async {
    if (_closed) return;
    if (call.method == 'showTasks') {
      final args = call.arguments;
      if (args is Map && args['scope'] == scope && ready) showTasks?.call();
      return;
    }
    if (call.method == 'scoreChanged') {
      final args = call.arguments as Map;
      if (args['scope'] == scope && score != null) {
        _applyScore(args['value'] as Map);
      }
      return;
    }
    if (call.method == 'stateChanged') {
      await refresh();
      return;
    }
  }

  MethodChannel _transport(String method, Map<String, Object?> data) {
    if (!supports('androidPlugins')) return _port;
    return switch ((method, data['page'])) {
      ('webMarket', _) => const MethodChannel('phub/market-browser/v1'),
      ('hostManagement', _) => const MethodChannel('phub/device/v1'),
      ('hostSettings', 'profile.network') => const MethodChannel(
        'phub/network/v1',
      ),
      ('hostSettings', 'profile.voice' || 'profile.videos') =>
        const MethodChannel('phub/media/v1'),
      ('hostRoles', _) ||
      (
        'hostSettings',
        'profile.model' || 'profile.lexicon' || 'profile.api',
      ) => const MethodChannel('phub/agent/v1'),
      _ => _port,
    };
  }

  Future<T> _call<T>(
    String method, [
    Map<String, Object?> data = const {},
  ]) async {
    final owner = scope;
    if (!ready || _closed) throw PlatformException(code: 'account_changed');
    final value = await _transport(
      method,
      data,
    ).invokeMethod<T>(method, {'scope': owner, ...data});
    if (_closed || owner != scope) {
      throw PlatformException(code: 'account_changed');
    }
    if (value == null) throw PlatformException(code: 'failed');
    return value;
  }

  Future<void> refresh({bool refreshChat = true}) async {
    final revision = ++_revision;
    try {
      final s = (await _port.invokeMapMethod<String, dynamic>('state', {}))!;
      if (_closed || revision != _revision) return;
      final next = s['scope'] as String;
      final cards = [
        for (final row in s['roles'] as List)
          ChatRole(
            row['id'] as String,
            row['name'] as String,
            row['description'] as String? ?? '',
            editable: row['editable'] == true,
            lexiconTone: row['lexiconTone'] as String? ?? '',
            avatarRevision: row['avatarRevision'] as String? ?? '',
          ),
      ];
      if (next.isEmpty) throw const FormatException();
      final changedOwner = next != scope;
      if (changedOwner) {
        _reset(keepDrafts: true);
        scope = next;
      }
      storageKey = s['storageKey'] as String? ?? '';
      final owner = storageKey.isEmpty ? next : storageKey;
      if (_store?.owner != owner) {
        final directory = s['chatDirectory'] as String? ?? '';
        _store =
            createStore?.call(owner, directory) ??
            (storageKey.isEmpty ? null : ChatStore(owner, directory));
      }
      _localOwner =
          s['localAppsOwner'] as String? ?? LocalApps.storageOwner(storageKey);
      if (speech.owner != _localOwner) {
        final prefs = SpeechPreferences(_localOwner);
        await prefs.load();
        if (_closed || revision != _revision) return;
        speech = prefs;
      }
      appearance = hostPreference('profile.appearance', s['appearance']);
      language = hostPreference('profile.language', s['language']);
      _privateServices = s['privateServices'] as List? ?? const [];
      customReady = s['customReady'] == true;
      appVersion = s['appVersion'] as String? ?? '';
      companionRole = s['companionRole'] as String? ?? '';
      profileDetails =
          (s['profileDetails'] as Map?)?.cast<String, String>() ?? const {};
      stateRevision++;
      if (refreshChat || changedOwner) inboxRevision++;
      signedIn = s['signedIn'] == true;
      name = s['name'] as String;
      engine = s['engine'] as String;
      localReady = s['localReady'] == true;
      cloudReady = signedIn && s['cloudReady'] == true;
      model = _modelLabel(s);
      _roleVoice.clear();
      for (final row in (s['roles'] as List).cast<Map>()) {
        if (row['voice'] is bool) {
          _roleVoice[row['id'] as String] = row['voice'] as bool;
        }
      }
      voice = _roleVoice[roleId] ?? s['voice'] == true;
      roles = cards;
      _capabilities = Set<String>.from(s['capabilities'] as List);
      drafts.bind(next);
      drafts.retain(
        cards.map((r) => r.id).toSet(),
        threads: supports('threads'),
      );
      if (_photo != null &&
          (engine != _photo?.engine ||
              !supports('pickChatImage') ||
              !cards.any((r) => r.id == _photo?.key.role))) {
        removeAttachment();
      }
      if (!cards.any((r) => r.id == roleId) ||
          (_thread != null && !supports('threads'))) {
        _selection++;
        _thread = null;
        if (busy) unawaited(cancel());
        _history++;
        hasMore = loadingHistory = false;
        roleId = cards.firstOrNull?.id ?? '';
        voice = _roleVoice[roleId] ?? voice;
        messages = [];
        _limit = 50;
      }
      error = null;
      _update();
      if ((refreshChat || changedOwner) && !busy && roleId.isNotEmpty) {
        await _load();
      }
    } catch (e) {
      if (revision != _revision || _closed) return;
      _reset(keepDrafts: temporaryReadFailure(e));
      error = businessError(e);
      _update();
    }
  }

  VideoQueue? _videoQueue;
  VideoQueue get videos {
    if (!supports('flutterPages') && !_preference('profile.videos')) {
      throw PlatformException(code: 'unavailable');
    }
    return _videoQueue ??= VideoQueue(
      (request) => _call<Map>('hostSettings', request),
    );
  }

  Future<void> refreshChatData() async {
    if (!ready || _closed) return;
    inboxRevision++;
    if (!busy && roleId.isNotEmpty) {
      await _load();
    } else {
      _update();
    }
  }

  void _reset({bool keepDrafts = false}) {
    _devicePages.clear();
    _roleDirectory = RoleDirectory();
    unawaited(cancelRecording());
    _modelTasks.clear();
    _ble?.dispose();
    _ble = null;
    _videoQueue?.close();
    _videoQueue = null;
    _lexiconRevision++;
    _lexiconEnabled = null;
    _companionAllowed = null;
    _companionRole = null;
    _companionApps = null;
    _keywords = const {};
    score = null;
    if (_replaying != null) unawaited(stopVoice());
    _clearAgent();
    if (busy) unawaited(_stop(_turn!));
    _deviceInstall.revoke();
    _catalog.cancel();
    speech = SpeechPreferences('');
    playback.stop();
    _transcriber?.close();
    _transcriber = null;
    _store = null;
    _chatVersion = 0;
    _localOwner = storageKey = scope = name = model = roleId = '';
    streaming.clear();
    _retireMarket();
    _listedReplays.clear();
    _accountPolicy.reset();
    _memoryOffers.clear();
    _replayRevision++;
    _privateServices = const [];
    customReady = false;
    signedIn = localReady = cloudReady = voice = loadingHistory = hasMore =
        false;
    _turn = null;
    _selection++;
    _thread = null;
    drafts.disconnect(temporary: keepDrafts);
    _photo = null;
    pickingImage = false;
    appVersion = '';
    companionRole = '';
    profileDetails = const {};
    inboxRevision++;
    _capabilities.clear();
    roles = [];
    messages = [];
    _history++;
    _limit = 50;
  }

  Future<void> _load() async {
    if (_replaying != null) unawaited(stopVoice());
    final revision = ++_history;
    loadingHistory = true;
    _update();
    try {
      final key = selected;
      final store = _store;
      final local = await store?.read(key, _limit);
      if (revision != _history || busy) return;
      _chatVersion = local?['id'] as int? ?? 0;
      final rows = local?['rows'] as List? ?? const [];
      final previous = messages.where((line) => !line.temporary).toList();
      final offset = rows.length - previous.length;
      // Keep completed activity only for an unchanged, matching conversation
      // suffix when refreshing the current thread or loading older messages.
      final matches =
          offset >= 0 &&
          previous.asMap().entries.every((entry) {
            final row = rows[offset + entry.key];
            return row['role'] == entry.value.role &&
                row['text'] == entry.value.text;
          });
      messages = [
        for (final (index, row) in rows.indexed)
          ChatLine(
            row['role'] as String,
            row['text'] as String,
            steps: row['steps'] != null
                ? storedSteps(row['steps'])
                : matches && index >= offset
                ? previous[index - offset].steps
                : const [],
            image: row['image'] as String?,
            recording: row['recording'] as String?,
            durationMs: int.tryParse('${row['durationMs']}') ?? 0,
          ),
      ];
      hasMore = messages.length >= _limit && _limit < 200;
    } catch (e) {
      if (revision == _history) error = businessError(e);
    } finally {
      if (revision == _history) {
        loadingHistory = false;
        _update();
      }
    }
  }

  Future<void> moreHistory() async {
    if (loadingHistory || busy || !hasMore) return;
    _limit += 50;
    await _load();
  }

  Future<void> selectRole(String id, {String? thread}) async {
    if (!roles.any((r) => r.id == id)) return;
    if (thread != null && (!supports('threads') || thread.isEmpty)) {
      throw PlatformException(code: 'invalid');
    }
    final change = ++_selection;
    if (selected == (role: id, thread: thread)) return;
    final owner = scope;
    await cancel();
    if (_closed || owner != scope || change != _selection) return;
    removeAttachment();
    _clearAgent();
    roleId = id;
    voice = _roleVoice[id] ?? voice;
    _thread = thread;
    _limit = 50;
    streaming.clear();
    error = null;
    messages = [];
    hasMore = false;
    await _load();
  }

  Future<bool> newThread(String id) async {
    if (!supports('threads') ||
        !supports('newThread') ||
        !roles.any((r) => r.id == id)) {
      throw PlatformException(code: 'unavailable');
    }
    if (busy) throw PlatformException(code: 'busy');
    final handle = createThread();
    await selectRole(id, thread: handle);
    return selected == (role: id, thread: handle);
  }

  Future<void> clear() async {
    if (busy || roleId.isEmpty) return;
    final owner = scope;
    try {
      await clearConversation(selected);
    } catch (e) {
      if (scope == owner) {
        error = businessError(e);
        _update();
      }
    }
  }

  Future<void> send(
    String text, {
    String? recording,
    Uint8List? wav,
    int durationMs = 0,
  }) async {
    text = text.trim();
    if (_roleWrites.contains(scope) ||
        (text.isEmpty && attachment == null) ||
        busy ||
        pickingImage ||
        roleId.isEmpty ||
        _closed) {
      return;
    }
    final photo = _photo?.key == selected ? _photo : null;
    if (photo != null &&
        (engine != photo.engine || !supports('pickChatImage'))) {
      return;
    }
    if (_replaying != null || voice) unawaited(stopVoice());
    _selection++;
    final request = '${DateTime.now().microsecondsSinceEpoch}-${++_seq}';
    _clearAgent();
    _turn = request;
    _history++;
    loadingHistory = false;
    error = null;
    streaming.clear();
    if (recording == null) draft = '';
    final previous = messages;
    final key = selected;
    final version = _chatVersion;
    final store = _store;
    final sourceEngine = engine;
    final transport = _transportForTurn = createTransport();
    final question = text.isEmpty ? '请描述这张图片。' : text;
    Uint8List? jpeg;
    messages = [
      ...previous,
      ChatLine(
        'user',
        text,
        preview: photo?.bytes,
        recording: recording,
        durationMs: durationMs,
      ),
    ];
    _update();
    try {
      final customVoice = speech.active(SpeechKind.tts);
      final voiceRevision = _voiceRevision;
      final agent = _agent = createChatTurn();
      bool current() =>
          !_closed &&
          _turn == request &&
          identical(agent, _agent) &&
          key == selected &&
          sourceEngine == engine &&
          store == _store;
      final policy = {
        'text': question,
        'role': key.role,
        'engine': sourceEngine,
        'attachment': photo != null || recording != null || wav != null,
        'services': _privateServices,
        'serviceId': score?['serviceId'],
        'reading': score?['reading'] == true,
        'session': score?['session'],
      };
      Map? checkCounter([Map? receipt]) {
        final decision = counterDecision({...policy, 'receipt': ?receipt});
        if (!current()) throw PlatformException(code: 'cancelled');
        if (decision?['error'] case final String code) {
          throw PlatformException(code: code);
        }
        return decision;
      }

      final counter = question.startsWith('/') ? checkCounter() : null;
      final private = counter != null;
      Future<Map> readCounter(Map grant) async {
        final receipt = await _call<Map>('readCounter', {
          ..._target(key),
          'requestId': request,
          'engine': sourceEngine,
          'session': grant['session'],
          'serviceId': grant['serviceId'],
        });
        if (score?['session'] != grant['session'] ||
            score?['serviceId'] != grant['serviceId']) {
          throw PlatformException(code: 'cancelled');
        }
        return checkCounter(receipt)!;
      }

      final context = !private && _sharedLexicon && photo == null
          ? await _lexiconHint(text, previous)
          : '';
      if (!current()) return;
      final result = private
          ? await readCounter(counter)
          : await agent.run(
              {
                if (customVoice != null) 'externalSpeech': true,
                ..._target(selected),
                'requestId': request,
                'text': text.isEmpty ? '请描述这张图片。' : text,
                if (context.isNotEmpty && supports('chatScene'))
                  'scene': context,
                'attachment': ?photo?.token,
                'recording': ?recording,
              },
              (input) {
                if (!current()) throw PlatformException(code: 'cancelled');
                if (input['toolReply'] case final String reply) {
                  return Future.value({'text': reply});
                }
                return transport.generate(
                  input: input,
                  engine: sourceEngine,
                  jpeg: jpeg,
                  access: (refresh) {
                    if (!current()) throw PlatformException(code: 'cancelled');
                    _requireModel(sourceEngine, role: key.role);
                    return _call<Map>('modelAccess', {
                      ..._target(key),
                      'revision': ?input['contextRevision'],
                      'engine': sourceEngine,
                      'requestId': request,
                      'hasImage': photo != null,
                      if (refresh) 'refresh': true,
                    });
                  },
                  delta: agent.delta,
                );
              },
              (piece) {
                if (!current()) return;
                streaming.append(piece);
              },
              (step) {
                if (current()) _step(step);
              },
              readContext: () async {
                if (!current()) throw PlatformException(code: 'cancelled');
                final history = previous
                    .where((line) => !line.temporary)
                    .toList()
                    .reversed
                    .take(18)
                    .toList()
                    .reversed;
                final raw = await _call<Map>('roleData', {
                  ..._target(key),
                  'engine': sourceEngine,
                  'hasImage': photo != null,
                  'attachment': ?photo?.token,
                });
                if (!current()) throw PlatformException(code: 'cancelled');
                if (raw['engine'] != sourceEngine) {
                  throw PlatformException(code: 'cancelled');
                }
                jpeg = raw['jpeg'] as Uint8List?;
                if (photo != null && jpeg == null) {
                  throw PlatformException(code: 'invalid');
                }
                var examples = const <String>[];
                if (raw['keywords'] case final Map entries) {
                  final keywords = <String, List<String>>{
                    for (final item in entries.entries)
                      item.key as String: List<String>.from(item.value),
                  };
                  final library = _library ??= ChatLexicon(
                    await rootBundle.loadString(lexiconAsset),
                  );
                  final persona =
                      [
                        raw['prompt'],
                        raw['original'],
                        raw['description'],
                      ].whereType<String>().firstWhere(
                        (s) => s.trim().isNotEmpty,
                        orElse: () => '',
                      );
                  examples = library.examples(question, persona, [
                    for (final line in history)
                      if (line.role == 'assistant') line.text,
                  ], keywords);
                }
                final search = photo == null
                    ? await transport.search(raw['searchUrl'], question)
                    : null;
                if (!current()) throw PlatformException(code: 'cancelled');
                return {
                  ...raw,
                  'history': [
                    for (final line in history)
                      {'role': line.role, 'text': line.text},
                  ],
                  if (search != null) 'search': [search],
                  if (examples.isNotEmpty) 'examples': examples,
                };
              },
            );
      if (!current()) throw PlatformException(code: 'cancelled');
      final reply = result['text'] as String;
      if (reply.trim().isEmpty) throw const FormatException();
      String? mediaId;
      if (store != null && result['temporary'] != true && !private) {
        mediaId = await store.append(
          key,
          version,
          question,
          reply,
          chatStatus.value,
          jpeg: jpeg,
          wav: wav,
          durationMs: durationMs,
        );
        if (!current()) return;
        _chatVersion = int.parse(mediaId.substring(4));
      }
      if (_photo == photo) {
        _photo = null;
        if (photo != null) unawaited(_discardPhoto(photo.token));
      }
      messages = [
        ...previous,
        ChatLine(
          'user',
          text,
          temporary: private || result['temporary'] == true,
          preview: photo?.bytes,
          image: jpeg == null ? null : mediaId,
          recording: wav != null ? mediaId ?? recording : recording,
          durationMs: durationMs,
        ),
        ChatLine(
          'assistant',
          reply,
          temporary: private || result['temporary'] == true,
          steps: chatStatus.value,
        ),
      ];
      if (!private && result['temporary'] != true) inboxRevision++;
      if (!private &&
          result["temporary"] != true &&
          voice &&
          customVoice == null &&
          voiceRevision == _voiceRevision &&
          supports('voice')) {
        unawaited(
          _call<bool>('speakText', {
            ..._target(key),
            'text': reply,
            'replay': false,
          }).catchError((_) => false),
        );
      }
      if (!private &&
          result["temporary"] != true &&
          customVoice != null &&
          voice &&
          voiceRevision == _voiceRevision &&
          customVoice == speech.active(SpeechKind.tts)) {
        unawaited(_playReply(customVoice, messages.last));
      }
    } catch (e) {
      if (_closed || request != _turn) return;
      messages = previous;
      final pending = chatStatus.value.lastOrNull;
      if (pending?.phase == StepPhase.running) _step(pending!.failed());
      if (draft.isEmpty) draft = text;
      error = businessError(e);
      if (e is PlatformException && e.code == 'account_changed') {
        unawaited(refresh());
      }
    } finally {
      transport.close();
      if (identical(transport, _transportForTurn)) _transportForTurn = null;
      if (request == _turn) {
        _agent = null;
        _turn = null;
        streaming.clear();
        _update();
      }
    }
  }

  Future<void> _stop(String id) async {
    try {
      await _call<bool>('cancel', {'requestId': id});
    } catch (_) {}
  }

  bool canReplay(ChatLine line) =>
      supports('replayVoice') &&
      !busy &&
      !loadingHistory &&
      (line.role == 'assistant' ||
          (line.role == 'user' && line.recording != null)) &&
      !line.temporary &&
      line.text.trim().isNotEmpty &&
      messages.reversed.take(200).contains(line);

  Future<void> _playReply(SpeechConfig config, ChatLine line) async {
    final revision = ++_voiceRevision;
    _replaying = line;
    error = null;
    _update();
    try {
      await playback.play(config, line.text);
    } catch (e) {
      if (revision == _voiceRevision) error = businessError(e);
    } finally {
      if (revision == _voiceRevision) {
        _replaying = null;
        _update();
      }
    }
  }

  Future<void> replayVoice(ChatLine line) async {
    if (_closed || !canReplay(line)) return;
    if (identical(line, _replaying)) return stopVoice();
    final tts = speech.active(SpeechKind.tts);
    if (line.recording == null && tts != null) return _playReply(tts, line);
    if (line.recording != null || _replaying?.recording != null) {
      await stopVoice();
      if (!canReplay(line)) return;
    }
    // Native playback replaces its predecessor. A delayed completion must
    // never clear a newer play request, even for two identical replies.
    final revision = ++_voiceRevision;
    _replaying = line;
    error = null;
    _update();
    try {
      if (line.recording != null) {
        final wav = await _store!.media(selected, line.recording!, 'recording');
        if (revision == _voiceRevision && canReplay(line)) {
          await playback.playRecording(wav);
        }
        return;
      }
      await _call<bool>('speakText', {
        'replay': true,
        ..._target(selected),
        'text': line.text,
      });
    } catch (e) {
      if (revision == _voiceRevision) error = businessError(e);
    } finally {
      if (revision == _voiceRevision) {
        _replaying = null;
        _update();
      }
    }
  }

  Future<void> stopVoice() async {
    playback.stop();
    _voiceRevision++;
    if (_replaying != null) {
      _replaying = null;
      _update();
    }
    if (!supports('voice') && !supports('replayVoice')) return;
    try {
      await _call<bool>('stopVoice');
    } catch (_) {}
  }

  Future<void> cancel() async {
    final id = _turn;
    if (id == null) {
      await stopVoice();
      return;
    }
    _clearAgent();
    _turn = null;
    streaming.clear();
    if (messages.lastOrNull?.role == 'user') {
      if (draft.isEmpty) draft = messages.last.text;
      messages = messages.sublist(0, messages.length - 1);
    }
    _update();
    await _stop(id);
  }

  Future<void> setVoice(bool enabled) async {
    final owner = scope;
    try {
      final role = roleId;
      final saved = await _call<bool>('settings', {
        'voice': enabled,
        if (_roleVoice.containsKey(role)) 'role': role,
      });
      if (_closed || scope != owner) return;
      if (!saved) throw StateError('Voice setting was not saved');
      if (_roleVoice.containsKey(role)) {
        _roleVoice[role] = enabled;
        if (roleId != role) return;
      }
      voice = enabled;
      _update();
      if (!enabled) await stopVoice();
    } catch (e) {
      if (_closed || scope != owner) return;
      error = businessError(e);
      _update();
    }
  }

  String _modelLabel(Map state) {
    final names = state['models'] as Map?;
    final label = (names == null ? state['model'] : names[engine]) as String?;
    if (label != null && label.trim().isNotEmpty) return label;
    return switch (engine) {
      'custom' => '自定义 API 未配置',
      'cloud' => 'PHub 云端',
      _ => '未安装本地模型',
    };
  }

  // Recheck the active account on every credential request, including retry.
  // A missing provider never implicitly switches the conversation to another.
  void _requireModel(Object? route, {String? role}) {
    final error = switch (route) {
      'local' => localReady ? null : 'model_missing',
      'custom' => customReady ? null : 'unavailable',
      'cloud' =>
        signedIn && cloudReady && !(role?.startsWith('local:') ?? false)
            ? null
            : 'unauthorized',
      _ => 'invalid',
    };
    if (error != null) throw PlatformException(code: error);
  }

  Future<void> configure(Map<String, Object?> settings) async {
    final owner = scope;
    if (settings.containsKey('engine')) {
      await _modelTasks.run('select', () async {
        _requireModel(settings['engine']);
        await cancel();
        if (owner != scope) throw PlatformException(code: 'account_changed');
        _requireModel(settings['engine']);
        await _call<bool>('settings', settings);
        return const {};
      }, readStatus: _readModelStatus);
    } else {
      await _call<bool>('settings', settings);
    }
    if (owner != scope) return;
    await refresh();
  }

  Future<void> rolePage(String page, {ChatRole? role}) async {
    if (!ready ||
        busy ||
        !supports(page) ||
        !const {'role.create', 'role.edit', 'role.directory'}.contains(page)) {
      return;
    }
    if (page == 'role.edit'
        ? role == null || !role.editable || !roles.contains(role)
        : role != null) {
      return;
    }
    final owner = scope;
    try {
      await _page(page, role?.id);
    } on PlatformException catch (e) {
      if (e.code != 'cancelled') rethrow;
    }
    if (scope == owner && !_closed) await refresh();
  }

  Future<Map> _visit(String action, [String? handle, String? entryId]) {
    if (!supports('storedVisits')) throw PlatformException(code: 'unavailable');
    return _call<Map>('visits', {
      'action': action,
      'handle': ?handle,
      'entryId': ?entryId,
    });
  }

  Future<Map<String, String?>> installedIcons(bool refresh) async =>
      (await _call<Map>('installedIcons', {
        'refresh': refresh,
      })).cast<String, String?>();

  Future<List<RecentGame>> visits() async {
    final data = await _visit('list');
    return [
      for (final row in (data['items'] as List).cast<Map>()) RecentGame(row),
    ];
  }

  Future<void> resolveVisit(RecentGame row) async {
    final data = await _visit('resolve', row.handle);
    if (data['entryId'] != row.entry) {
      throw PlatformException(code: 'stale_entry');
    }
  }

  Future<void> resumeGameVisit(String handle, {String? entryId}) async {
    if (!supports('publicReplays') || !handle.startsWith('game:')) {
      throw PlatformException(code: 'unavailable');
    }
    await _visit('resume', handle, entryId);
  }

  Future<void> hideVisit(RecentGame row) async {
    await _visit('hide', row.handle);
  }

  Future<void> restoreGameVisit(RecentGame row) async {
    if (!row.handle.startsWith('game:') || !supports('publicReplays')) {
      throw PlatformException(code: 'unavailable');
    }
    await _visit('restore', row.handle);
  }

  Future<String> visitReplay(RecentGame row) async {
    final data = await _visit('replay', row.handle);
    return data['text'] as String;
  }

  Future<void> openNativePage(String page) async {
    // Flutter settings apply changes at the point of mutation. Reloading the
    // entire host (and its chat history) during the reverse animation makes a
    // read-only visit expensive. Native-only routes still need that sync.
    final flutterProfile = page == 'apps.replays'
        ? supports('flutterPages') || supports('publicReplays')
        : page.startsWith('profile.') &&
              (supports('flutterPages') ||
                  _preference(page) ||
                  _accountPage(page));
    await _page(page);
    if (!flutterProfile) await refresh();
  }

  Future<List<Conversation>> conversations() async {
    if (!supports('conversations')) return const [];
    final owner = scope;
    final rows = await _store?.list(_names) ?? const <Map>[];
    if (owner != scope) throw PlatformException(code: 'account_changed');
    final byId = {for (final role in roles) role.id: role};
    final seen = <ChatKey>{};
    final entries = <Conversation>[];
    for (final row in rows.cast<Map>()) {
      final role = byId[row['role']];
      if (role == null) continue;
      final handle = row['thread'];
      if (handle != null &&
          (!supports('threads') || handle is! String || handle.isEmpty)) {
        continue;
      }
      final entry = Conversation(
        role,
        row['text'] as String,
        row['updatedAt'] as int,
        thread: handle as String?,
      );
      if (seen.add(entry.key)) entries.add(entry);
    }
    return entries;
  }

  Future<List<ArchivedChat>> allConversations() async {
    if (!supports('allConversations')) {
      throw PlatformException(code: 'unavailable');
    }
    final owner = scope;
    final rows = await _store?.list(_names, archive: true) ?? const <Map>[];
    if (owner != scope) throw PlatformException(code: 'account_changed');
    return [
      for (final row in rows.cast<Map>())
        ArchivedChat._(
          owner,
          (role: row['role'] as String, thread: row['thread'] as String?),
          row['id'] as int,
          row['name'] as String,
          row['text'] as String,
          row['updatedAt'] as int,
          !_names.containsKey(row['role'])
              ? null
              : (role: row['role'] as String, thread: row['thread'] as String?),
        ),
    ];
  }

  void _checkArchive(ArchivedChat row) {
    if (row._owner != scope) throw PlatformException(code: 'account_changed');
    if (busy) throw PlatformException(code: 'busy');
  }

  Future<void> discardConversation(ArchivedChat row) async {
    _checkArchive(row);
    if (row.key case final ChatKey key) return clearConversation(key);
    await _store!.clear(row._shared, revision: row._version);
    inboxRevision++;
    _update();
  }

  Future<bool> restoreConversation(
    ArchivedChat row,
    ChatRole destination,
  ) async {
    _checkArchive(row);
    if (!roles.contains(destination) ||
        destination.id == row.key?.role ||
        !supports('threads')) {
      throw PlatformException(code: 'invalid');
    }
    final thread = createThread();
    final target = (role: destination.id, thread: thread);
    await _store!.move(row._shared, target, row._version);
    if (row._owner != scope) return false;
    if (row.key case final ChatKey source) {
      drafts.move(source, target);
    }
    inboxRevision++;
    await selectRole(destination.id, thread: thread);
    return row._owner == scope && selected == target;
  }

  Future<void> clearConversation(ChatKey key) async {
    if (busy) throw PlatformException(code: 'busy');
    if (!roles.any((r) => r.id == key.role) ||
        (key.thread != null && (!supports('threads') || key.thread!.isEmpty))) {
      throw PlatformException(code: 'invalid');
    }
    if (key == selected && _replaying != null) unawaited(stopVoice());
    await _store?.clear(key);
    if (key == selected) _chatVersion = 0;
    drafts.write(key, '');
    if (_photo?.key == key) removeAttachment();
    inboxRevision++;
    if (key == selected && !busy) {
      _clearAgent();
      _history++;
      loadingHistory = hasMore = false;
      messages = [];
      error = null;
      if (key.thread != null) {
        _selection++;
        _thread = null;
        _limit = 50;
        await _load();
        return;
      }
    }
    _update();
  }

  Future<void> nativePage(String page) async {
    final owner = scope;
    try {
      await _page(page);
      if (page == 'devices' && owner == scope && supports('sharedBle')) {
        serviceRevision++;
        _update();
      }
      if (page == 'roles') await refresh();
    } catch (e) {
      if (scope != owner) return;
      error = businessError(e);
      _update();
    }
  }

  Future<void> account(String op, {String? modelId}) async {
    final owner = scope;
    await cancel();
    if (owner != scope) return;
    try {
      if (op == 'login' &&
          (supports('flutterPages') || _accountPage('login'))) {
        await _page('login');
      } else if (op == 'installModel' || op == 'installVision') {
        await _modelTasks.run(op, () async {
          await _call<bool>(op, {'id': ?modelId});
          return const {};
        }, readStatus: _readModelStatus);
      } else {
        await _call<bool>(op, {'id': ?modelId});
      }
    } on PlatformException catch (e) {
      if (e.code != 'account_changed') rethrow;
    } finally {
      await refresh();
    }
  }

  void marketInstalled(String kind) {
    if (kind == 'app') appRevision++;
    if (kind == 'service') serviceRevision++;
    _update();
  }

  Future<LocalEntry> downloadPackage(StoreItem item) async {
    final identity = scope;
    final owner = _localOwner;
    bool current() => !_closed && identity == scope && owner == _localOwner;
    if (_importing || !current()) throw PlatformException(code: 'busy');
    _importing = true;
    try {
      final library = await LocalApps.forOwner(owner);
      if (!current()) throw PlatformException(code: 'account_changed');
      if (!identical(_marketItem(false, item.id), item) || item.ownerOnly) {
        throw PlatformException(code: 'stale_entry');
      }
      final result = await library.download(item.package!, item.title, current);
      if (!current()) throw PlatformException(code: 'account_changed');
      _retireMarket();
      return result;
    } finally {
      _importing = false;
    }
  }

  // Offers and downloads have separate, owner-scoped handles. A later
  // query invalidates the older response even when the transport cannot cancel.
  final _marketReads = <bool, int>{};
  final _marketRows = <bool, List<StoreItem>>{};
  final _marketWrites = <(String, String)>{};
  int _marketSequence = 0;

  StoreItem _marketItem(bool downloaded, String id) {
    final matches = _marketRows[downloaded]
        ?.where((row) => row.id == id)
        .toList();
    if (id.isEmpty || matches == null || matches.length != 1) {
      throw PlatformException(code: 'stale_entry');
    }
    return matches.single;
  }

  Future<List<StoreItem>> items(
    bool downloaded,
    String query, {
    String? selection,
  }) async {
    final ticket = ++_marketSequence;
    _marketReads[downloaded] = ticket;
    _marketRows.remove(downloaded);
    final rows = await _listMarket(downloaded, query, selection: selection);
    if (_marketReads[downloaded] != ticket) {
      throw PlatformException(code: 'cancelled');
    }
    final handles = <String>{};
    if (rows.any((r) => r.id.isEmpty || !handles.add(r.id))) {
      throw PlatformException(code: 'invalid');
    }
    if (downloaded && rows.any((r) => r.verifiedAt != 0)) {
      rows.sort((a, b) => b.verifiedAt.compareTo(a.verifiedAt));
    }
    _marketRows[downloaded] = List.unmodifiable(rows);
    return rows;
  }

  Future<List<StoreItem>> _listMarket(
    bool downloaded,
    String query, {
    String? selection,
  }) async {
    if (query.length > 256) throw PlatformException(code: 'invalid');
    final search = selection == null && !downloaded
        ? query.trim().toLowerCase()
        : '';
    final identity = scope;
    bool matches(Map row) =>
        search.isEmpty ||
        ['title', 'description', 'kind', 'id'].any(
          (key) =>
              row[key] is String &&
              (row[key] as String).toLowerCase().contains(search),
        );
    Future<List<StoreItem>> offers(List raw) async {
      if (_closed || scope != identity) {
        throw PlatformException(code: 'account_changed');
      }
      final rows = raw.whereType<Map>().where(matches).toList();
      if (downloaded && !Platform.isAndroid) {
        final copies = await localEntries();
        if (_closed || scope != identity) {
          throw PlatformException(code: 'account_changed');
        }
        return [
          for (final row in rows.whereType<Map>()) StoreItem(row),
          for (final copy in copies)
            if (copy.project != null)
              StoreItem({
                'id': copy.id,
                'title': copy.title,
                'bytes': copy.bytes,
                'available': true,
                'installed': true,
                'remote': true,
              }, copy: copy),
        ];
      }
      if (!rows.any((r) => r['packageUrl'] is String)) {
        return rows.map((r) => StoreItem(r)).toList();
      }
      final copies = {
        for (final e in await localEntries())
          if (e.project != null) e.project: e,
      };
      if (_closed || scope != identity) {
        throw PlatformException(code: 'account_changed');
      }
      return rows.map((row) {
        final item = StoreItem(row);
        final offer = item.package;
        if (offer == null || item.ownerOnly) return item;
        final copy = copies[offer.project];
        return copy != null && copy.matches(offer)
            ? StoreItem(row, copy: copy)
            : item;
      }).toList();
    }

    final data = _call<List>(downloaded ? 'downloads' : 'market', {
      'query': query,
      'selection': ?selection,
    });
    if (downloaded ||
        selection != null ||
        !signedIn ||
        !supports('privateMarket')) {
      return offers(await data);
    }
    Future<List> ownerItems() async {
      try {
        return await _call<List>('privateMarket', {'query': query});
      } on PlatformException catch (error) {
        if (error.code == 'account_changed') rethrow;
        // Private listings may be unavailable on older servers.
        return const [];
      }
    }

    final owner = scope;
    final [standard, personal] = await Future.wait([data, ownerItems()]);
    if (_closed || owner != scope) {
      throw PlatformException(code: 'account_changed');
    }
    return [
      for (final row in personal.whereType<Map>())
        if (row['private'] == true && matches(row)) StoreItem(row),
      ...await offers(standard),
    ];
  }

  Future<bool> openPrivate(String id) async {
    if (!signedIn || !_marketItem(false, id).ownerOnly) {
      throw PlatformException(code: 'unauthorized');
    }
    return _call<bool>('openPrivate', {'id': id});
  }

  Future<String> privateTarget(StoreItem item) async {
    if (!item.ownerOnly ||
        !signedIn ||
        !supports('privateMarket') ||
        _marketItem(false, item.id).target != item.target) {
      throw PlatformException(code: 'unauthorized');
    }
    final target = await _call<String>('openPrivate', {'id': item.id});
    if (target.isEmpty || target != item.target) {
      throw PlatformException(code: 'invalid');
    }
    return target;
  }

  // Platform leases and release handles can change together on a successful
  // install. A racing read must not restore the superseded download handle.
  void _retireMarket() {
    _marketReads.clear();
    _marketRows.clear();
  }

  Future<bool> changeItem(bool remove, String id) async {
    final item = _marketItem(remove, id);
    if (item.ownerOnly ||
        item.copy != null ||
        item.package != null ||
        (!remove && !item.available)) {
      throw PlatformException(code: 'unavailable');
    }
    final key = (scope, item.inventoryKey);
    if (!_marketWrites.add(key)) throw PlatformException(code: 'busy');
    try {
      final changed = await _call<bool>(remove ? 'remove' : 'download', {
        'id': id,
      });
      if (changed) {
        _retireMarket();
      }
      return changed;
    } finally {
      _marketWrites.remove(key);
    }
  }

  Future<List<Map>> connectedItems(bool services) async {
    if (services && usesServiceInventory) {
      return ((await _servicePage('list', null))['items'] as List).cast<Map>();
    }
    final owner = scope;
    final rows = !services
        ? ((await _radio.snapshot())['items'] as List)
              .cast<Map>()
              .where((row) => row['remembered'] == true)
              .toList()
        : (await _call<List>('services')).cast<Map>();
    if (services) return serviceInventory(rows);
    if (supports('bleProbe') && signedIn && supports('serviceCatalog')) {
      await _catalog.devices.decorate(rows);
      if (owner != scope || _closed) {
        throw PlatformException(code: 'account_changed');
      }
    }
    return rows;
  }

  Future<bool> verifyLaunch(String id) =>
      _call<bool>('verifyLaunch', {'id': id});
  @override
  void dispose() {
    unawaited(cancelRecording());
    _modelTasks.clear();
    _ble?.dispose();
    _videoQueue?.close();
    if (score != null) unawaited(scoreAction('close').catchError((_) {}));
    _clearAgent();
    if (busy) unawaited(_stop(_turn!));
    _replaying = null;
    _transcriber?.close();
    unawaited(stopVoice());
    _port.setMethodCallHandler(null);
    _catalog.cancel();
    _closed = true;
    drafts.dispose();
    streaming.dispose();
    chatStatus.dispose();
    super.dispose();
  }
}
