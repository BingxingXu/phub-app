export interface Viewport {
  width: number;
  height: number;
  dpr: number;
}

export function canvasFactory(view: Viewport) {
  let screen: HTMLCanvasElement | undefined;
  let defaults: { width: number; height: number } | undefined;
  function resize() {
    if (!screen) return;
    // The first game-authored backing size takes ownership of both axes.
    // Avoid reassigning unchanged dimensions: doing so clears the bitmap.
    if (defaults && (screen.width !== defaults.width || screen.height !== defaults.height)) {
      defaults = undefined;
    }
    if (defaults) {
      if (screen.width !== view.width) screen.width = view.width;
      if (screen.height !== view.height) screen.height = view.height;
      defaults = { width: screen.width, height: screen.height };
    }
    screen.style.width = view.width + 'px';
    screen.style.height = view.height + 'px';
  }
  return {
    createCanvas() {
      const canvas = document.createElement('canvas');
      canvas.width = view.width;
      canvas.height = view.height;
      if (!screen) {
        screen = canvas;
        defaults = { width: canvas.width, height: canvas.height };
        canvas.style.display = 'block';
        canvas.style.touchAction = 'none';
        resize();
        (document.body ?? document.documentElement).appendChild(canvas);
      }
      return canvas;
    },
    resize,
    destroy() {
      screen?.remove();
      screen = undefined;
    },
  };
}
