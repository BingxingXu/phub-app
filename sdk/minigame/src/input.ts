type Point = { identifier: number; clientX: number; clientY: number; pageX: number; pageY: number };
type Handler = (event: { touches: Point[]; changedTouches: Point[]; timeStamp: number }) => void;

export function bindInput(active = () => true) {
  const points = new Map<number, Point>();
  const cleanups: (() => void)[] = [];
  // Pointer events cover mouse, pen and touch without synthetic mouse duplicates.
  // The browser already accounts for the iframe's outer transform and DPR.
  function bind(type: 'pointerdown' | 'pointermove' | 'pointerup' | 'pointercancel') {
    const listeners = new Set<Handler>();
    function receive(e: PointerEvent) {
      if (!active()) return;
      if (type === 'pointerdown' ? e.button !== 0 : !points.has(e.pointerId)) return;
      const point = {
        identifier: e.pointerId,
        clientX: e.clientX,
        clientY: e.clientY,
        pageX: e.clientX,
        pageY: e.clientY,
      };
      if (type === 'pointerup' || type === 'pointercancel') points.delete(e.pointerId);
      else points.set(e.pointerId, point);
      const event = { touches: [...points.values()], changedTouches: [point], timeStamp: e.timeStamp };
      for (const callback of listeners) callback(event);
    }
    window.addEventListener(type, receive);
    cleanups.push(() => {
      window.removeEventListener(type, receive);
      listeners.clear();
    });
    return {
      on(callback: Handler) {
        listeners.add(callback);
      },
      off(callback?: Handler) {
        if (callback) listeners.delete(callback);
        else listeners.clear();
      },
    };
  }
  const start = bind('pointerdown'),
    move = bind('pointermove'),
    end = bind('pointerup'),
    cancel = bind('pointercancel');
  return {
    api: {
      onTouchStart: start.on,
      offTouchStart: start.off,
      onTouchMove: move.on,
      offTouchMove: move.off,
      onTouchEnd: end.on,
      offTouchEnd: end.off,
      onTouchCancel: cancel.on,
      offTouchCancel: cancel.off,
    },
    reset() {
      points.clear();
    },
    destroy() {
      points.clear();
      for (const cleanup of cleanups) cleanup();
    },
  };
}
