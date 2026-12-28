import { createContextAgent, recentProgressFrame, type AgentContextResponse } from './agent-context';
import type { HostPort } from './runtime';

/** Only this SDK's lifecycle cancellations are safe for the global error handler to skip. */
export class AgentPageClosed extends Error {
  readonly code = 'closed';
}

export function agentClient(port: HostPort, active: () => boolean) {
  let destroyed = false;
  let pull: ((id: number) => void) | undefined;
  const pending = new Map<number, (reply?: AgentContextResponse) => void>();
  const failure = (code: string, message: string) =>
    code === 'closed' ? new AgentPageClosed(message) : Object.assign(new Error(message), { code });
  const api = createContextAgent(
    () => port.agentContext === true,
    packet => new Promise((resolve, reject) => {
      if (destroyed || (!active() && packet.op !== 'registerPull')) return reject(failure('closed', '页面不可用'));
      const timer = setTimeout(() => finish(undefined, 'timeout'), 5000);
      function finish(reply?: AgentContextResponse, code = 'closed') {
        if (!pending.delete(packet.id)) return;
        clearTimeout(timer);
        if (reply) resolve(reply);
        else reject(failure(code, '未收到上下文回执'));
      }
      pending.set(packet.id, finish);
      try {
        if (packet.op === 'setRecentProgress' && port.recentProgressV1 && !port.agentContext) {
          port.post({ type: 'recentProgress', id: packet.id, frame: recentProgressFrame(packet.data) });
        } else port.post({ type: 'agentContext', ...packet });
      }
      catch { finish(undefined, 'unavailable'); }
    }),
    failure,
    port.reportAgentError,
    receive => {
      if (destroyed || !port.agentContextPullV1) return;
      pull = receive;
      return () => { pull = undefined; };
    },
    port.recentProgressV1 === true,
  );
  function cancel() {
    for (const finish of pending.values()) finish();
  }
  return {
    api,
    pull(id: number) { if (active()) pull?.(id); },
    receive(reply: AgentContextResponse) { pending.get(reply.id)?.(reply); },
    cancel,
    destroy() {
      destroyed = true;
      pull = undefined;
      cancel();
    },
  };
}
