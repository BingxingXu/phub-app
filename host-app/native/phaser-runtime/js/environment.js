// Minimal Canvas and layout surface for bundled Phaser games.
(() => {
  const root = globalThis;
  const call = nativeCall, emit = __phEmit;
  const { width, height } = __phStage;
  const { nativeBackdrop, audioControl } = JSON.parse(__phBoot || '{}');
  let screenCanvas, backdrop;
  const pointers = new Map();
  const keys = new Set();
  let viewportWidth = width, viewportHeight = height;
  const handles = new FinalizationRegistry((id) => call(id, 'release', ''));
  let now = 0,
    sequence = 0;
  const log = (...args) => call(0, 'log', args.join(' '));
  const timers = new Map(),
    raf = new Map();
  function timer(fn, delay, repeat, args) {
    timers.set(++sequence, { fn, at: now + (delay || 0), repeat, args });
    return sequence;
  }
  class Events {
    constructor() {
      this.listeners = {};
    }
    addEventListener(type, fn) {
      (this.listeners[type] ??= new Set()).add(fn);
    }
    removeEventListener(type, fn) {
      this.listeners[type]?.delete(fn);
    }
    dispatchEvent(e) {
      e.target ??= this;
      e.currentTarget = this;
      this['on' + e.type]?.(e);
      for (const fn of this.listeners[e.type] || []) fn.call(this, e);
    }
  }
  class Element extends Events {
    constructor(tag) {
      super();
      this.nodeType = 1;
      this.style = {};
      this.children = [];
      this.tagName = this.nodeName = tag.toUpperCase();
      this.clientWidth = this.offsetWidth = width;
      this.clientHeight = this.offsetHeight = height;
    }
    appendChild(child) {
      if (child.tagName === 'DIV') {
        const url = child.style.cssText?.match(/url\(["']?([^"')]+)["']?\)/)?.[1];
        if (url) {
          backdrop = new Picture();
          backdrop.src = url;
          emit('backdrop', JSON.stringify({ path: url }));
        }
      }
      child.parentNode = child.parentElement = this;
      this.children.push(child);
      return child;
    }
    removeChild(child) {
      this.children = this.children.filter((c) => c !== child);
      child.parentNode = null;
    }
    setAttribute(name, v) {
      this[name] = v;
    }
    getBoundingClientRect() {
      return {
        x: 0,
        y: 0,
        left: 0,
        top: 0,
        width: width,
        height: height,
        right: width,
        bottom: height,
      };
    }
    focus() {}
  }
  const defaults = {
    fillStyle: '#000000',
    strokeStyle: '#000000',
    font: '10px sans-serif',
    globalAlpha: 1,
    globalCompositeOperation: 'source-over',
    lineWidth: 1,
    lineCap: 'butt',
    lineJoin: 'miter',
    miterLimit: 10,
    lineDashOffset: 0,
    shadowColor: 'rgba(0, 0, 0, 0)',
    shadowBlur: 0,
    shadowOffsetX: 0,
    shadowOffsetY: 0,
    imageSmoothingEnabled: true,
    imageSmoothingQuality: 'low',
    textAlign: 'start',
    textBaseline: 'alphabetic',
    direction: 'ltr',
    letterSpacing: '0px',
    wordSpacing: '0px',
  };
  // Keep paints alive while referenced by a context or any saved state.
  class Paint {
    constructor() {
      this.id = ++sequence;
      this.revision = 0;
      handles.register(this, this.id);
    }
  }
  class CanvasGradient extends Paint {
    constructor(ctx, kind, args) {
      super();
      if (!args.every(Number.isFinite)) throw TypeError('Invalid gradient coordinates');
      if (call(ctx.id, kind, '', this.id, ...args) < 0) throw Error('Invalid gradient');
    }
    addColorStop(offset, color) {
      if (!(offset >= 0 && offset <= 1)) throw RangeError('Invalid gradient stop');
      if (call(this.id, 'colorStop', String(color), offset) < 0) throw SyntaxError('Invalid color stop');
      this.revision++;
    }
  }
  class CanvasPattern extends Paint {
    setTransform({a = 1, b = 0, c = 0, d = 1, e = 0, f = 0} = {}) {
      call(this.id, 'patternTransform', '', a, b, c, d, e, f);
      this.revision++;
    }
  }
  class Context {
    constructor(canvas) {
      this.canvas = canvas;
      this.id = canvas.idNative;
      this.reset();
    }
    reset() {
      this.stack = [];
      this.styles = { ...defaults, dash: [] };
      call(this.id, 'resize', '', this.canvas.width, this.canvas.height);
    }
    save() {
      this.stack.push({ ...this.styles });
      call(this.id, 'save', '');
    }
    restore() {
      if (this.stack.length) {
        this.styles = this.stack.pop();
        call(this.id, 'restore', '');
      }
    }
    resetTransform() {
      this.setTransform(1, 0, 0, 1, 0, 0);
    }
    createPattern(source, repeat) {
      const mode = repeat || 'repeat';
      if (!['repeat', 'repeat-x', 'repeat-y', 'no-repeat'].includes(mode))
        throw SyntaxError('Invalid repetition');
      const paint = new CanvasPattern();
      const status = call(paint.id, 'pattern', mode, source.idNative);
      if (status < 0) throw RangeError('Pattern exceeds image budget');
      return status ? paint : null;
    }
    createLinearGradient(x0, y0, x1, y1) {
      return new CanvasGradient(this, 'linear', [x0, y0, x1, y1]);
    }
    createRadialGradient(x0, y0, r0, x1, y1, r1) {
      if (r0 < 0 || r1 < 0) throw RangeError('Negative gradient radius');
      return new CanvasGradient(this, 'radial', [x0, y0, r0, x1, y1, r1]);
    }
    createConicGradient(angle, x, y) {
      return new CanvasGradient(this, 'conic', [angle, x, y]);
    }
    setLineDash(segments) {
      const values = Array.from(segments, Number);
      if (!values.every(v => Number.isFinite(v) && v >= 0)) return;
      this.styles.dash = values.length % 2 ? values.concat(values) : values;
      call(this.id, 'lineDash', this.styles.dash.join(','));
    }
    getLineDash() {
      return this.styles.dash.slice();
    }
    syncPaint(prop) {
      const paint = this.styles[prop];
      if (paint instanceof Paint && this.styles[prop + 'Version'] !== paint.revision) {
        call(this.id, prop, '', paint.id);
        this.styles[prop + 'Version'] = paint.revision;
      }
    }
    drawImage(img, ...v) {
      if (v.length === 2) v.push(img.width, img.height);
      if (v.length === 4) v.unshift(0, 0, img.width, img.height);
      call(this.id, 'drawImage', '', img.idNative, ...v);
    }
    measureText(text) {
      const [width, actualBoundingBoxLeft, actualBoundingBoxRight, actualBoundingBoxAscent,
        actualBoundingBoxDescent, fontBoundingBoxAscent, fontBoundingBoxDescent,
        emHeightAscent, emHeightDescent, hangingBaseline, alphabeticBaseline,
        ideographicBaseline] = call(this.id, 'metrics', String(text));
      return { width, actualBoundingBoxLeft, actualBoundingBoxRight, actualBoundingBoxAscent,
        actualBoundingBoxDescent, fontBoundingBoxAscent, fontBoundingBoxDescent,
        emHeightAscent, emHeightDescent, hangingBaseline, alphabeticBaseline, ideographicBaseline };
    }
    fillText(str, x, y, maxWidth = 0) {
      this.syncPaint('fillStyle');
      call(this.id, 'fillText', str, x, y, maxWidth);
    }
    strokeText(str, x, y, maxWidth = 0) {
      this.syncPaint('strokeStyle');
      call(this.id, 'strokeText', str, x, y, maxWidth);
    }
    createImageData(width, height) {
      if (typeof width === 'object') ({ width, height } = width);
      if (!(width > 0 && height > 0 && width <= 4096 && height <= 4096))
        throw RangeError('Invalid image size');
      return { data: new Uint8ClampedArray(width * height * 4), width, height };
    }
    getImageData(x, y, w, h) {
      if (!(w > 0 && h > 0 && w <= 4096 && h <= 4096)) throw RangeError('Invalid image size');
      const data = new Uint8ClampedArray(w * h * 4);
      call(this.id, 'pixels', 'r', x, y, w, h, data.buffer);
      return { data, width: w, height: h };
    }
    putImageData(img, x, y) {
      call(
        this.id,
        'pixels',
        'w',
        x,
        y,
        img.width,
        img.height,
        img.data.buffer,
      );
    }
  }
  for (const op of 'translate rotate scale transform setTransform moveTo lineTo beginPath closePath ellipse arc arcTo rect fill stroke clip bezierCurveTo quadraticCurveTo clearRect fillRect strokeRect'.split(
    ' ',
  )) {
    Context.prototype[op] = function (...args) {
      if (op === 'fill' || op === 'fillRect') this.syncPaint('fillStyle');
      if (op === 'stroke' || op === 'strokeRect') this.syncPaint('strokeStyle');
      call(this.id, op, '', ...args);
    };
  }
  for (const prop in defaults)
    Object.defineProperty(Context.prototype, prop, {
      get() {
        return this.styles[prop];
      },
      set(val) {
        if (val instanceof Paint && (prop === 'fillStyle' || prop === 'strokeStyle')) {
          this.styles[prop] = val;
          this.styles[prop + 'Version'] = -1;
          this.syncPaint(prop);
          return;
        }
        if (typeof defaults[prop] === 'number') {
          val = Number(val);
          if (!Number.isFinite(val) || (prop === 'globalAlpha' && (val < 0 || val > 1)) ||
              (prop === 'shadowBlur' && val < 0) ||
              ((prop === 'lineWidth' || prop === 'miterLimit') && val <= 0)) return;
          call(this.id, prop, '', val);
        } else if (typeof defaults[prop] === 'boolean') {
          val = Boolean(val);
          call(this.id, prop, '', +val);
        } else if (call(this.id, prop, String(val)) < 0) return;
        this.styles[prop] = val;
      },
    });
  class Canvas extends Element {
    constructor() {
      super('canvas');
      this.idNative = ++sequence;
      handles.register(this, this.idNative);
      this.w = 300;
      this.h = 150;
    }
    get width() {
      return this.w;
    }
    set width(v) {
      this.w = Math.trunc(v);
      this.ctx?.reset?.();
    }
    get height() {
      return this.h;
    }
    set height(v) {
      this.h = Math.trunc(v);
      this.ctx?.reset?.();
    }
    getContext(type) {
      if (type === '2d') {
        this.ctx ??= new Context(this);
        return this.ctx instanceof Context ? this.ctx : null;
      }
      if ((type === 'webgl' || type === 'experimental-webgl') && root.WebGLRenderingContext) {
        this.ctx ??= new WebGLRenderingContext(this, arguments[1]);
        return this.ctx instanceof WebGLRenderingContext ? this.ctx : null;
      }
      return null;
    }
  }
  class Picture extends Element {
    constructor() {
      super('img');
      this.idNative = ++sequence;
      handles.register(this, this.idNative);
    }
    get src() {
      return this.url;
    }
    set src(url) {
      this.url = url;
      if (!url) return call(this.idNative, 'release', '');
      const size = call(this.idNative, 'image', url);
      this.width = this.naturalWidth = size >>> 16;
      this.height = this.naturalHeight = size & 65535;
      this.complete = true;
      setTimeout(
        () => this.dispatchEvent({ type: size ? 'load' : 'error' }),
        0,
      );
    }
  }
  // Phaser HTML5AudioSound owns markers, mixing, looping and completion.
  // Keep its media clock on the same monotonic timeline as scene updates.
  const playing = new Set();
  class Audio extends Events {
    constructor(path, duration) {
      super();
      this.id = ++sequence;
      this.path = path;
      this.duration = duration;
      this.dataset = { used: 'false', locked: 'false' };
      this.paused = true;
      this.position = 0;
      this.rate = 1;
      this.gain = 1;
      this.silent = false;
    }
    get currentTime() {
      return this.position + (this.paused ? 0 : (now - this.start) * this.rate / 1000);
    }
    set currentTime(seconds) {
      this.position = seconds;
      this.start = now;
      if (!this.paused) this.command('seek');
    }
    get playbackRate() { return this.rate; }
    set playbackRate(value) {
      this.position = this.currentTime;
      this.start = now;
      this.rate = Math.min(2, Math.max(0.5, value));
      if (!this.paused) this.command('mix');
    }
    get volume() { return this.gain; }
    set volume(value) {
      this.gain = value;
      if (!this.paused) this.command('mix');
    }
    get muted() { return this.silent; }
    set muted(value) {
      this.silent = value;
      if (!this.paused) this.command('mix');
    }
    command(action) {
      if (audioControl) {
        emit('phaserAudio', JSON.stringify({ action, id: this.id, path: this.path,
          seconds: this.currentTime, rate: this.rate, volume: this.silent ? 0 : this.gain }));
      } else if (action === 'play' || action === 'seek') {
        call(0, 'sound', this.path, this.rate);
      }
    }
    play() {
      if (!this.paused) return;
      this.start = now;
      this.paused = false;
      playing.add(this);
      this.command('play');
    }
    pause() {
      if (this.paused) return;
      this.position = this.currentTime;
      this.paused = true;
      playing.delete(this);
      this.command('pause');
    }
  }
  class XHR extends Events {
    open(method, url) {
      this.url = url;
    }
    setRequestHeader() {}
    send() {
      setTimeout(() => {
        if (this.responseType === 'arraybuffer') this.response = call(0, 'bytes', this.url);
        else {
          this.responseText = call(0, 'read', this.url);
          this.response = this.responseType === 'json' ? JSON.parse(this.responseText) : this.responseText;
        }
        this.status = 200;
        this.readyState = 4;
        this.dispatchEvent({ type: 'load' });
      }, 0);
    }
  }
  const doc = new Events(),
    win = new Events();
  Object.assign(doc, {
    body: new Element('body'),
    documentElement: new Element('html'),
    hidden: false,
    readyState: 'complete',
    createElement(tag) {
      return tag === 'canvas'
        ? new Canvas()
        : tag === 'img'
          ? new Picture()
          : new Element(tag);
    },
    elementFromPoint(x, y) {
      return x >= 0 && x < width && y >= 0 && y < height ? screenCanvas : null;
    },
    getElementById() {
      return null;
    },
    addEventListener: doc.addEventListener.bind(doc),
  });

  Object.assign(root, {
    window: root,
    self: root,
    GameGlobal: root,
    document: doc,
    console: { log, info: log, warn: log, error: log, debug: log },
    navigator: {
      userAgent: 'PHubNative',
      platform: 'native',
      maxTouchPoints: 10,
    },
    location: { href: 'app://package/', protocol: 'app:' },
    screen: { width: width, height: height },
    devicePixelRatio: 1,
    innerWidth: width,
    innerHeight: height,
    pageXOffset: 0,
    pageYOffset: 0,
    focus() {},
    scrollTo() {},
    performance: { now: () => now },
    HTMLElement: Element,
    Element,
    HTMLCanvasElement: Canvas,
    CanvasRenderingContext2D: Context,
    CanvasGradient,
    CanvasPattern,
    Image: Picture,
    Audio,
    HTMLAudioElement: Audio,
    __phResumeAudio() {
      for (const tag of playing) tag.command('play');
    },
    HTMLImageElement: Picture,
    XMLHttpRequest: XHR,
    addEventListener: win.addEventListener.bind(win),
    removeEventListener: win.removeEventListener.bind(win),
    setTimeout: (fn, ms, ...args) => timer(fn, ms, 0, args),
    setInterval: (fn, ms, ...args) => timer(fn, ms, ms || 1, args),
    clearTimeout: (id) => timers.delete(id),
    clearInterval: (id) => timers.delete(id),
    requestAnimationFrame(fn) {
      raf.set(++sequence, fn);
      return sequence;
    },
    cancelAnimationFrame: (id) => raf.delete(id),
    __phViewport(json) {
      const { width: w, height: h } = JSON.parse(json);
      if (Number.isFinite(w) && Number.isFinite(h) && w > 0 && h > 0) {
        viewportWidth = w;
        viewportHeight = h;
        root.__phPost?.("viewport", json);
      }
    },
    __phPresent(canvas) {
      screenCanvas = canvas;
      if (root.WebGLRenderingContext && canvas.ctx instanceof WebGLRenderingContext) {
        __phGL('present', '');
        return;
      }
      if (!backdrop || nativeBackdrop) return;
      const ctx = canvas.getContext('2d');
      // Cover the physical host rectangle, sampling its center within FIT.
      // The native ImageView fills any remaining bars with the same image.
      const fit = Math.min(viewportWidth / width, viewportHeight / height);
      const scale = Math.max(viewportWidth / backdrop.width, viewportHeight / backdrop.height) / fit;
      const w = backdrop.width * scale, h = backdrop.height * scale;
      ctx.save();
      ctx.resetTransform();
      ctx.globalAlpha = 1;
      ctx.globalCompositeOperation = 'destination-over';
      ctx.drawImage(backdrop, (width - w) / 2, (height - h) / 2, w, h);
      ctx.restore();
    },
    __phInput(action, id, x, y) {
      const canvas = screenCanvas;
      if (!canvas) return;
      let changedTouches;
      if (action === 4) {
        if (!pointers.size) return;
        changedTouches = [...pointers.values()];
        pointers.clear();
      } else {
        if ((action === 1) === pointers.has(id)) return;
        const point = { identifier: id, clientX: x, clientY: y, pageX: x, pageY: y,
          screenX: x, screenY: y, target: canvas };
        changedTouches = [point];
        if (action === 3) pointers.delete(id);
        else pointers.set(id, point);
      }
      const touches = [...pointers.values()];
      const event = {
        type: ['', 'touchstart', 'touchmove', 'touchend', 'touchcancel'][action],
        touches, targetTouches: touches, changedTouches,
        timeStamp: now, cancelable: true,
        preventDefault() { this.defaultPrevented = true; },
        stopPropagation() {}, target: canvas,
      };
      canvas.dispatchEvent(event);
      win.dispatchEvent(event);
    },
    __phKey({keyCode, down, ...modifiers}) {
      if (!Number.isInteger(keyCode) || !keyCode || (!down && !keys.has(keyCode))) return;
      const repeat = keys.has(keyCode) && down;
      if (down) keys.add(keyCode);
      else keys.delete(keyCode);
      win.dispatchEvent({
        ...modifiers, type: down ? 'keydown' : 'keyup', keyCode, which: keyCode,
        timeStamp: now, repeat, target: root,
        preventDefault() { this.defaultPrevented = true; },
        stopPropagation() {},
      });
    },
    __phReleaseKeys() {
      for (const keyCode of keys) root.__phKey({keyCode, down: false});
    },
    advance(ms) {
      now = ms;
      for (const [id, t] of [...timers])
        if (timers.has(id) && t.at <= now) {
          if (t.repeat) t.at = now + t.repeat;
          else timers.delete(id);
          t.fn(...t.args);
        }
      for (const [id, fn] of [...raf]) if (raf.delete(id)) fn(ms);
      return screenCanvas?.idNative || 0;
    },
  });
  doc.defaultView = root;
})();
