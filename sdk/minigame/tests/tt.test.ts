import { afterEach, expect, test } from 'bun:test';
import { mountGame, type GameSession, type HostMessage } from '../src/runtime';
import { installTT, type TTGameAPI } from '../src/tt';
let session: GameSession;
const store = new Map<string, string>();
const oldFetch = globalThis.fetch;
function setup(account = 'A') {
  session?.destroy();
  const target = Object.assign(new EventTarget(), { innerWidth: 360, innerHeight: 640, devicePixelRatio: 2 });
  Object.assign(globalThis, { window: target });
  let receive: (m: HostMessage) => void;
  session = mountGame(
    {
      entrypoint: 'game.js',
      miniGame: {
        mode: 'game',
        protocol: 1,
        engine: 'none',
        renderer: 'canvas2d',
        webOnly: false,
        requires: [],
        deviceOrientation: 'portrait',
      },
    },
    {
      resourceBase: 'https://game.invalid/package/',
      initialStorage: JSON.parse(store.get(account) || '{}'),
      post(message) {
        if (message.type === 'storage') {
          store.set(account, message.json);
          receive({ type: 'storageSaved', revision: message.revision });
        }
      },
      onMessage(fn) {
        receive = fn;
        return () => {};
      },
    },
  );
  return (window as any).tt as TTGameAPI;
}
afterEach(() => {
  session?.destroy();
  store.clear();
  globalThis.fetch = oldFetch;
  Reflect.deleteProperty(globalThis, 'window');
});
test('canIUse reflects installed methods', () => {
  expect(installTT).toBeFunction();
  const tt = setup();
  for (const method of Object.keys(tt)) expect(tt.canIUse(method)).toBe(true);
  expect(tt.canIUse('getFileSystemManager.readFile')).toBe(true);
  for (const method of ['request', 'writeFile', 'getFileSystemManager.writeFile', 'login', 'constructor'])
    expect(tt.canIUse(method)).toBe(false);
});
test('readFile completes once and rejects escaped paths before fetch', async () => {
  const tt = setup();
  const urls: string[] = [];
  globalThis.fetch = (async (url) => {
    urls.push(String(url));
    return new Response('星');
  }) as typeof fetch;
  const read = async (filePath: string, encoding?: 'utf8') => {
    const calls: unknown[] = [];
    await new Promise<void>((resolve) =>
      tt.getFileSystemManager().readFile({
        filePath,
        encoding,
        success: (r) => calls.push(r.data),
        fail: () => calls.push('failed'),
        complete: () => {
          calls.push('done');
          resolve();
        },
      }),
    );
    return calls;
  };
  expect(await read('./level.json', 'utf8')).toEqual(['星', 'done']);
  expect(await read('level.json')).toEqual([new TextEncoder().encode('星').buffer, 'done']);
  for (const path of ['../x', '%2e%2e/x', '/x', 'https://bad.invalid/x', 'x\\y'])
    expect(await read(path)).toEqual(['failed', 'done']);
  expect(urls).toEqual(Array(2).fill('https://game.invalid/package/level.json'));
});
test('off removes callback and visibility notifications are idempotent', () => {
  const tt = setup();
  let hides = 0,
    shows = 0,
    native = 0;
  const hide = () => hides++;
  const show = () => shows++;
  tt.onHide(hide);
  tt.onHide(hide);
  tt.onShow(show);
  tt.offShow(show);
  tt.offShow(show);
  window.addEventListener('phubpause', () => {
    native++;
  });
  for (let i = 0; i < 3; i++) {
    session.hide();
    session.hide();
    session.show();
    session.show();
  }
  tt.offHide();
  session.hide();
  expect([hides, shows, native]).toEqual([3, 0, 4]);
});
test('storage survives restart but not account change', () => {
  const tt = setup();
  tt.setStorageSync('x', { n: 1 });
  tt.setStorageSync('x', { n: 2 });
  const copy = tt.getStorageSync<{ n: number }>('x');
  if (copy) copy.n = 3;
  expect(tt.getStorageSync('x')).toEqual({ n: 2 });
  expect(() => tt.setStorageSync('x', '星'.repeat(22000))).toThrow('quota');
  expect(setup().getStorageSync('x')).toEqual({ n: 2 });
  expect(setup('B').getStorageSync('x')).toBe('');
  setup().removeStorageSync('x');
  expect(setup().getStorageSync('x')).toBe('');
});

test('installTT orders writes before flush and ignores stale handles after destroy', () => {
  setup();
  session.destroy();
  const sent: any[] = [];
  let receive!: (message: HostMessage) => void;
  const api = installTT({
    resourceBase: 'https://game.invalid/',
    initialStorage: {},
    post: (message) => sent.push(message),
    onMessage(handler) {
      receive = handler;
      return () => {};
    },
  });
  api.setStorageSync('x', 1);
  api.onHide(() => api.setStorageSync('x', 2));
  receive({ type: 'hide' });
  receive({ type: 'flush' });
  receive({ type: 'storageSaved', revision: 2 });
  receive({ type: 'destroy' });
  api.setStorageSync('x', 3);
  expect(sent).toEqual([
    { type: 'storage', revision: 1, json: '{"x":1}' },
    { type: 'storage', revision: 2, json: '{"x":2}' },
    { type: 'flushed' },
  ]);
});

test('manual audio pause is not reversed by show, destroy cancels pending playback', async () => {
  const original = globalThis.Audio;
  let plays = 0;
  class Player {
    paused = true;
    play() {
      plays++;
      this.paused = false;
      return Promise.resolve();
    }
    pause() {
      this.paused = true;
    }
    removeAttribute() {}
    load() {}
  }
  Object.assign(globalThis, { Audio: Player });
  try {
    const tt = setup();
    const sound = tt.createInnerAudioContext();
    let errors = 0;
    sound.onError(() => errors++);
    sound.src = '../secret';
    await Promise.resolve();
    expect(errors).toBe(1);
    sound.src = 'assets/file.wav';
    sound.play();
    session.hide();
    sound.pause();
    session.show();
    expect(plays).toBe(1);
    session.hide();
    sound.play();
    sound.destroy();
    session.show();
    expect(plays).toBe(1);
  } finally {
    if (original) globalThis.Audio = original;
    else Reflect.deleteProperty(globalThis, 'Audio');
  }
});
