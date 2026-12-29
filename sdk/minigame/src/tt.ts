import { gameAuth, type GameAuth } from './game-auth';
import { agentClient } from './agent';
import { avatarClient } from './avatar';
import { audioPool } from './audio';
import { canvasFactory } from './canvas';
import { gameClock } from './clock';
import { gameEvents } from './game-events';
import { bindInput } from './input';
import { localRoom, type LocalRoom } from './lan';
import { resources } from './resources';
import type { GameSession, GameSpec, HostPort } from './runtime';
import { storageMirror } from './storage';

function callbacks() {
  const listeners = new Set<() => void>();
  return {
    on(fn: () => void) {
      listeners.add(fn);
    },
    off(fn?: () => void) {
      if (fn) listeners.delete(fn);
      else listeners.clear();
    },
    fire() {
      for (const listener of [...listeners]) listener();
    },
  };
}

export type TTGameAPI = ReturnType<typeof startTT>['tt'];
export type MiniGameGlobals = {
  tt: TTGameAPI;
  phub: { lan: LocalRoom; auth: GameAuth; agent: ReturnType<typeof agentClient>['api']; avatar: ReturnType<typeof avatarClient>['api']; game: ReturnType<typeof gameEvents>['api'] & { ready?: () => void } };
  GameGlobal: Window & MiniGameGlobals;
};

export function installTT(port: HostPort): TTGameAPI {
  return startTT(port).tt;
}

export function startTT(port: HostPort, spec?: GameSpec['miniGame']) {
  const view = { width: window.innerWidth, height: window.innerHeight, dpr: window.devicePixelRatio || 1 };
  const canvases = canvasFactory(view);
  const clock = gameClock();
  const storage = storageMirror(port);
  const events = gameEvents(spec?.engine ?? 'none', (message) => port.post(message));
  const audio = audioPool(port.resourceBase);
  const files = new AbortController();
  const hide = callbacks(),
    show = callbacks();
  let destroyed = false,
    hidden = false;
  const auth = gameAuth(port, () => !hidden && !destroyed);
  const lan = localRoom(port, () => !hidden && !destroyed);
  const agent = agentClient(port, () => !hidden && !destroyed);
  const avatar = avatarClient(port, () => !hidden && !destroyed);
  const input = bindInput(() => !hidden);
  let unsubscribe: (() => void) | undefined;
  type WindowListener = (size: {windowWidth:number;windowHeight:number}) => void;
  const resizeListeners = new Set<WindowListener>();
  const tt = {
    onWindowResize(fn: WindowListener) { resizeListeners.add(fn); },
    offWindowResize(fn?: WindowListener) { if (fn) resizeListeners.delete(fn); else resizeListeners.clear(); },
    ...input.api,
    ...resources(port.resourceBase, files.signal),
    ...storage.api,
    onHide: hide.on,
    offHide: hide.off,
    onShow: show.on,
    offShow: show.off,
    createCanvas: canvases.createCanvas,
    createInnerAudioContext: audio.createInnerAudioContext,
    getSystemInfoSync() {
      const top = Math.min(view.height, port.safeTop ?? 0);
      return {
        safeArea: { top, left: 0, right: view.width, bottom: view.height, width: view.width, height: view.height - top },
        windowWidth: view.width,
        windowHeight: view.height,
        screenWidth: view.width,
        screenHeight: view.height,
        pixelRatio: view.dpr,
      };
    },
    canIUse(name: string): boolean {
      return supported.has(name);
    },
  };
  const supported = new Set([
    ...Object.keys(tt),
    ...Object.keys(tt.getFileSystemManager()).map((key) => 'getFileSystemManager.' + key),
  ]);
  const globals = { GameGlobal: window, tt, phub: { lan: lan.api, auth: auth.api, agent: agent.api, game: events.api, avatar: avatar.api } };
  Object.assign(window, globals);

  // Compatibility with existing HTML games only. Direct game events do not poll.
  if (spec?.mode === 'html')
    window.setInterval(() => {
      const state = Reflect.get(window, 'phubSnapshot');
      if (state) events.api.snapshot(state);
    }, 250);
  const session: GameSession = {
    show() {
      if (destroyed || !hidden) return;
      hidden = false;
      clock?.show();
      events.visibility(true);
      window.dispatchEvent(new Event('phubresume'));
      show.fire();
      audio.visibility(true);
    },
    hide() {
      if (destroyed || hidden) return;
      hidden = true;
      lan.hide();
      agent.cancel();
      avatar.cancel();
      clock?.hide();
      events.visibility(false);
      audio.visibility(false);
      input.reset();
      window.dispatchEvent(new Event('phubpause'));
      hide.fire();
    },
    resize(width, height, dpr) {
      if (destroyed || ![width, height, dpr].every((n) => Number.isFinite(n) && n > 0)) return;
      const changed = view.width !== width || view.height !== height;
      Object.assign(view, { width, height, dpr });
      canvases.resize();
      if (changed) for (const fn of [...resizeListeners]) fn({windowWidth:width,windowHeight:height});
    },
    destroy() {
      if (destroyed) return;
      destroyed = true;
      lan.destroy();
      resizeListeners.clear();
      auth.destroy();
      agent.destroy();
      avatar.cancel();
      unsubscribe?.();
      events.close();
      storage.close();
      files.abort();
      input.destroy();
      canvases.destroy();
      hide.off();
      show.off();
      audio.destroy();
      clock?.destroy();
      for (const [name, value] of Object.entries(globals)) {
        if (Reflect.get(window, name) === value) Reflect.deleteProperty(window, name);
      }
    },
  };
  unsubscribe = port.onMessage((message) => {
    if (destroyed) return;
    switch (message.type) {
      case 'lan':
        lan.receive(message);
        break;
      case 'agentContextPullV1':
        agent.pull(message.requestId);
        break;
      case 'agentResult':
        agent.receive(message);
        break;
      case 'authResult':
        auth.receive(message.id, message.result);
        break;
      case 'authState':
        auth.change(message.change);
        break;
      case 'avatarResult':
        avatar.receive(message);
        break;
      case 'resize':
        session.resize(message.width, message.height, message.dpr);
        break;
      case 'flush':
        port.post({ type: 'flushed' });
        break;
      case 'storageSaved':
        storage.confirm(message.revision);
        break;
      case 'storageError':
        console.error(message.text);
        break;
      case 'show':
      case 'hide':
      case 'destroy':
        session[message.type]();
        break;
    }
  });
  if (destroyed) unsubscribe();
  return { tt, session };
}
