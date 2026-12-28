/** Commands are scoped to the current verified player. No network or secret material crosses this API. */
type Bridge = { call(name: string, value: string, done: () => void): void };
declare const NativeModules: { MediaSession?: Bridge; VFGame?: Bridge; bridge?: Bridge };

type Listener = (...args: unknown[]) => void;
type Events = {
  addListener(name: string, callback: Listener): void;
  removeListener(name: string, callback: Listener): void;
};

function transport() {
  const modules = typeof NativeModules === 'undefined' ? {} : NativeModules;
  const bridge = modules.MediaSession ?? modules.VFGame ?? modules.bridge;
  if (!bridge || typeof bridge.call !== 'function') throw new Error('media_session_unavailable');
  return { bridge, version: modules.MediaSession ? 'media-session-v1' : 'journal-v1' };
}

function send(name: string, value = '') {
  if (!/^[a-zA-Z0-9_-]{1,96}$/.test(name) || typeof value !== 'string' || value.length > 4096)
    throw new Error('media_command_invalid');
  transport().bridge.call(name, value, () => {});
}

function subscribe<T extends { storageUI?: unknown }>(
  events: Events, onFrame: (frame: T) => void, onStorage: Listener,
) {
  const { version } = transport();
  let negotiated = false;
  const update: Listener = data => {
    const frame: T = typeof data === 'string' ? JSON.parse(data) : data as T;
    onFrame(frame);
    if (!negotiated && frame.storageUI) {
      negotiated = true;
      send('storageReady');
    }
  };
  const close = () => {
    events.removeListener('storage', onStorage);
    events.removeListener('frame', update);
  };
  events.addListener('storage', onStorage);
  events.addListener('frame', update);
  try {
    send('ready', version);
    return close;
  } catch (error) {
    close();
    throw error;
  }
}

export const mediaSession = { send, subscribe };
