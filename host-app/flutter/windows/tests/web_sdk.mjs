import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { createInterface } from 'node:readline';
import { createContext, runInContext, runInNewContext } from 'node:vm';

async function launch(storage, verify) {
  const child = spawn(process.argv[2], [process.argv[3]], {stdio: ['pipe', 'pipe', 'inherit']});
  const exit = once(child, 'exit');
  const input = createInterface({ input: child.stdout })[Symbol.asyncIterator]();
  const send = async body => {
    child.stdin.write(body + '\n');
    const result = await input.next();
    assert.equal(result.done, false);
    return JSON.parse(result.value);
  };
  try {
    const {entry, script} = await send(storage);
    const posted = [];
    const port = Object.assign(new EventTarget(), {postMessage: value => posted.push(value)});
    const window = Object.assign(new EventTarget(), {
      innerWidth: 360, innerHeight: 720, devicePixelRatio: 2, chrome: {webview: port}, setInterval() {},
    });
    const context = { window, devicePixelRatio: window.devicePixelRatio, location: new URL(entry), document: new EventTarget(),
      Event, AbortController, URL, TextEncoder, console, matchMedia: () => new EventTarget(), performance };
    runInNewContext(script, {...context, top: {}});
    runInNewContext(script, {...context, top: window, location: new URL(entry + 'frame')});
    assert.equal(window.tt, undefined);
    const page = createContext({...context, top: window, setTimeout, clearTimeout});
    runInContext(script, page);
    assert.equal(JSON.parse(posted[0]).payload.type, 'attached');
    window.dispatchEvent(new Event('load'));
    assert.equal(JSON.parse(posted[1]).type, 'ready');
    let closed = false, progress;
    async function pump(command) {
      if (command) posted.push(command);
      while (posted.length) {
        const result = await send(posted.shift());
        for (const data of result.out) port.dispatchEvent(new MessageEvent('message', {data}));
        closed = result.closed;
        storage = result.saved;
        progress = result.progress;
      }
    }
    await pump();
    assert.equal(window.phub.agent.supportsContext(), false);
    for (const [value, frame] of [[{percent:0}, 'p0'], [{current:2,total:3}, 'r2/3'], [{clear:true}, 'c']]) {
      const receipt = runInContext(`window.phub.agent.setRecentProgress(${JSON.stringify(value)})`, page);
      await pump();
      await receipt;
      assert.equal(progress, frame);
    }
    await verify(window.tt, pump);
    await pump('close');
    assert(closed);
    return storage;
  } finally {
    child.stdin.end();
    assert.equal((await exit)[0], 0);
  }
}

const value = "'\\n);window.tampered=true;//🚀";
const saved = await launch('{}', async (tt, pump) => {
  assert.equal(tt.getStorageSync('round'), '');
  tt.setStorageSync('round', {score: 7});
  tt.setStorageSync('__proto__', value);
  assert.throws(() => tt.setStorageSync('big', '好'.repeat(23000)), /quota/);
  let shows = 0;
  tt.onShow(() => shows++);
  tt.onHide(() => tt.setStorageSync('duringHide', true));
  await pump('hide');
  await pump('show');
  assert.equal(shows, 1);
  tt.removeStorageSync('duringHide');
});
const cleared = await launch(saved, async tt => {
  assert.equal(tt.getStorageSync('round').score, 7);
  assert.equal(tt.getStorageSync('__proto__'), value);
  assert.equal(tt.getStorageSync('duringHide'), true);
  tt.removeStorageSync('round');
});
assert.equal(JSON.parse(cleared).round, undefined);
await launch('{}', async tt => assert.equal(tt.getStorageSync('__proto__'), ''));
console.log('PASS real MiniGame SDK progress, attach/show/hide/flush, final save, reopen and independent initial data');
