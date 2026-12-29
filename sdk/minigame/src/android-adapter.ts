import { launchGame, type GameSpec, type HostMessage } from './browser-adapter';

// Lexical bindings supplied only in the document-start script. No host credentials.
declare const boot: { lanV1?: boolean; recentProgressV1?: boolean; authV1?: boolean; agentContext?: boolean; agentContextPullV1?: boolean; spec: GameSpec; safeTop: number; sessionId: string; storage: Record<string, unknown> };
declare const phubGamePort: {
  postMessage(data: string): void;
  onmessage: ((message: MessageEvent<string>) => void) | null;
};

if (window === top && location.pathname === '/') {
  // Peer connections can open sockets independently of fetch and connect-src.
  for (const name of ['RTCPeerConnection', 'webkitRTCPeerConnection']) {
    Object.defineProperty(window, name, { value: undefined, configurable: false });
  }
  const port = phubGamePort;
  let sent = 0;
  let received = 0;
  function post(type: string, payload: object) {
    port.postMessage(JSON.stringify({ v: 1, sessionId: boot.sessionId, seq: ++sent, type, payload }));
  }
  launchGame(boot.spec, {
    resourceBase: location.origin + '/',
    initialStorage: boot.storage,
    safeTop: boot.safeTop,
    authV1: boot.authV1 === true,
    lanV1: boot.lanV1 === true,
    agentContextPullV1: boot.agentContextPullV1 === true,
    recentProgressV1: boot.recentProgressV1 === true,
    agentContext: boot.agentContext === true,
    post: ({ type, ...data }) => post(type, data),
    onMessage(handler) {
      port.onmessage = event => {
        const message = JSON.parse(event.data);
        if (message.v !== 1 || message.sessionId !== boot.sessionId || message.type !== 'lifecycle' ||
            !Number.isSafeInteger(message.seq) || message.seq <= received) return;
        received = message.seq;
        const payload: HostMessage = message.payload;
        handler(payload);
      };
      return () => {
        port.onmessage = null;
      };
    },
  });
  post('lifecycle', { type: 'attached' });
}
