// Each game has a disposable document. Keep stable IDs when native handles
// are cancelled on hide; intervals never replay a queue of missed ticks.
export function gameClock() {
  if (!window.requestAnimationFrame || !window.setTimeout) return;
  const native: Pick<
    Window,
    | 'setTimeout'
    | 'setInterval'
    | 'clearTimeout'
    | 'clearInterval'
    | 'requestAnimationFrame'
    | 'cancelAnimationFrame'
  > = {
    setTimeout: window.setTimeout,
    setInterval: window.setInterval,
    clearTimeout: window.clearTimeout,
    clearInterval: window.clearInterval,
    requestAnimationFrame: window.requestAnimationFrame,
    cancelAnimationFrame: window.cancelAnimationFrame,
  };
  let next = 0,
    hiddenAt: number | undefined,
    elapsed = 0;
  const tasks = new Map<number, { pause(): void; resume(): void }>();
  function cancel(id?: number) {
    if (id === undefined) return;
    tasks.get(id)?.pause();
    tasks.delete(id);
  }
  function schedule(handler: TimerHandler, delay: number, args: unknown[], repeat: boolean) {
    if (typeof handler !== 'function') throw TypeError('MiniGame timers require a function');
    const run = handler;
    const id = ++next;
    let remaining = delay,
      due = 0,
      handle = 0;
    function resume() {
      due = performance.now() + remaining;
      handle = native.setTimeout.call(
        window,
        () => {
          if (!tasks.has(id) || hiddenAt !== undefined) return;
          if (repeat) {
            remaining = delay;
            resume();
          } else tasks.delete(id);
          run.apply(window, args);
        },
        remaining,
      );
    }
    tasks.set(id, {
      resume,
      pause() {
        native.clearTimeout.call(window, handle);
        remaining = Math.max(0, due - performance.now());
      },
    });
    if (hiddenAt === undefined) resume();
    return id;
  }
  const controlled: typeof native = {
    setTimeout: (fn, delay = 0, ...args) => schedule(fn, Number(delay), args, false),
    setInterval: (fn, delay = 0, ...args) => schedule(fn, Number(delay), args, true),
    clearTimeout: cancel,
    clearInterval: cancel,
    cancelAnimationFrame: cancel,
    requestAnimationFrame(callback) {
      const id = ++next;
      let handle = 0;
      function resume() {
        handle = native.requestAnimationFrame.call(window, (time) => {
          if (hiddenAt === undefined && tasks.delete(id)) callback(time - elapsed);
        });
      }
      tasks.set(id, { resume, pause: () => native.cancelAnimationFrame.call(window, handle) });
      if (hiddenAt === undefined) resume();
      return id;
    },
  };
  Object.assign(window, controlled);
  return {
    hide() {
      hiddenAt = performance.now();
      for (const task of tasks.values()) task.pause();
    },
    show() {
      if (hiddenAt === undefined) return;
      elapsed += performance.now() - hiddenAt;
      hiddenAt = undefined;
      for (const task of tasks.values()) task.resume();
    },
    destroy() {
      for (const id of tasks.keys()) cancel(id);
      Object.assign(window, native);
    },
  };
}
