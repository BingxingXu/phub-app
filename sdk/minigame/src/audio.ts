import { packageURL } from './resources';

type OnError = (error: { errMsg: string }) => void;

export function audioPool(base: string) {
  const contexts = new Set<{ sync(): void; destroy(): void }>();
  let hidden = false,
    closed = false;
  // Browsers can reject play() until a trusted gesture. Retry only pending
  // requests. An explicit pause/stop, including during hide, always wins.
  function unlock() {
    for (const context of contexts) context.sync();
  }
  const gestures = ['pointerdown', 'touchend', 'keydown'];
  for (const name of gestures) window.addEventListener(name, unlock, true);

  function createInnerAudioContext() {
    const audio = new Audio();
    audio.crossOrigin = 'anonymous';
    const errors = new Set<OnError>();
    let playing = false,
      disposed = closed,
      revision = 0;
    let src = '';
    function fail(errMsg: string) {
      playing = false;
      for (const callback of errors) callback({ errMsg });
    }
    function suspend() {
      revision++;
      audio.pause();
    }
    function sync() {
      if (disposed || hidden || !playing || !audio.paused) return;
      const request = ++revision;
      audio.play().catch((error) => {
        if (request !== revision || error.name === 'NotAllowedError') return;
        fail('play:fail ' + error.message);
      });
    }
    function destroy() {
      if (disposed) return;
      disposed = true;
      suspend();
      audio.onerror = audio.onended = null;
      audio.removeAttribute('src');
      audio.load();
      errors.clear();
      contexts.delete(context);
    }
    const context = { sync: () => (hidden ? suspend() : sync()), destroy };
    if (!disposed) contexts.add(context);
    audio.onerror = () => fail('audio:fail unable to load package audio');
    audio.onended = () => {
      playing = false;
    };
    return {
      get src() {
        return src;
      },
      set src(path: string) {
        if (disposed) return;
        playing = false;
        suspend();
        try {
          audio.src = packageURL(base, path);
          src = path;
        } catch {
          src = '';
          audio.removeAttribute('src');
          const request = revision;
          queueMicrotask(() => {
            if (request === revision) fail('audio:fail invalid package path');
          });
        }
      },
      get loop() {
        return audio.loop;
      },
      set loop(value: boolean) {
        audio.loop = value;
      },
      get volume() {
        return audio.volume;
      },
      set volume(value: number) {
        audio.volume = value;
      },
      play() {
        if (src) {
          playing = true;
          sync();
        }
      },
      pause() {
        playing = false;
        suspend();
      },
      stop() {
        playing = false;
        suspend();
        audio.currentTime = 0;
      },
      destroy,
      onError(fn: OnError) {
        if (!disposed) errors.add(fn);
      },
      offError(fn?: OnError) {
        if (fn) errors.delete(fn);
        else errors.clear();
      },
    };
  }
  return {
    createInnerAudioContext,
    visibility(visible: boolean) {
      hidden = !visible;
      unlock();
    },
    destroy() {
      closed = true;
      for (const name of gestures) window.removeEventListener(name, unlock, true);
      for (const context of contexts) context.destroy();
    },
  };
}
