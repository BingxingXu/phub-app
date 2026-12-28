import type { HostPort } from './runtime';
export const storageLimit = 64 * 1024;

export function storageMirror(port: HostPort) {
  let storage = new Map(Object.entries(port.initialStorage));
  let revision = 0,
    confirmed = 0,
    closed = false;
  function save(next: Map<string, unknown>) {
    if (closed) return;
    const json = JSON.stringify(Object.fromEntries(next));
    if (new TextEncoder().encode(json).length > storageLimit) throw Error('MiniGame storage quota exceeded');
    storage = new Map(Object.entries(JSON.parse(json)));
    // Each message is the complete mirror. One ordered transport per launch.
    port.post({ type: 'storage', json, revision: ++revision });
  }
  return {
    api: {
      getStorageSync<T = unknown>(key: string): T | '' {
        return storage.has(key) ? JSON.parse(JSON.stringify(storage.get(key))) : '';
      },
      setStorageSync(key: string, value: unknown) {
        save(new Map(storage).set(key, value));
      },
      removeStorageSync(key: string) {
        const next = new Map(storage);
        if (next.delete(key)) save(next);
      },
    },
    confirm(saved: number) {
      if (Number.isSafeInteger(saved) && saved > confirmed && saved <= revision) confirmed = saved;
    },
    close() {
      closed = true;
      if (confirmed !== revision) console.warn('小游戏存档尚未确认');
    },
  };
}
