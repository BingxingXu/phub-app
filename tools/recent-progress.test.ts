import { expect, test } from 'bun:test';
import { getHostCapabilitySDK } from '../sdk/miniapp/src/host';

test('Lynx sends progress without publishing an agent event or a private snapshot', async () => {
  const before = Reflect.get(globalThis, 'NativeModules');
  const agent = getHostCapabilitySDK().agent;
  const packets: unknown[] = [];
  try {
    Reflect.set(globalThis, 'NativeModules', {});
    await expect(agent.setRecentProgress({ percent: 0 })).rejects.toMatchObject({code: 'unsupported'});
    Reflect.set(globalThis, 'NativeModules', { MiniAppHost: {
      agentContext(raw: string, reply: (raw: string) => void) {
        const packet = JSON.parse(raw);
        packets.push(packet);
        reply(JSON.stringify({ id: packet.id, ok: true }));
      },
    } });
    await agent.setRecentProgress({ current: 4, total: 12 });
    await agent.setRecentProgress({ clear: true });
    const frames: string[] = [];
    Reflect.set(globalThis, 'NativeModules', { MiniAppHost: {
      recentProgress(value: string, reply: (raw: string) => void) {
        frames.push(value);
        reply('{"ok":true}');
      },
    } });
    expect(agent.supportsContext()).toBe(false);
    await agent.setRecentProgress({ current: 0, total: 10 });
    await agent.setRecentProgress({ percent: 47 });
    await agent.setRecentProgress({ clear: true });
    expect(frames).toEqual(['r0/10', 'p47', 'c']);
    await expect(agent.setRecentProgress({ current: 1, total: 0 })).rejects.toMatchObject({code: 'invalid_argument'});
    expect(packets).toMatchObject([
      { op: 'setRecentProgress', data: { current: 4, total: 12 } },
      { op: 'setRecentProgress', data: { clear: true } },
    ]);
  } finally {
    if (before === undefined) Reflect.deleteProperty(globalThis, 'NativeModules');
    else Reflect.set(globalThis, 'NativeModules', before);
  }
});
