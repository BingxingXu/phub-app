// Only signed resources are available. WKWebView's file origin does not
// need network privileges, a loopback server or cross-origin isolation.
(() => {
  'use strict';
  const send = body => window.webkit.messageHandlers.orbit.postMessage(body);
  const replies = [];
  const fail = () => { void send({op: 'failed'}).catch(() => {}); };
  window.PHOrbit = {
    hidden: false,
    closed: false,
    publish: raw => { void send({op: 'publish', raw}).catch(fail); },
    rendered: () => { void send({op: 'rendered'}).catch(fail); },
    agent: raw => {
      send({op: 'agent', raw}).then(reply => {
        if (replies.length < 32 && typeof reply === 'string') replies.push(reply);
      }).catch(fail);
    },
    take: () => replies.shift() || '',
    receipt: raw => { void send({op: 'receipt', raw}).catch(fail); }
  };
  const chunk = async (asset, offset) => {
    const text = atob(await send({op: 'asset', asset, offset}));
    const bytes = new Uint8Array(text.length);
    for (let i = 0; i < text.length; i++) bytes[i] = text.charCodeAt(i);
    return bytes;
  };
  window.fetch = async url => {
    if (url !== 'godot.wasm') throw new Error('offline');
    let offset = 0;
    const body = new ReadableStream({
      async pull(controller) {
        const bytes = await chunk('engine', offset);
        if (!bytes.length) return controller.close();
        offset += bytes.length;
        controller.enqueue(bytes);
      }
    });
    return new Response(body, {headers: {'Content-Type': 'application/wasm'}});
  };
  async function run() {
    const engine = new Engine({
      canvas: document.querySelector('canvas'),
      executable: 'godot',
      persistentPaths: [],
      canvasResizePolicy: 2,
      onExit: () => { if (!window.PHOrbit.closed) fail(); },
      args: ['--main-pack', '/game.pck', '--script', '/Orbit.gd', '--rendering-method', 'gl_compatibility']
    });
    await engine.init('godot');
    await engine.preloadFile(await chunk('pack', 0), '/game.pck');
    await engine.preloadFile(await chunk('script', 0), '/Orbit.gd');
    await engine.start();
  }
  run().catch(fail);
})();
