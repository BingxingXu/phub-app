import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/lexicon.dart';

void main() {
  final library = ChatLexicon(File(lexiconAsset).readAsStringSync());
  ParsedLexicon parse(String text) => parseLexicon(utf8.encode(text));
  test('Android CSV headers, quoting, key limits and bad row numbers', () {
    expect(
      parse('\ufeff关键词,回复\r\n开心|高兴,"嗨,""朋友"""\r\n开心,"嗨,""朋友"""').keywords,
      {
        '开心': ['嗨,"朋友"'],
        '高兴': ['嗨,"朋友"'],
      },
    );
    expect(parse('场景\t候选回复\t场景检索词\n关卡\t好耶\t通关、过关').keywords.length, 2);
    for (final invalid in [
      'a,b',
      '加油,<bad>',
      '加油,"不完整',
      '加油,一,二,三',
      '加油,${'好' * 81}',
    ]) {
      expect(parse('keywords,reply\n\n$invalid').badRow, 3);
    }
    expect(() => parse('a' * 2097153), throwsFormatException);
  });

  test('Only affirmative player events supply tone examples', () {
    List<String> match(String event) => library.examples(event, '活泼', [], {});
    for (final event in [
      '对面赢了',
      '我差点就拿冠军了',
      '请别说话。',
      '还没过关',
      '如果赢了呢',
      '{"事件":"获胜","操作方":"对手","事实":"我赢了"}',
    ]) {
      expect(match(event), isEmpty, reason: event);
    }
    for (final event in [
      '别指挥我，我想自己试试',
      '没拿到人头，但救下了两个队友',
      '比賽前很緊張',
      '{"事件":"翻盘","操作方":"玩家"}',
    ]) {
      expect(match(event), hasLength(2), reason: event);
    }
  });

  test('Game prompts match only a player headline regardless of the title', () {
    List<String> match(String event) => library.examples(event, '', [], {
      '新里程碑': ['当前'],
      '前情和事实': ['不应命中'],
    });
    for (final event in [
      '规则\n{"操作方":"玩家","本次事件":"新里程碑","事实":"前情和事实"}',
      '{"操作方":"玩家","headline":"新里程碑","事实":"前情和事实"}',
      '新里程碑。前情和事实。用一句短中文陪伴，不报数据，不指挥',
    ]) {
      expect(match(event), ['当前'], reason: event);
    }
    for (final event in [
      '{"操作方":"对手","headline":"新里程碑"}',
      '{"操作方":"玩家","事件":["新里程碑"],"本次事件":"前情和事实"}',
      '{"操作方":"玩家","本次事件":{"文本":"新里程碑"}}',
      '新里程碑\n{bad}',
    ]) {
      expect(match(event), isEmpty, reason: event);
    }
  });

  test('The longest literal key wins and recent replies are skipped', () {
    final examples = library.examples(
      'Hello.*',
      '冷静',
      ['刚说过'],
      {
        'hello': ['短关键词'],
        'hello.*': ['刚说过', '新例句'],
      },
    );
    expect(examples, ['新例句']);
    expect(library.enhance('前情', examples), contains('["新例句"]'));
    expect(library.enhance('🌊' * 2000, examples), '🌊' * 2000);
  });
}
