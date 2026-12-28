// Compiled into the guest. This bootstrap lives entirely inside private Wasm
// memory. It has no handles into Flutter, the filesystem or a native service.
(() => {
  'use strict';
  let clock = 0, events = [], pending = false, result, rejected = false;
  globalThis.__phubRestricted = true;
  globalThis.__phubNow = () => clock;
  globalThis.__phubNativeCall = text => {
    if (text.length > 65536) throw Error('message limit');
    const cmd = JSON.parse(text);
    if (cmd.port === 'timer' || cmd.port === 'log') return;
    if (cmd.port !== 'event' || events.length >= 64) throw Error('unsupported port');
    events.push({name: cmd.name, data: cmd.data, seq: cmd.seq});
  };
  // ANDROID_BOOTSTRAP
  const {__phubStart:start, __phubInvoke:invoke, __phubStop:stop,
         __phubRunTimers:tick, __phubHasTimers:timers} = globalThis;
  for (const key of Object.keys(globalThis)) {
    if (key.startsWith('__phub')) delete globalThis[key];
  }
  return module => request => {
    // Read after QuickJS has drained the microtask queue for this step.
    if (request === undefined) {
      if (rejected) throw Error('service failed');
      const response = {events, pending, timers:timers(), result};
      events = [];
      result = undefined;
      return response;
    }
    clock = request.now;
    if (request.op === 'poll') return tick(clock);
    if (pending && request.op !== 'close') throw Error('busy');
    pending = true;
    let value;
    switch (request.op) {
      case 'start': value = start(module); break;
      case 'invoke':
        value = invoke(request.method, request.params, request.requestId,
                       request.sessionId, request.deadlineMs);
        break;
      case 'close': value = stop('session_closed'); break;
      default: throw Error('unsupported request');
    }
    Promise.resolve(value).then(answer => {
      result = answer === undefined ? null : answer;
      pending = false;
    }, () => { rejected = true; });
  };
})()
