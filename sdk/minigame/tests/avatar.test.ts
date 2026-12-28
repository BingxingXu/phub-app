import { expect, test } from 'bun:test';
import { avatarClient } from '../src/avatar';
import type { GameMessage } from '../src/runtime';

test('correlates out-of-order replies and cancels outstanding calls on hide', async () => {
  const messages: GameMessage[] = [];
  let active = true;
  const client = avatarClient({
    resourceBase: '/', initialStorage: {}, post: m => messages.push(m), onMessage: () => () => {},
  }, () => active);
  const first = client.api.playMotion('shake');
  const second = client.api.setExpression('surprised');
  expect(messages).toEqual([
    { type: 'avatar', id: 1, method: 'playMotion', name: 'shake' },
    { type: 'avatar', id: 2, method: 'setExpression', name: 'surprised' },
  ]);
  client.receive({ type: 'avatarResult', id: 2, result: { status: 'ok', motions: ['nod'], expressions: [] } });
  active = false;
  client.cancel();
  expect((await second).status).toBe('ok');
  expect((await first).status).toBe('unavailable');
  expect((await client.api.getState()).status).toBe('unavailable');
  expect(messages).toHaveLength(2);
});

test('limits requests and degrades gracefully on old hosts', async () => {
  const port = { resourceBase: '/', initialStorage: {}, post() {}, onMessage: () => () => {} };
  const client = avatarClient(port, () => true);
  expect((await client.api.setExpression('x'.repeat(41))).status).toBe('invalid');
  const pending = Array.from({length:8}, () => client.api.getState());
  expect((await client.api.getState()).status).toBe('busy');
  client.cancel();
  await Promise.all(pending);
  port.post = () => { throw new Error(); };
  expect((await client.api.playMotion('nod')).status).toBe('unavailable');
});
