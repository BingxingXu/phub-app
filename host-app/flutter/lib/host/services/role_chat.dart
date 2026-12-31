import 'dart:async';
import 'dart:convert';

import 'package:flutter/services.dart';

import 'chat_ffi.dart';
import 'rig_skill.dart';
import 'rig_tools.dart';

typedef ChatModel = Future<Map> Function(Map<String, Object?>);
typedef ChatStatus = void Function(ChatStep);

enum StepPhase { running, done, failed }

/// Only display-safe labels and explicitly formatted results reach the UI.
/// Credentials, model inputs and arbitrary MCP payloads stay out of the transcript.
class ChatStep {
  const ChatStep(this.name, this.phase, {this.tool = false, this.result});
  final String name;
  final StepPhase phase;
  final bool tool;
  final String? result;

  ChatStep failed() => ChatStep(name, StepPhase.failed, tool: tool);
}

/// A single conversation turn. Rust owns the agent and requests a model stream.
/// The caller commits the result only after the stream and Rig agree.
class RoleChatTurn {
  RoleChatTurn({RigMcp? clock})
    : _clock = clock ?? RigMcp(_clockRpc, {'local_time'});

  static const skill = 'role-chat';
  final RigMcp _clock;
  final _stop = RigCancellation();
  final _chunks = StreamController<String>();
  bool _sent = false;
  bool _streamed = false;

  void cancel() {
    _stop.cancel();
    if (!_chunks.isClosed) unawaited(_chunks.close());
  }

  void delta(String piece) {
    if (!_sent || _chunks.isClosed || piece.isEmpty) return;
    _chunks.add(
      _frame({'content': piece, if (!_streamed) 'role': 'assistant'}),
    );
    _streamed = true;
  }

  static String _frame(RigJson delta, [String? finish]) {
    final chunk = {
      'id': 'role',
      'model': 'host',
      'created': 0,
      'object': 'chat.completion.chunk',
      'choices': [
        {'index': 0, 'delta': delta, 'finish_reason': finish},
      ],
    };
    return 'data: ${jsonEncode(chunk)}\n\n';
  }

  Future<Map> run(
    Map<String, Object?> args,
    ChatModel model,
    void Function(String) onDelta,
    ChatStatus onStatus, {
    required Future<Map> Function() readContext,
  }) async {
    final source = await _stop.wait(readContext());
    // The native score service owns its private, single-use grant. It must
    // never receive ordinary conversation history, persona or attachments.
    if (source['private'] == true) {
      return _stop.wait(model(args));
    }
    final context = await _stop.wait(RoleChatContext.load(source, args));
    final prompt = args['text'] as String;
    final time =
        args['attachment'] == null &&
        RegExp(
          r'^(?:/time|(?:请问)?(?:现在|今天)?(?:几点(?:了|钟)?|几月几号|星期几|日期|时间))[?？。！! ]*$',
        ).hasMatch(prompt);
    final tools = <String, RigTool>{};
    String? clockResult;
    if (time) {
      try {
        final catalog = await _stop.wait(_clock.discover());
        final tool = catalog['local_time'];
        if (tool == null) throw const RigFailure('unavailable_tool');
        tools['local_time'] = RigTool(tool.description, tool.schema, (
          args,
        ) async {
          final result = await tool.call(args);
          clockResult = _formatClock(result as Map, prompt);
          return result;
        });
      } catch (_) {
        onStatus(const ChatStep('local_time', StepPhase.failed, tool: true));
        rethrow;
      }
    }
    Map? receipt;
    Future<void> provide(RigJson body) async {
      try {
        _stop.check();
        final messages = body['messages'] as List;
        final last = messages.last;
        final input = jsonDecode(last['content'] as String) as RigJson;
        if (_sent ||
            last['role'] != 'user' ||
            input['skill'] != skill ||
            input['request'] != context.question ||
            messages.first['role'] != 'system' ||
            messages.length != 2 + 2 * context.history.length) {
          throw const RigFailure('invalid_model_request');
        }
        _sent = true;
        final history = <Map<String, String>>[];
        for (var i = 0; i < messages.length - 2; i++) {
          final row = messages[i + 1];
          final author = i.isEven ? 'user' : 'assistant';
          final text = context.history[i ~/ 2][i % 2];
          if (row['role'] != author || row['content'] != text) {
            throw const RigFailure('invalid_history');
          }
          history.add({'role': author, 'text': text});
        }
        // Exact tool results are already the answer. Commit that value through
        // the same history transaction without having a model rewrite it.
        final answer = time ? _clockAnswer(input['observation'], prompt) : null;
        if (answer != clockResult) throw const RigFailure('invalid_tool_reply');
        final content = messages.first['content'];
        final system = content is String
            ? content
            : (content as List)
                  .map((part) => part['text'] as String)
                  .join('\n');
        if (!system.startsWith(context.system)) {
          throw const RigFailure('invalid_system');
        }
        final result = await model({
          'toolReply': ?answer,
          ...(Map.of(args)..remove('scene')),
          'system': system,
          'history': history,
          'modelText': input['request'] as String,
          'contextEngine': source['engine'],
          'contextRevision': ?source['revision'],
        });
        _stop.check();
        receipt = result;
        final text = result['text'] as String;
        if (answer != null && text != answer) {
          throw const RigFailure('invalid_tool_reply');
        }
        if (!_streamed) delta(text);
        _chunks.add(_frame({}, 'stop'));
        _chunks.add('data: [DONE]\n\n');
      } catch (e, stack) {
        if (!_chunks.isClosed) _chunks.addError(e, stack);
      } finally {
        if (!_chunks.isClosed) unawaited(_chunks.close());
      }
    }

    try {
      final answer = await runRigSkill(
        id: skill,
        prompt: context.question,
        roleSystem: context.system,
        history: context.history,
        read: (id, path) async {
          if (id != skill || path != 'SKILL.md') return null;
          final doc = await rootBundle.loadString('assets/role-chat/SKILL.md');
          _stop.check();
          return doc;
        },
        tools: tools,
        contextTool: time
            ? (name: 'local_time', args: <String, dynamic>{})
            : null,
        model: (_) => throw const RigFailure('expected_stream'),
        stream: (body) {
          unawaited(provide(body));
          return _chunks.stream;
        },
        cancellation: _stop,
        progress: (event) {
          switch (event['type']) {
            case 'read':
              onStatus(const ChatStep(skill, StepPhase.running));
            case 'discovery':
              onStatus(const ChatStep(skill, StepPhase.done));
            case 'tool':
              final done = event['phase'] == 'end';
              onStatus(
                ChatStep(
                  event['name'] as String,
                  done ? StepPhase.done : StepPhase.running,
                  tool: true,
                  result: done ? clockResult : null,
                ),
              );
            case 'delta':
              onDelta(event['text'] as String);
          }
        },
      );
      final result = receipt;
      if (result == null ||
          answer.trim() != (result['text'] as String).trim()) {
        throw const RigFailure('incomplete_reply');
      }
      return {...result, 'text': answer.trim()};
    } finally {
      cancel();
    }
  }
}

/// Native adapters return data for one authorized role and conversation.
/// A single budget and precedence rule applies before Rig sees any history.
class RoleChatContext {
  const RoleChatContext(this.system, this.question, this.history);
  final String system;
  final String question;
  final List<List<String>> history;

  static Future<RoleChatContext> load(Map source, Map args) async {
    final card = <String, Object?>{
      for (final key in const [
        'role',
        'name',
        'prompt',
        'original',
        'description',
        'greeting',
        'scenario',
        'scenarioEdit',
      ])
        key: source[key],
    };
    if (card['role'] == 'phub.builtin.xiaopi' &&
        [
          card['prompt'],
          card['original'],
        ].every((s) => s == null || s.toString().trim().isEmpty)) {
      final builtin = jsonDecode(
        await rootBundle.loadString(
          'android/app/src/main/assets/companion/card.json',
        ),
      );
      card['builtin'] = builtin['persona'];
    }
    // Exclude attachment bytes, credentials and temporary tool state from the ABI.
    final context = await chatData({
      'op': 'context',
      'card': card,
      'role': args['role'],
      'text': args['text'],
      'scene': args['scene'],
      for (final key in const ['search', 'memories', 'examples'])
        key: source[key],
      'history': [
        for (final line in source['history'] as List)
          {
            'role': line['role'],
            'text': line['text'],
            'temporary': line['temporary'],
          },
      ],
    }) as Map;
    if (context['error'] case final String code) throw RigFailure(code);
    return RoleChatContext(context['system'], context['question'], [
      for (final pair in context['history']) List<String>.from(pair),
    ]);
  }
}

String _clockAnswer(RigJson observation, String prompt) {
  if (observation['name'] != 'local_time') throw const RigFailure('denied');
  final result = jsonDecode(observation['result'] as String) as RigJson;
  return _formatClock(result, prompt);
}

String _formatClock(Map result, String prompt) {
  final local = DateTime.fromMillisecondsSinceEpoch(result['millis'] as int);
  if (prompt.contains('星期')) {
    return '今天是星期${'一二三四五六日'[local.weekday - 1]}。';
  }
  if (prompt.contains('日期') || prompt.contains('几月')) {
    return '今天是${local.year}年${local.month}月${local.day}日。';
  }
  String digits(int n) => n.toString().padLeft(2, '0');
  return '现在是 ${digits(local.hour)}:${digits(local.minute)}。';
}

/// In-process MCP server. The clock needs no network, account or device grant.
/// No endpoint, tool name or parameters are taken from model output.
Future<RigJson> _clockRpc(RigJson request) async {
  final params = request['params'];
  final now = DateTime.now();
  final result = switch (request['method']) {
    'initialize' => {
      'protocolVersion': '2025-06-18',
      'capabilities': {'tools': <String, dynamic>{}},
      'serverInfo': {'name': 'phub-clock', 'version': '1'},
    },
    'notifications/initialized' => <String, dynamic>{},
    'tools/list' => {
      'tools': [
        {
          'name': 'local_time',
          'description': 'Read the current local date and time.',
          'inputSchema': {
            'type': 'object',
            'properties': <String, dynamic>{},
            'additionalProperties': false,
          },
        },
      ],
    },
    'tools/call'
        when params['name'] == 'local_time' &&
            params['arguments'] is Map &&
            (params['arguments'] as Map).isEmpty =>
      {
        'structuredContent': {'millis': now.millisecondsSinceEpoch},
        'content': [
          {'type': 'text', 'text': now.toString()},
        ],
      },
    _ => throw const RigFailure('denied'),
  };
  return {'jsonrpc': '2.0', 'id': request['id'], 'result': result};
}
