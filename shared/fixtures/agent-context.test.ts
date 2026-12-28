import { expect, test } from 'bun:test';
import {
  AgentContextError, parseAgentConfig, parseAgentContext, parseAgentEvent,
  type AgentContextRequest,
} from '../contracts/agent-context';
import fixture from './agent/context-v1.json';

function rejects(parse: (raw: unknown) => unknown, raw: unknown, code: string) {
  expect(() => parse(raw)).toThrow(AgentContextError);
  try {
    parse(raw);
  } catch (error) {
    expect(error).toHaveProperty('code', code);
  }
}

test('context snapshots validate independently and empty objects reset context', () => {
  const before = parseAgentContext(fixture.fullReplace[0]);
  const after = parseAgentContext(fixture.fullReplace[1]);
  expect(before).toEqual({ hp: 10, level: 3 });
  expect(after).toEqual({ hp: 2 });
  expect(parseAgentContext(fixture.emptyReset)).toEqual({});
  expect(parseAgentContext({ online: false, temperature: -1.25, line: '' }))
    .toEqual({ online: false, temperature: -1.25, line: '' });
});

test('Unicode limits include their exact boundaries and count escaped JSON separately', () => {
  const boundary = fixture.unicodeBoundary;
  const context = parseAgentContext(boundary.context);
  const [key, value] = Object.entries(context)[0];
  expect([...key].length).toBe(32);
  expect([...String(value)].length).toBe(128);
  expect(context).toEqual(boundary.context);
  expect(parseAgentConfig(boundary.config)).toEqual({ ...boundary.config, version: 1 });
  expect(parseAgentEvent(boundary.event)).toEqual(boundary.event);
  expect([...boundary.event.event].length).toBe(256);
  for (const [parse, raw] of [
    [parseAgentConfig, fixture.tooLarge.config],
    [parseAgentContext, fixture.tooLarge.key],
    [parseAgentContext, fixture.tooLarge.value],
    [parseAgentEvent, fixture.tooLarge.event],
  ] as const) rejects(parse, raw, 'too_large');

  const { accepted, rejected } = fixture.jsonBoundary;
  expect([...JSON.stringify(accepted)].length).toBe(1024);
  expect([...JSON.stringify(rejected)].length).toBe(1025);
  expect(parseAgentContext(accepted)).toEqual(accepted);
  rejects(parseAgentContext, rejected, 'too_large');
  expect(parseAgentContext({ line: '\\n"🙂' })).toEqual({ line: '\\n"🙂' });
  rejects(parseAgentContext, Object.fromEntries(
    Array.from({ length: 5 }, (_, i) => ['key' + i, '\n'.repeat(128)]),
  ), 'too_large');
});

test('context limits and nonfinite numbers are checked before encoding', () => {
  expect(Object.keys(parseAgentContext(fixture.contextKeyCount.accepted))).toHaveLength(20);
  rejects(parseAgentContext, fixture.contextKeyCount.rejected, 'too_large');
  for (const raw of fixture.invalidNumber) rejects(parseAgentContext, JSON.parse(raw), 'invalid_argument');
  for (const hp of [NaN, Infinity, -Infinity]) {
    rejects(parseAgentContext, { hp }, 'invalid_argument');
    rejects(parseAgentEvent, { event: '伤害', context: { hp } }, 'invalid_argument');
  }
});

test('only known configuration fields and flat own context fields are accepted', () => {
  expect(parseAgentConfig({ version: 1 })).toEqual({ version: 1 });
  expect(parseAgentConfig({ version: 1, description: '' })).toEqual({ version: 1, description: '' });
  for (const raw of [fixture.unknownConfig, {}, [], null, { version: 2 },
    { version: 1, rules: false }, { version: 1, description: undefined }]) {
    rejects(parseAgentConfig, raw, 'invalid_argument');
  }
  for (const key of fixture.reservedKey) {
    rejects(parseAgentContext, JSON.parse(JSON.stringify({ [key]: 1 })), 'invalid_argument');
  }
  const inherited = Object.create({ hp: 5 });
  const accessor = Object.defineProperty({}, 'hp', { enumerable: true, get() { throw Error('unexpected getter'); } });
  for (const raw of [[], null, '', inherited, accessor, { [Symbol('hp')]: 1 },
    { '': 1 }, { player: { hp: 2 } }, { items: [1] }, { hp: null },
    { hp: undefined }, { hp: 2n }]) rejects(parseAgentContext, raw, 'invalid_argument');
  expect(parseAgentContext(Object.assign(Object.create(null), { hp: 2 }))).toEqual({ hp: 2 });
});

test('event payloads validate all fields and return independent copies', () => {
  const raw = { event: '通过关卡', silent: true, context: { level: 2 } };
  const result = parseAgentEvent(raw);
  const request: AgentContextRequest = { v: 1, id: 1, op: 'emit', data: result };
  expect(request.data).toEqual(raw);
  raw.context.level = 4;
  expect(result.context).toEqual({ level: 2 });
  for (const invalid of [{}, null, [], { event: '' }, { event: 1 },
    { event: '成功', accountId: 'other' }, { event: '成功', silent: 'yes' },
    { event: '成功', context: { hp: null } }, { event: '成功', context: undefined }]) {
    rejects(parseAgentEvent, invalid, 'invalid_argument');
  }
});

test('ordinary and silent events reject Unicode White_Space without trimming meaningful input', () => {
  for (const silent of [false, true]) {
    for (const event of [' \t\n', '\u0085', '\u00a0\u2007\u202f', '\u2028\u2029\u3000']) {
      rejects(parseAgentEvent, { event, silent, context: { hp: 9 } }, 'invalid_argument');
    }
    for (const event of [' 通关 \u0085', '\ufeff']) {
      expect(parseAgentEvent({ event, silent }).event).toBe(event);
    }
  }
});
