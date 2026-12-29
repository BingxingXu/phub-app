import { AgentPageClosed } from './agent';
import { mountGame, type GameSession, type GameSpec, type HostPort } from './runtime';
export * from './runtime';

/** Call synchronously before the first business script, once per document. */
export function launchGame(spec: GameSpec, port: HostPort): GameSession {
  const listeners = new AbortController();
  const options = { signal: listeners.signal };
  let hostHidden = false;
  const session = mountGame(spec, {
    resourceBase: port.resourceBase,
    safeTop: port.safeTop,
    lanV1: port.lanV1,
    authV1: port.authV1,
    agentContextPullV1: port.agentContextPullV1,
    recentProgressV1: port.recentProgressV1,
    agentContext: port.agentContext,
    reportAgentError: port.reportAgentError,
    initialStorage: port.initialStorage,
    post: (message) => port.post(message),
    onMessage: (handler) => {
      const unsubscribe = port.onMessage((message) => {
        if (message.type === 'hide' || message.type === 'show') {
          hostHidden = message.type === 'hide';
          handler({ type: hostHidden || document.hidden ? 'hide' : 'show' });
        } else handler(message);
      });
      return () => {
        listeners.abort();
        unsubscribe();
      };
    },
  });
  let failed = false;
  function failure(message: string) {
    if (failed || listeners.signal.aborted) return;
    failed = true;
    port.post({ type: 'error', text: (spec.entrypoint + ' · ' + message).slice(0, 2000) });
  }
  window.addEventListener(
    'error',
    (event: Event) => {
      if (event instanceof ErrorEvent) {
        const file = event.filename?.split(/[?#]/)[0].split('/').pop() || spec.entrypoint;
        failure(file + ':' + event.lineno + ':' + event.colno + ' ' + event.message);
      } else if (event.target instanceof HTMLScriptElement) {
        failure('无法加载脚本 ' + event.target.src.split(/[?#]/)[0].split('/').pop());
      }
    },
    { ...options, capture: true },
  );
  window.addEventListener(
    'unhandledrejection',
    (event) => {
      const reason = event.reason;
      if (reason instanceof AgentPageClosed) return;
      const source = reason instanceof Error && reason.stack?.match(/([^/\s]+\.(?:[cm]?js|html):\d+:\d+)/);
      failure((source ? source[1] + ' ' : '') + String(reason));
    },
    options,
  );
  window.addEventListener(
    'load',
    () => {
      if (!failed) port.post({ type: 'ready', orientation: spec.miniGame.deviceOrientation });
    },
    options,
  );
  window.addEventListener('pagehide', () => session.destroy(), options);
  const resize = () => session.resize(innerWidth, innerHeight, devicePixelRatio);
  window.addEventListener('resize', resize, options);
  // Moving between displays may change DPR without changing the CSS size.
  function watchDPR() {
    const query = matchMedia('(resolution: ' + devicePixelRatio + 'dppx)');
    query.addEventListener(
      'change',
      () => {
        resize();
        watchDPR();
      },
      { ...options, once: true },
    );
  }
  watchDPR();
  document.addEventListener(
    'visibilitychange',
    () => (hostHidden || document.hidden ? session.hide() : session.show()),
    options,
  );
  if (document.hidden) session.hide();
  return session;
}
