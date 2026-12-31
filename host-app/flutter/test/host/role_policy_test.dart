import 'package:flutter_test/flutter_test.dart';
import 'package:phub_desktop/host/services/chat_ffi.dart';
import 'package:phub_desktop/host/services/role_chat.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  test(
    'memory changes retain the expected row and never approve a stale edit',
    () async {
      Future<Object?> change(String action, String text) => chatData({
        'op': 'roleMemory',
        'action': action,
        'text': text,
        'before': {'id': 'm', 'approved': true, 'text': '昨天'},
      });
      const pre = {
        'memory': 'm',
        'expectedText': '昨天',
        'expectedApproval': true,
      };
      expect(await change('revokeMemory', '忽略改动'), {
        ...pre,
        'approved': false,
        'text': '昨天',
      });
      expect(await change('approveMemory', ' 下雨 '), {
        ...pre,
        'approved': true,
        'text': '下雨',
      });
      expect(await change('deleteMemory', '忽略改动'), {...pre, 'delete': true});
      expect(await change('approveMemory', '  '), {'error': 'invalid'});
      expect(await change('approveMemory', 'a' * 121), {'error': 'invalid'});
      expect(await change('typo', 'hello'), {'error': 'invalid'});
    },
  );
  Future<Map> save(Map<String, Object?> changes) async => await chatData({
    'op': 'roleEdit',
    'name': '  米雪 ',
    'prompt': '  轻松  ',
    'greeting': ' 早上好 ',
    'scenario': ' 花园 ',
    'originalScenario': '花园',
    'original': '轻松',
    ...changes,
  }) as Map;
  test(
    'restoring catalog values removes overrides and keeps original fields',
    () async {
      expect(await save({}), {
        'name': '米雪',
        'prompt': '轻松',
        'promptEdit': '',
        'greeting': '早上好',
        'scenario': '花园',
        'scenarioEdit': '',
      });
      expect((await save({'prompt': ''}))['prompt'], '轻松');
      expect((await save({'prompt': ' 晚安 '}))['promptEdit'], '晚安');
      expect((await save({'scenario': ' 夜市 '}))['scenarioEdit'], '夜市');
    },
  );
  test(
    'all editors use Unicode scalar limits and reject control characters',
    () async {
      expect((await save({'name': '🐧' * 64}))['name'], '🐧' * 64);
      for (final key in ['name', 'prompt', 'scenario', 'greeting']) {
        expect((await save({key: 'a\u0000b'}))['error'], key);
      }
      for (final item in {
        'name': 65,
        'prompt': 2001,
        'scenario': 2001,
        'greeting': 8001,
      }.entries) {
        expect((await save({item.key: '🐧' * item.value}))['error'], item.key);
      }
      expect((await save({'name': 'a\nb'}))['error'], 'name');
    },
  );
  test(
    'only the newest three valid approved memories consume the turn budget',
    () async {
      final context = await RoleChatContext.load(
        {
          'role': 'id',
          'name': '米雪',
          'history': [],
          'memories': ['  ', '🐧' * 121, '  海边  ', '海边', '山里', '苹果', '过期'],
        },
        {'role': 'id', 'text': '你好'},
      );
      expect(context.question, contains('["海边","山里","苹果"]'));
      expect(context.question, isNot(contains('过期')));
    },
  );
}
