import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:audioplayers/audioplayers.dart';
import 'package:flutter/services.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:http/http.dart' as http;
import 'package:path_provider/path_provider.dart';

enum SpeechKind { tts, asr }

class SpeechConfig {
  SpeechConfig({
    required this.base,
    required this.model,
    required this._key,
    required this.voice,
    required this.enabled,
  });
  final String base, model, voice, _key;
  final bool enabled;
  String get label => voice.isEmpty ? model : '$model-$voice';

  static SpeechConfig edit(
    SpeechKind kind, {
    required String address,
    required String model,
    required String key,
    String voice = '',
    SpeechConfig? previous,
  }) {
    var url = address.trim().replaceFirst(RegExp(r'/+$'), '');
    final suffix = kind == SpeechKind.tts
        ? '/audio/speech'
        : '/audio/transcriptions';
    if (url.endsWith(suffix)) {
      url = url.substring(0, url.length - suffix.length);
    }
    final uri = Uri.tryParse(url);
    if (uri == null ||
        uri.scheme != 'https' ||
        uri.host.isEmpty ||
        uri.userInfo.isNotEmpty ||
        uri.hasQuery ||
        uri.hasFragment ||
        model.trim().isEmpty ||
        kind == SpeechKind.tts && voice.trim().isEmpty) {
      throw PlatformException(code: 'speech_config');
    }
    final secret = key.trim().isEmpty && previous?.base == url
        ? previous!._key
        : key.trim();
    if (secret.isEmpty || RegExp(r'\s').hasMatch(secret)) {
      throw PlatformException(code: 'speech_key');
    }
    return SpeechConfig(
      base: url,
      model: model.trim(),
      key: secret,
      voice: kind == SpeechKind.tts ? voice.trim() : '',
      enabled: true,
    );
  }
}

class SpeechPreferences {
  SpeechPreferences(this.owner);
  final String owner;
  static const storage = FlutterSecureStorage(
    mOptions: MacOsOptions(usesDataProtectionKeychain: false),
  );
  final _configs = <SpeechKind, SpeechConfig>{};
  SpeechConfig? operator [](SpeechKind kind) => _configs[kind];
  SpeechConfig? active(SpeechKind kind) =>
      this[kind]?.enabled == true ? this[kind] : null;
  String language = 'zh-Hans';
  Future<void> selectLanguage(String next) async {
    if (owner.isEmpty || !['zh-Hans', 'en'].contains(next)) {
      throw PlatformException(code: 'invalid');
    }
    await storage.write(key: 'phub.asr.language.$owner', value: next);
    final custom = active(SpeechKind.asr);
    if (custom != null) await save(SpeechKind.asr, custom, enabled: false);
    language = next;
  }

  String _name(SpeechKind kind) => 'phub.speech.v1.$owner.${kind.name}';
  Future<void> load() async {
    if (owner.isEmpty) return;
    try {
      if (await storage.read(key: 'phub.asr.language.$owner') == 'en') {
        language = 'en';
      }
    } catch (_) {
      /* Default to local Mandarin when storage is unavailable. */
    }
    for (final kind in SpeechKind.values) {
      try {
        final value = await storage.read(key: _name(kind));
        if (value == null) continue;
        final row = jsonDecode(value) as Map;
        _configs[kind] = SpeechConfig(
          base: row['base'],
          model: row['model'],
          key: row['key'],
          voice: row['voice'],
          enabled: row['enabled'] == true,
        );
      } catch (_) {
        /* Missing or locked platform vaults must not prevent local chat. */
      }
    }
  }

  Future<void> save(
    SpeechKind kind,
    SpeechConfig? value, {
    bool enabled = true,
  }) async {
    if (owner.isEmpty) throw PlatformException(code: 'unavailable');
    try {
      if (value == null) {
        await storage.delete(key: _name(kind));
        _configs.remove(kind);
      } else {
        await storage.write(
          key: _name(kind),
          value: jsonEncode({
            'base': value.base,
            'model': value.model,
            'key': value._key,
            'voice': value.voice,
            'enabled': enabled,
          }),
        );
        _configs[kind] = SpeechConfig(
          base: value.base,
          model: value.model,
          key: value._key,
          voice: value.voice,
          enabled: enabled,
        );
      }
    } catch (_) {
      throw PlatformException(code: 'speech_storage');
    }
  }
}

class SpeechApi {
  SpeechApi({http.Client? client}) : _client = client ?? http.Client();
  final http.Client _client;
  void close() => _client.close();

  Future<Uint8List> _send(
    SpeechConfig config,
    http.BaseRequest request,
    int limit,
  ) async {
    request.followRedirects = false;
    request.headers['Authorization'] = 'Bearer ${config._key}';
    final response = await _client
        .send(request)
        .timeout(const Duration(seconds: 90));
    if (response.statusCode != 200) {
      throw PlatformException(
        code: switch (response.statusCode) {
          401 || 403 => 'speech_auth',
          429 => 'speech_limit',
          _ => 'speech_failed',
        },
      );
    }
    final bytes = BytesBuilder(copy: false);
    await for (final part in response.stream.timeout(
      const Duration(seconds: 30),
    )) {
      if (bytes.length + part.length > limit) {
        throw PlatformException(code: 'speech_failed');
      }
      bytes.add(part);
    }
    if (bytes.isEmpty) throw PlatformException(code: 'speech_failed');
    return bytes.takeBytes();
  }

  Future<Uint8List> synthesize(SpeechConfig config, String text) async {
    final request =
        http.Request('POST', Uri.parse('${config.base}/audio/speech'))
          ..headers['Content-Type'] = 'application/json'
          ..bodyBytes = utf8.encode(
            jsonEncode({
              'model': config.model,
              'voice': config.voice,
              'input': text,
              'response_format': 'mp3',
            }),
          );
    return _send(config, request, 16 << 20);
  }

  Future<String> transcribe(
    SpeechConfig config,
    File file, {
    bool allowSilence = false,
  }) async {
    final size = await file.length();
    final ext = file.path.split('.').last.toLowerCase();
    if (size <= 0 ||
        size > 25 * 1024 * 1024 ||
        !audioExtensions.contains(ext)) {
      throw PlatformException(code: 'speech_file');
    }
    return _transcribePart(
      config,
      http.MultipartFile(
        'file',
        file.openRead(0, size),
        size,
        filename: 'audio.$ext',
      ),
      allowSilence,
    );
  }

  /// One bounded video excerpt, streamed straight from the private PCM mailbox.
  Future<String> transcribeWav(
    SpeechConfig config,
    Uint8List header,
    Stream<List<int>> pcm,
    int bytes,
  ) {
    if (header.length != 44 || bytes <= 0 || bytes.isOdd || bytes > 320000) {
      throw PlatformException(code: 'speech_file');
    }
    Stream<List<int>> stream() async* {
      yield header;
      yield* pcm;
    }

    return _transcribePart(
      config,
      http.MultipartFile('file', stream(), 44 + bytes, filename: 'audio.wav'),
      true,
    );
  }

  Future<String> _transcribePart(
    SpeechConfig config,
    http.MultipartFile audio,
    bool allowSilence,
  ) async {
    final request =
        http.MultipartRequest(
            'POST',
            Uri.parse('${config.base}/audio/transcriptions'),
          )
          ..fields['model'] = config.model
          ..files.add(audio);
    final body = jsonDecode(utf8.decode(await _send(config, request, 2 << 20)));
    if (body is! Map ||
        body['text'] is! String ||
        (!allowSilence && (body['text'] as String).trim().isEmpty)) {
      throw PlatformException(code: 'speech_failed');
    }
    return (body['text'] as String).trim();
  }
}

const audioExtensions = [
  'mp3',
  'wav',
  'm4a',
  'mp4',
  'webm',
  'ogg',
  'flac',
  'mpeg',
  'mpga',
];

class SpeechPlayback {
  SpeechApi? _api;
  AudioPlayer? _player;
  Completer<void>? _cancel;
  void stop() {
    _api?.close();
    _api = null;
    _cancel?.complete();
    _cancel = null;
    final player = _player;
    _player = null;
    if (player != null) unawaited(player.dispose().catchError((_) {}));
  }

  Future<void> playRecording(Uint8List wav) async {
    stop();
    final cancel = _cancel = Completer<void>();
    final player = _player = AudioPlayer();
    try {
      final done = player.onPlayerComplete.first;
      await player.play(BytesSource(wav, mimeType: 'audio/wav'));
      await Future.any([done, cancel.future])
          .timeout(const Duration(seconds: 65));
    } finally {
      if (_player == player) stop();
    }
  }

  Future<void> play(SpeechConfig config, String text) async {
    stop();
    final cancel = _cancel = Completer<void>();
    final api = _api = SpeechApi();
    Directory? dir;
    try {
      final runes = text.runes.iterator;
      while (!cancel.isCompleted) {
        final part = StringBuffer();
        while (part.length < 3800 && runes.moveNext()) {
          part.writeCharCode(runes.current);
          if (part.length > 500 &&
              '。！？!?\n'.contains(String.fromCharCode(runes.current))) {
            break;
          }
        }
        if (part.isEmpty) break;
        final bytes = await api.synthesize(config, part.toString());
        if (cancel.isCompleted) return;
        dir ??= await (await getTemporaryDirectory()).createTemp(
          'phub-speech-',
        );
        final file = await File('${dir.path}/reply.mp3').writeAsBytes(bytes);
        if (cancel.isCompleted) return;
        final player = _player = AudioPlayer();
        final done = Completer<void>();
        final sub = player.onPlayerComplete.listen((_) {
          if (!done.isCompleted) done.complete();
        });
        try {
          await player.play(DeviceFileSource(file.path));
          await Future.any([done.future, cancel.future])
              .timeout(const Duration(minutes: 12));
        } finally {
          await sub.cancel();
          if (_player == player) {
            _player = null;
            await player.dispose();
          }
        }
      }
    } catch (e) {
      if (!cancel.isCompleted) {
        if (e is PlatformException && e.code.startsWith('speech_')) rethrow;
        throw PlatformException(code: 'speech_failed');
      }
    } finally {
      if (_api == api) stop();
      if (dir != null) {
        try {
          await dir.delete(recursive: true);
        } on FileSystemException {
          /* OS cache may be locked during shutdown. */
        }
      }
    }
  }
}
