(() => {
  if (Phaser.VERSION !== '3.90.0') throw Error('Unexpected Phaser version');
  if (typeof __phGL === 'function') {
    // Phaser 3.90 normally boots PostFX in postBatch. The first sprite has
    // already been drawn by then. Allocate its target before the first batch.
    const manager = Phaser.Renderer.WebGL.PipelineManager.prototype;
    const getPostPipeline = manager.getPostPipeline;
    manager.getPostPipeline = function (...args) {
      const pipeline = getPostPipeline.apply(this, args);
      if (pipeline && !pipeline.hasBooted) pipeline.bootFX();
      return pipeline;
    };
  }
  const renderer = JSON.parse(globalThis.__phBoot || '{}').renderer;
  const EngineGame = Phaser.Game;
  Phaser.Game = class extends EngineGame {
    constructor(config) {
      const auto = config.type == null || config.type === Phaser.AUTO;
      const type = config.type === Phaser.WEBGL || (auto && renderer === 'webgl')
        ? Phaser.WEBGL : Phaser.CANVAS;
      if (renderer && (renderer === 'webgl') !== (type === Phaser.WEBGL))
        throw Error('Phaser renderer differs from verified package');
      if (type === Phaser.WEBGL && (typeof __phGL !== 'function' || !__phGL('begin', '')))
        throw Error('WebGL unsupported');
      if (config.width !== innerWidth || config.height !== innerHeight)
        throw Error('Stage and logical viewport dimensions differ');
      super({
        ...config,
        type,
        autoFocus: false,
        audio: { ...config.audio, disableWebAudio: true },
        input: config.input === false ? false : {
          activePointers: 2, ...config.input, mouse: false, gamepad: false,
        },
        loader: { imageLoadType: 'HTMLImageElement' },
      });
      this.events.on(Phaser.Core.Events.POST_RENDER, () => {
        if (this.renderer?.type !== type) throw Error('Unexpected renderer');
        __phPresent(this.canvas);
      });
    }
  };

  const sounds = new Map();
  Phaser.Loader.FileTypesManager.register('audio', function (key, sources, config) {
    if (typeof key === 'object') ({ key, url: sources, config } = key);
    const url = [sources].flat().map(s => typeof s === 'string' ? s : s?.url)
      .find(s => s?.toLowerCase().endsWith('.wav'));
    if (!url) throw Error('Expected local WAV');
    const path = (this.baseURL || '') + (this.path || '') + url;
    const duration = nativeCall(0, 'wav', path);
    const instances = Math.min(8, Math.max(1, config?.instances ?? 1));
    this.cacheManager?.audio.add((this.prefix || '') + key,
      Array.from({ length: instances }, () => new Audio(path, duration)));
    sounds.set(key, path);
    return this;
  });
  Phaser.Sound.NoAudioSoundManager.prototype.play = function (key, options) {
    const path = sounds.get(key);
    if (!path) return false;
    nativeCall(0, 'sound', path, options?.rate ?? 1);
    return true;
  };
})();
