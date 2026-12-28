import { afterEach, expect, test } from 'bun:test';
import { mountGame, type GameMessage, type HostMessage, type MiniGameGlobals } from '../src/runtime';

function setup(agentContext = true, recentProgressV1 = false) {
  const messages: GameMessage[] = [];
  let receive!: (m: HostMessage) => void;
  const target = Object.assign(new EventTarget(), { innerWidth: 360, innerHeight: 640, devicePixelRatio: 1 });
  Object.assign(globalThis, { window: target, document: {} });
  const session = mountGame({ entrypoint: 'game.js', miniGame: {
    mode: 'game', protocol: 1, engine: 'none', renderer: 'canvas2d',
    webOnly: false, requires: [], deviceOrientation: 'portrait',
  } }, {
    resourceBase: '/', initialStorage: {}, recentProgressV1, agentContext, agentContextPullV1: agentContext, post(m) { messages.push(m); },
    onMessage(fn) { receive = fn; return () => {}; },
  });
  const { tt, phub } = target as unknown as MiniGameGlobals;
  return { agent: phub.agent, tt, phub, messages, session, receive };
}
afterEach(() => {
  Reflect.deleteProperty(globalThis, 'window');
  Reflect.deleteProperty(globalThis, 'document');
});

test('progress-only Web pages get numeric reports without context access', async () => {
  const { agent, messages, receive, session } = setup(false, true);
  expect(agent.supportsContext()).toBe(false);
  await expect(agent.updateContext({ secret: 1 })).rejects.toMatchObject({ code: 'unsupported' });
  const result = agent.setRecentProgress({ current: 0, total: 9 });
  expect(messages.at(-1)).toEqual({ type: 'recentProgress', id: 1, frame: 'r0/9' });
  receive({ type: 'agentResult', id: 1, ok: true });
  await result;
  const pending = agent.setRecentProgress({ clear: true });
  receive({ type: 'hide' });
  await expect(pending).rejects.toMatchObject({ code: 'closed' });
  session.destroy();
});

test('recent progress is explicit and accepts only one public numeric format', async () => {
  const { agent, messages, receive, session } = setup();
  for (const data of [{ current: 0, total: 8 }, { percent: 100 }, { clear: true as const }]) {
    const saved = agent.setRecentProgress(data);
    const id = messages.length;
    expect(messages.at(-1)).toMatchObject({ type: 'agentContext', op: 'setRecentProgress', id, data });
    receive({ type: 'agentResult', id, ok: true });
    await saved;
  }
  for (const bad of [{}, {percent: -1}, {percent: 4.5}, {percent: 101}, {percent: 1, label:'private'},
                     {current: 3, total: 2}, {current: 0, total: 0}, {clear: false}]) {
    await expect(agent.setRecentProgress(bad as never)).rejects.toMatchObject({ code: 'invalid_argument' });
  }
  expect(messages).toHaveLength(3);
  session.destroy();
});

test('phub.agent correlates unordered replies, ignores duplicates and keeps legacy game UI updates', async () => {
  const { agent, phub, tt, messages, session, receive } = setup();
  expect(agent.supportsContext()).toBe(true);
  expect(tt.canIUse('agent')).toBe(false);
  expect(window).not.toHaveProperty('agent');
  const first = agent.updateContext({ score: 5 });
  const second = agent.emit('得分', { context: { score: 6 } });
  phub.game.emit('score', { round: 1, score: 6 });
  expect(messages).toMatchObject([
    { type: 'agentContext', v: 1, id: 1, op: 'updateContext', data: { score: 5 } },
    { type: 'agentContext', v: 1, id: 2, op: 'emit', data: { event: '得分', context: { score: 6 } } },
    { type: 'event', name: 'score' },
  ]);
  receive({ type: 'agentResult', id: 2, ok: true, status: 'busy' });
  receive({ type: 'agentResult', id: 2, ok: true, status: 'accepted' });
  receive({ type: 'agentResult', id: 1, ok: true });
  expect(await first).toBeUndefined();
  expect(await second).toEqual({ status: 'busy' });
  const third = agent.emit('完成');
  session.destroy();
  receive({ type: 'agentResult', id: 3, ok: true, status: 'accepted' });
  await expect(third).rejects.toMatchObject({ code: 'closed' });
  expect(window).not.toHaveProperty('phub');
});

test('unsupported hosts and unencodable inputs never send, hide settles pending requests', async () => {
  const old = setup(false);
  expect(old.agent.supportsContext()).toBe(false);
  await expect(old.agent.emit('完成')).rejects.toMatchObject({ code: 'unsupported' });
  expect(old.messages).toHaveLength(0);
  old.session.destroy();
  const { agent, messages, session } = setup();
  await expect(agent.updateContext({ n: NaN })).rejects.toMatchObject({ code: 'invalid_argument' });
  await expect(agent.emit('完成', { event: '覆盖' } as any)).rejects.toMatchObject({ code: 'invalid_argument' });
  await expect(agent.emit('完成', null as any)).rejects.toMatchObject({ code: 'invalid_argument' });
  await expect(agent.emit('😀'.repeat(257))).rejects.toMatchObject({ code: 'too_large' });
  expect(messages).toHaveLength(0);
  const pending = agent.init({ version: 1 });
  session.hide();
  await expect(pending).rejects.toMatchObject({ code: 'closed' });
  session.destroy();
});

test('pull uses only the last registration and rejects stale unsubscribe and hidden requests', () => {
  const { agent, session, messages, receive } = setup();
  const first = agent.onGetContext(() => ({ hp: 1 }));
  const last = agent.onGetContext(() => ({ hp: 2 }));
  first();
  receive({ type: 'agentContextPullV1', requestId: 7 });
  expect(messages.at(-1)).toMatchObject({ op: 'pullResult', data: { requestId: 7, context: { hp: 2 } } });
  last();
  last();
  expect(messages.at(-1)).toMatchObject({ op: 'registerPull', data: { enabled: false } });
  expect(messages).toHaveLength(4);
  receive({ type: 'agentContextPullV1', requestId: 8 });
  expect(messages).toHaveLength(4);
  agent.onGetContext(() => { throw Error('gone'); });
  receive({ type: 'agentContextPullV1', requestId: 9 });
  expect(messages.at(-1)).toMatchObject({ op: 'pullResult', data: { requestId: 9, context: null } });
  session.hide();
  receive({ type: 'agentContextPullV1', requestId: 10 });
  expect(messages).toHaveLength(6);
  session.destroy();
  const old = setup(false);
  old.agent.onGetContext(() => ({}))();
  expect(old.messages).toHaveLength(0);
  old.session.destroy();
});

test('hidden providers can unregister but destroyed pages cannot post or schedule timers', () => {
  const { agent, session, messages } = setup();
  const hiddenStop = agent.onGetContext(() => ({}));
  session.hide();
  hiddenStop();
  expect(messages.at(-1)).toMatchObject({ op: 'registerPull', data: { enabled: false } });
  session.show();
  const stop = agent.onGetContext(() => ({}));
  session.destroy();
  const original = globalThis.setTimeout;
  let timers = 0;
  try {
    globalThis.setTimeout = ((...args: Parameters<typeof setTimeout>) => {
      timers++;
      return original(...args);
    }) as typeof setTimeout;
    stop();
    agent.onGetContext(() => ({}))();
    expect(timers).toBe(0);
    expect(messages).toHaveLength(3);
  } finally {
    globalThis.setTimeout = original;
  }
});
