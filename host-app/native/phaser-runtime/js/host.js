// The native side binds identity and permissions before running game.js.
// The game never supplies a session ID, storage namespace or callback target.
(() => {
  const root = globalThis;
  const boot = JSON.parse(root.__phBoot || '{}');
  const emit = root.__phEmit;
  delete root.__phBoot;
  delete root.__phEmit;
  const show = new Set(), hide = new Set();
  let visible = true, closed = false, ready = false, last;

  // Project the Phaser public profile before crossing the native boundary.
  // The Android port also checks these constraints for direct transport calls.
  function publish(data, name) {
    if (closed || !visible || !data || typeof data !== 'object') return;
    const phase = name === 'settlement' ? 'end' : name === 'score' ? 'play' : data.phase;
    const { round, score } = data;
    if ((phase !== 'play' && phase !== 'end') ||
        !Number.isInteger(round) || round < 0 || round > 10000 ||
        !Number.isInteger(score) || score < 0 || score > 1000000) return;
    if (last && (round < last.round || (round === last.round &&
        (last.phase === 'end' || score < last.score || (score === last.score && phase !== 'end'))))) return;
    const state = { phase, round, score };
    last = state;
    if (name === undefined) emit('snapshot', JSON.stringify({ state }));
    else emit('event', JSON.stringify({ name, state }));
  }

  // QuickJS has no TextEncoder. Count the UTF-8 bytes of the serialized mirror.
  function storageBytes(json) {
    let bytes = 0;
    for (const ch of json) {
      const code = ch.codePointAt(0);
      bytes += code <= 0x7f ? 1 : code <= 0x7ff ? 2 : code <= 0xffff ? 3 : 4;
    }
    return bytes;
  }
  const granted = boot.storageGranted === true;
  let storage = new Map(Object.entries(granted && boot.storage || {}));
  let revision = 0;
  function save(next) {
    if (closed) return;
    if (!granted) throw Error('MiniGame storage unavailable');
    const json = JSON.stringify(Object.fromEntries(next));
    if (storageBytes(json) > 65536) throw Error('MiniGame storage quota exceeded');
    emit('storage', JSON.stringify({ revision: revision + 1, json }));
    revision++;
    storage = new Map(Object.entries(JSON.parse(json)));
  }
  const resize = new Set();
  const responsive = boot.responsive === true;
  let windowWidth = responsive && boot.windowWidth > 0 ? boot.windowWidth : innerWidth;
  let windowHeight = responsive && boot.windowHeight > 0 ? boot.windowHeight : innerHeight;
  const tt = {
    onWindowResize: fn => resize.add(fn),
    offWindowResize: fn => fn ? resize.delete(fn) : resize.clear(),
    onShow: fn => show.add(fn),
    offShow: fn => fn ? show.delete(fn) : show.clear(),
    onHide: fn => hide.add(fn),
    offHide: fn => fn ? hide.delete(fn) : hide.clear(),
    getSystemInfoSync() {
      const width = windowWidth, height = windowHeight;
      const top = Math.max(0, Math.min(height, boot.safeTop || 0));
      return {
        screenWidth: width, screenHeight: height, windowWidth: width, windowHeight: height,
        pixelRatio: root.devicePixelRatio || 1,
        safeArea: { top, left: 0, right: width, bottom: height, width, height: height - top },
      };
    },
    canIUse(name) {
      return Object.prototype.hasOwnProperty.call(tt, name) && (granted || !name.endsWith('StorageSync'));
    },
    getStorageSync(key) {
      return storage.has(key) ? JSON.parse(JSON.stringify(storage.get(key))) : '';
    },
    setStorageSync(key, value) { save(new Map(storage).set(key, value)); },
    removeStorageSync(key) {
      const next = new Map(storage);
      if (next.delete(key)) save(next);
    },
  };

  // AgentContextBridge validates the operation, account, role and page again.
  const pending = new Map();
  let sequence = 0;
  function failure(code, message) { return Object.assign(Error(message), { code }); }
  function progress(raw) {
    if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return;
    const keys = Object.keys(raw);
    if (keys.length === 1 && keys[0] === 'clear' && raw.clear === true) return {clear:true};
    if (keys.length === 1 && keys[0] === 'percent') {
      const n = raw.percent;
      if (Number.isInteger(n) && n >= 0 && n <= 100) return {percent:n};
    }
    if (keys.length === 2 && keys.includes('current') && keys.includes('total')) {
      const {current, total} = raw;
      if (Number.isInteger(current) && Number.isInteger(total) &&
          total > 0 && total <= 2147483647 && current >= 0 && current <= total) return {current,total};
    }
  }
  function request(op, data) {
    return new Promise((resolve, reject) => {
      const standalone = op === 'setRecentProgress' && boot.recentProgressV1 === true && boot.agentContext !== true;
      if (!standalone && boot.agentContext !== true) throw failure('unsupported', '宿主不支持应用上下文');
      if (closed || !visible) throw failure('closed', '页面不可用');
      if (pending.size >= 32) throw failure('busy', '请求过多');
      if (op === 'setRecentProgress') {
        data = progress(data);
        if (!data) throw failure('invalid_argument', '进度格式无效');
      }
      const id = ++sequence;
      const json = standalone ? JSON.stringify({frame: data.clear ? 'c' :
        data.total ? 'r' + data.current + '/' + data.total : 'p' + data.percent, id}) :
        JSON.stringify({ v: 1, id, op, data });
      if (json.length > 16384) throw failure('too_large', '消息过长');
      const timeout = setTimeout(() => finish(null, 'timeout'), 5000);
      function finish(reply, code = 'closed') {
        if (!pending.delete(id)) return;
        clearTimeout(timeout);
        if (!reply) return reject(failure(code, '未收到上下文回执'));
        if (reply.ok === false && reply.error) return reject(failure(reply.error.code, reply.error.message));
        if (reply.ok === true) {
          if (op !== 'emit') return resolve();
          if (['stored', 'accepted', 'inactive', 'busy', 'rate_limited'].includes(reply.status)) {
            return resolve({ status: reply.status });
          }
        }
        reject(failure('invalid_response', '上下文回执无效'));
      }
      pending.set(id, finish);
      try { emit(standalone ? 'recentProgress' : 'agentContext', json); } catch { finish(null, 'unavailable'); }
    });
  }
  // Same public interface and limits as sdk/minigame/src/lan.ts.
  function localAddress(ip) {
    if (typeof ip !== 'string' || ip.length > 15) return false;
    const parts = ip.split('.').map(Number);
    if (parts.length !== 4 || parts.join('.') !== ip || !parts.every(x => Number.isInteger(x) && x>=0 && x<=255))
      return false;
    const [a,b,,d] = parts;
    return d>0 && d<255 && (a===10 || (a===192 && b===168) ||
      (a===172 && b>=16 && b<=31) || (a===100 && b>=64 && b<=127));
  }
  function localRoom(foreground) {
    const listeners = new Set();
    const available = boot.lanV1 === true;
    let started = false;
    function submit(op, value = '') {
      if (!available || !foreground() || typeof value !== 'string') return false;
      if (op === 'join' && !localAddress(value)) return false;
      if (op === 'data' && (!started || !value || value.length > 960 ||
          /[\0\ud800-\udfff]/u.test(value) || storageBytes(value) > 960)) return false;
      const previous = started;
      started = op !== 'close';
      try { emit('lan', JSON.stringify({op, value})); }
      catch { started = previous; return false; }
      return true;
    }
    function receive({event, value}) {
      if (!available || (!foreground() && event !== 'closed') || typeof value !== 'string' ||
          !['address','room','connected','data','closed','error'].includes(event)) return;
      if (event === 'closed' && !started && value !== 'self') return;
      if (event === 'closed' && started && value === 'self') return;
      if (event === 'connected') started = true;
      if (event === 'closed' || (event === 'error' && value === 'denied')) started = false;
      for (const fn of [...listeners]) fn({event, value});
    }
    return {
      api: {
        available,
        host: () => submit('host'),
        browse: () => submit('scan'),
        join: (ip) => submit('join',ip),
        send: (data) => typeof data === 'string' && submit('data',data),
        close: () => submit('close'),
        onEvent(fn) {
          listeners.add(fn);
          return () => { listeners.delete(fn); };
        },
      },
      receive,
      hide() {
        if (started) receive({event:'closed', value:'hidden'});
      },
      destroy() { listeners.clear(); },
    };
  }
  const lan = localRoom(() => !closed && visible);
  root.GameGlobal = root;
  root.tt = tt;
  root.phub = {
    lan: lan.api,
    game: {
      ready() {
        if (closed || !visible || ready) return;
        ready = true;
        emit('ready', '{}');
      },
      snapshot: data => publish(data),
      emit(name, data) { if (name === 'score' || name === 'settlement') publish(data, name); },
    },
    agent: {
      supportsContext: () => !closed && boot.agentContext === true,
      setRecentProgress: data => request('setRecentProgress', data),
      init: config => request('init', config),
      updateContext: data => request('updateContext', data),
      emit: (event, options) => request('emit', { ...options, event }),
    },
  };
  root.__phPost = (type, json) => {
    if (closed) return;
    const payload = JSON.parse(json || '{}');
    if (type === 'lan' && payload) lan.receive(payload);
    if (type === 'viewport' && responsive) {
      const {width, height} = payload;
      if (![width,height].every(v => Number.isFinite(v) && v > 0) ||
          (width === windowWidth && height === windowHeight)) return;
      windowWidth = width;
      windowHeight = height;
      for (const fn of [...resize]) fn({windowWidth,windowHeight});
    }
    if (type === 'key' && visible) root.__phKey(payload);
    if (type === 'hide') root.__phReleaseKeys?.();
    if (type === 'agentResult') pending.get(payload.id)?.(payload);
    if (type === 'storageError') console.error(payload.text);
    if (type === 'destroy') {
      closed = true;
      lan.destroy();
      show.clear();
      hide.clear();
      resize.clear();
      for (const cancel of pending.values()) cancel();
    }
    if ((type === 'show' || type === 'hide') && visible !== (type === 'show')) {
      visible = type === 'show';
      if (!visible) lan.hide();
      if (visible) root.__phResumeAudio?.();
      if (!visible) for (const cancel of pending.values()) cancel();
      for (const fn of [...(visible ? show : hide)]) fn();
    }
  };
})();
