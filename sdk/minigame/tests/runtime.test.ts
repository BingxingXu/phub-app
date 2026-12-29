import { afterEach, expect, test } from 'bun:test';
import { mountGame, type GameSpec, type GameSession } from '../src/runtime';

const spec: GameSpec = {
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
};
let session: GameSession;
function setup(safeTop?: number) {
  let unsubscribed = 0;
  const nodes = new Set<any>();
  const target = Object.assign(new EventTarget(), {
    innerWidth: 360,
    innerHeight: 640,
    devicePixelRatio: 2,
    document: {
      body: {
        appendChild(node: any) {
          nodes.add(node);
        },
      },
      createElement() {
        return {
          style: {},
          remove() {
            nodes.delete(this);
          },
        };
      },
    },
  });
  Object.assign(globalThis, { window: target, document: target.document });
  session = mountGame(spec, {
    resourceBase: 'https://game.invalid/assets/',
    safeTop,
    initialStorage: {},
    post() {},
    onMessage: () => () => {
      unsubscribed++;
    },
  });
  const touch = () =>
    target.dispatchEvent(
      Object.assign(new Event('pointerdown'), { pointerId: 1, clientX: 85, clientY: 120, button: 0 }),
    );
  return { nodes, tt: (target as any).tt, touch, unsubscribed: () => unsubscribed };
}
afterEach(() => {
  session?.destroy();
  Reflect.deleteProperty(globalThis, 'window');
  Reflect.deleteProperty(globalThis, 'document');
});

test('native Phaser builds never start the browser runtime', () => {
  for (const renderer of ['canvas2d', 'webgl'] as const) {
    const miniGame = { ...spec.miniGame, engine: 'phaser' as const, renderer, requires: ['phaser-native-v1'] };
    expect(() => mountGame({ ...spec, miniGame }, {
      resourceBase: 'https://game.invalid/', initialStorage: {}, post() {}, onMessage: () => () => {},
    })).toThrow('Native Phaser requires a verified host');
  }
});

test('host overlay reserves controls without shrinking the canvas', () => {
  const { tt } = setup(48);
  const events: unknown[] = [];
  tt.onWindowResize(size => events.push(size));
  expect(tt.createCanvas().height).toBe(640);
  expect(tt.getSystemInfoSync().safeArea).toEqual({ left: 0, top: 48, width: 360, height: 592, right: 360, bottom: 640 });
  session.resize(640, 360, 1);
  expect(tt.getSystemInfoSync().safeArea).toMatchObject({ top: 48, width: 640, height: 312 });
  session.resize(640, 360, 1);
  tt.offWindowResize();
  session.resize(360, 640, 1);
  expect(events).toEqual([{windowWidth:640,windowHeight:360}]);
});

test('first canvas visible, second detached', () => {
  const { nodes, tt } = setup();
  const first = tt.createCanvas();
  const second = tt.createCanvas();
  expect([...nodes]).toEqual([first]);
  expect(nodes.has(second)).toBe(false);
  expect(first.width).toBe(360);
  first.width *= 2;
  session.resize(640, 360, 1);
  expect(first.width).toBe(720);
  expect(first.style.width).toBe('640px');
  expect(tt.getSystemInfoSync()).toMatchObject({ windowWidth: 640, windowHeight: 360, pixelRatio: 1 });
});
test('one touch at DPR 2', () => {
  const { tt, touch } = setup();
  const points: unknown[] = [];
  const listener = (event: any) => points.push(event.changedTouches[0]);
  tt.onTouchStart(listener);
  tt.onTouchStart(listener);
  touch();
  tt.offTouchStart(listener);
  touch();
  expect(points).toHaveLength(1);
  expect(points[0]).toMatchObject({ identifier: 1, clientX: 85, clientY: 120 });
});
test('destroy clears listeners', () => {
  const { tt, touch, unsubscribed, nodes } = setup();
  tt.createCanvas();
  let count = 0;
  tt.onTouchStart(() => count++);
  session.destroy();
  session.destroy();
  touch();
  expect(count).toBe(0);
  expect(nodes.size).toBe(0);
  expect(unsubscribed()).toBe(1);
});

test('logical backing and target stay aligned after rotation and DPR changes', () => {
  const { tt, touch } = setup();
  const canvas = tt.createCanvas();
  let hits = 0;
  tt.onTouchStart(({ changedTouches: [point] }: any) => {
    // A target at the left quarter and upper third of a 640x360 board.
    if (
      Math.abs(point.clientX - (canvas.width * 85) / 640) < 2 &&
      Math.abs(point.clientY - canvas.height / 3) < 2
    )
      hits++;
  });
  session.resize(640, 360, 2);
  touch();
  expect(hits).toBe(1);
  session.resize(360, 640, 1);
  expect([canvas.width, canvas.height]).toEqual([360, 640]);
  canvas.width = 720;
  canvas.height = 1280;
  session.resize(640, 360, 2);
  expect([canvas.width, canvas.height]).toEqual([720, 1280]);
});
