import { AuthError, createHostAuth, type AuthRequest, type HostAuth } from './auth';
import type { HostPort } from './runtime';

export type GameAuthRequest = AuthRequest | { op: 'exchangeCode'; authCode: string };
export interface GameAuth extends HostAuth {
  /** One POST to the developer's approved endpoint. The runtime never accepts a URL. */
  exchangeCode(input: {authCode: string}): Promise<Record<string, unknown>>;
}

export function gameAuth(port: HostPort, active: () => boolean) {
  type Reply = Record<string, unknown>;
  const pending = new Map<number, (result: Reply) => void>();
  const listeners = new Set<(event: string) => void>();
  let sequence = 0;
  let closed = false;
  function supported() {
    if (closed) throw new AuthError('closed');
    if (!port.authV1) throw new AuthError('unsupported');
  }
  function send(request: GameAuthRequest) {
    return new Promise<Reply>((resolve, reject) => {
      supported();
      if (!active()) throw new AuthError('inactive');
      if (pending.size >= 8) throw new AuthError('busy');
      const id = ++sequence;
      function finish(result: Reply) {
        pending.delete(id);
        if (result?.ok === true) return resolve(result);
        const error = result?.error as Partial<AuthError> | undefined;
        if (typeof error?.code !== 'string') return reject(new AuthError('invalid_response'));
        reject(new AuthError(error.code, error.message));
      }
      pending.set(id, finish);
      try { port.post({type: 'auth', id, request}); }
      catch { finish({error:{code:'unavailable'}}); }
    });
  }
  const api: GameAuth = {
    ...createHostAuth(send, listener => {
      supported();
      listeners.add(listener);
      return () => listeners.delete(listener);
    }),
    async exchangeCode(input) {
      const authCode = input?.authCode;
      if (typeof authCode !== 'string' || !/^[a-zA-Z0-9_-]{1,256}$/.test(authCode)) throw new AuthError('invalid_code');
      const {json} = await send({op: 'exchangeCode', authCode});
      if (typeof json === 'string') {
        try {
          const data = JSON.parse(json);
          if (data && typeof data === 'object' && !Array.isArray(data)) return data;
        } catch { /* Do not include developer data in errors. */ }
      }
      throw new AuthError('invalid_response');
    },
  };
  return {
    api,
    receive(id: number, result: Reply) { pending.get(id)?.(result); },
    change(change: string) {
      for (const listener of [...listeners]) listener(change);
    },
    destroy() {
      closed = true;
      listeners.clear();
      for (const finish of pending.values()) finish({error:{code:'closed'}});
    },
  };
}
