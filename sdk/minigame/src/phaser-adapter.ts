import type { TTGameAPI } from './tt';

// Phaser 3.90 constants. This module must run before Phaser evaluates its
// device probes and has no runtime or type dependency on the engine.
const AUTO = 0,
  CANVAS = 1;
interface PhaserConfig {
  type?: number;
  loader?: { imageLoadType?: string; crossOrigin?: string };
}

export function preparePhaser(tt: TTGameAPI) {
  const canvas = tt.createCanvas();
  function configure<T extends PhaserConfig>(config: T) {
    return {
      autoFocus: false,
      ...config,
      canvas,
      type: config.type == null || config.type === AUTO ? CANVAS : config.type,
      // Native XHR (JSON, atlas data, audio) uses the document's package
      // directory and its host-enforced connect-src. Images need anonymous
      // CORS for a readable canvas in Workbench's opaque iframe.
      loader: {
        imageLoadType: 'HTMLImageElement',
        ...config.loader,
        crossOrigin: 'anonymous',
        withCredentials: false,
      },
    };
  }
  return { canvas, configure, dispose: () => canvas.remove() };
}
