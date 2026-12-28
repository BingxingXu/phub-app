import type { HostPort, HostMessage } from './runtime';

export type AvatarMotion = string; // Use getState().motions for the loaded model.
export type AvatarResult = {
  status: 'ok' | 'loading' | 'busy' | 'unsupported' | 'unavailable' | 'invalid';
  motions: AvatarMotion[];
  expressions: string[];
};

export function avatarClient(port: HostPort, active: () => boolean) {
  let seq = 0;
  const pending = new Map<number, (value: AvatarResult) => void>();
  const unavailable = (): AvatarResult => ({ status: 'unavailable', motions: [], expressions: [] });

  function request(method: 'getState' | 'playMotion' | 'setExpression', name = ''): Promise<AvatarResult> {
    if (!active()) return Promise.resolve(unavailable());
    if (pending.size >= 8) return Promise.resolve({ ...unavailable(), status: 'busy' });
    if (typeof name !== 'string' || name.length > 40) return Promise.resolve({ ...unavailable(), status: 'invalid' });
    const id = ++seq;
    return new Promise((resolve) => {
      const timer = setTimeout(() => finish(unavailable()), 2000);
      function finish(value: AvatarResult) {
        clearTimeout(timer);
        pending.delete(id);
        resolve(value);
      }
      pending.set(id, finish);
      try { port.post({ type: 'avatar', id, method, name }); }
      catch { finish(unavailable()); }
    });
  }
  return {
    api: {
      getState: () => request('getState'),
      playMotion: (name: AvatarMotion) => request('playMotion', name),
      setExpression: (name: string) => request('setExpression', name),
    },
    receive(message: Extract<HostMessage, { type: 'avatarResult' }>) {
      pending.get(message.id)?.(message.result);
    },
    cancel() {
      for (const finish of pending.values()) finish(unavailable());
    },
  };
}
